package com.echo.xcast.sender.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Each lease owns a bounded server, descriptors and temporary files. No filesystem paths escape. */
class HttpMediaPublisher(private val context: Context, private val catalog: MediaCatalog,
    private val localAddress: (SenderDevice) -> InetAddress) : MediaPublisher {
    private data class Resource(val descriptor: ParcelFileDescriptor, val start: Long, val size: Long,
        val mime: String, val temporary: File? = null)
    override suspend fun publish(item: MediaEntry, device: SenderDevice): MediaLease = withContext(Dispatchers.IO) {
        val resources = mutableListOf<Resource>()
        try {
            val source = if (item.kind == MediaKind.PHOTO) photo(item) else open(item)
            resources += source
            if (item.kind == MediaKind.MUSIC) catalog.thumbnail(item)?.let { art ->
                val path = File.createTempFile("sender-cover-", ".jpg", context.cacheDir)
                path.writeBytes(art)
                resources += Resource(ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY), 0, path.length(), "image/jpeg", path)
            }
            Lease(localAddress(device), InetAddress.getByName(device.address), item.copy(mime = source.mime), resources)
        } catch (failure: Exception) {
            resources.forEach { it.descriptor.close(); it.temporary?.delete() }
            throw failure
        }
    }
    private suspend fun open(item: MediaEntry): Resource {
        val uri = Uri.parse(item.uri)
        val asset = requireNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r")) { "文件已不可读取，请重新选择" }
        try {
            val length = asset.length
            if (length >= 0 && runCatching { Os.lseek(asset.fileDescriptor, 0, android.system.OsConstants.SEEK_CUR) }.isSuccess)
                return Resource(ParcelFileDescriptor.dup(asset.fileDescriptor), asset.startOffset, length, item.mime)
            val target = File.createTempFile("sender-stream-", ".tmp", context.cacheDir)
            try {
                require(context.cacheDir.usableSpace > 128L * 1024 * 1024) { "手机可用空间不足" }
                asset.createInputStream().use { input -> target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024); var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer); if (n < 0) break
                        total += n; require(total <= 512L * 1024 * 1024) { "该文件无法直接读取，请先保存到手机本地" }
                        output.write(buffer, 0, n)
                    }
                } }
                return Resource(ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY), 0, target.length(), item.mime, target)
            } catch (failure: Exception) { target.delete(); throw failure }
        } finally { asset.close() }
    }
    private suspend fun photo(item: MediaEntry): Resource {
        currentCoroutineContext().ensureActive()
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, Uri.parse(item.uri))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 4096) decoder.setTargetSize((info.size.width * 4096L / longest).toInt().coerceAtLeast(1),
                (info.size.height * 4096L / longest).toInt().coerceAtLeast(1))
        }
        val alpha = bitmap.hasAlpha()
        val path = File.createTempFile("sender-photo-", if (alpha) ".png" else ".jpg", context.cacheDir)
        try {
            path.outputStream().use { check(bitmap.compress(if (alpha) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 90, it)) }
            currentCoroutineContext().ensureActive()
            return Resource(ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_ONLY), 0, path.length(),
                if (alpha) "image/png" else "image/jpeg", path)
        } catch (failure: Exception) { path.delete(); throw failure }
        finally { bitmap.recycle() }
    }
    private class Lease(local: InetAddress, private val receiver: InetAddress, override val item: MediaEntry,
        private val resources: List<Resource>) : MediaLease {
        private val server = ServerSocket(0, 8, local)
        private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val live = AtomicBoolean(true)
        private val clients = ConcurrentHashMap.newKeySet<Socket>()
        private val executor = ThreadPoolExecutor(4, 4, 10, TimeUnit.SECONDS, ArrayBlockingQueue(8),
            { runnable -> Thread(runnable, "sender-http").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
        override val url = "http://${local.hostAddress}:${server.localPort}/$token/0"
        override val artworkUrl = if (resources.size > 1) url.dropLast(1) + "1" else null
        init {
            Thread({
                while (live.get()) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    if (socket.inetAddress != receiver) { socket.close(); continue }
                    clients += socket
                    try { executor.execute { try { serve(socket) } catch (_: Exception) { } finally { clients -= socket; socket.close() } } }
                    catch (_: RejectedExecutionException) { clients -= socket; socket.close() }
                }
            }, "sender-http-accept").apply { isDaemon = true; start() }
        }
        private fun serve(socket: Socket) {
            socket.soTimeout = 5000
            val input = socket.getInputStream().buffered()
            fun line(): String {
                val value = StringBuilder()
                while (value.length < 8192) { val c = input.read(); if (c < 0 || c == 10) return value.toString().trimEnd('\r'); value.append(c.toChar()) }
                error("Header limit")
            }
            val request = line().split(' ')
            val headers = mutableMapOf<String, String>()
            var budget = 32768
            while (true) { val value = line(); budget -= value.length; require(budget >= 0); if (value.isEmpty()) break
                headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim() }
            val out = socket.getOutputStream()
            val path = request.getOrNull(1)
            val index = path?.removePrefix("/$token/")?.toIntOrNull()?.takeIf { path == "/$token/$it" }
            val resource = index?.let { resources.getOrNull(it) }
            fun reply(status: String, extra: String = "", length: Long = 0) {
                out.write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: $length\r\n$extra\r\n".toByteArray())
            }
            if (!live.get() || resource == null) { reply("404 Not Found"); return }
            if (request[0] !in setOf("GET", "HEAD")) { reply("405 Method Not Allowed"); return }
            val range = ByteRange.parse(headers["range"], resource.size)
            if (range == null) { reply("416 Range Not Satisfiable", "Content-Range: bytes */${resource.size}\r\n"); return }
            val (start, end, partial) = range
            val length = (end - start + 1).coerceAtLeast(0)
            reply(if (partial) "206 Partial Content" else "200 OK",
                "Content-Type: ${resource.mime}\r\nAccept-Ranges: bytes\r\n" +
                    (if (partial) "Content-Range: bytes $start-$end/${resource.size}\r\n" else ""), length)
            if (request[0] == "HEAD") return
            val buffer = ByteArray(64 * 1024); var offset = start
            while (offset <= end && live.get()) {
                val n = Os.pread(resource.descriptor.fileDescriptor, buffer, 0, minOf(buffer.size.toLong(), end - offset + 1).toInt(), resource.start + offset)
                if (n <= 0) break
                out.write(buffer, 0, n); offset += n
            }
            out.flush()
        }
        override fun close() {
            if (!live.getAndSet(false)) return
            server.close(); clients.forEach { runCatching { it.close() } }; executor.shutdownNow()
            resources.forEach { runCatching { it.descriptor.close() }; it.temporary?.delete() }
        }
    }
}

data class ByteRange(val start: Long, val end: Long, val partial: Boolean) {
    companion object {
        fun parse(value: String?, size: Long): ByteRange? {
            if (value == null || ',' in value) return ByteRange(0, size - 1, false)
            if (!value.startsWith("bytes=")) return null
            val pair = value.removePrefix("bytes=").split('-')
            if (pair.size != 2 || size <= 0) return null
            if (pair[0].isEmpty()) {
                val suffix = pair[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
                return ByteRange((size - suffix).coerceAtLeast(0), size - 1, true)
            }
            val start = pair[0].toLongOrNull()?.takeIf { it in 0 until size } ?: return null
            val end = if (pair[1].isEmpty()) size - 1 else pair[1].toLongOrNull()?.takeIf { it >= start }?.coerceAtMost(size - 1) ?: return null
            return ByteRange(start, end, true)
        }
    }
}
