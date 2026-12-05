package app.castora.media

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Stagefright opens HTTP resources itself. Keep every playlist and byte range on the admitted session's DataSource. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlatformMediaRelay(
    uri: String, mime: String, private val factory: DataSource.Factory,
    private val preparePlaylist: ((ByteArray) -> ByteArray?)?,
) : AutoCloseable {
    private val server = ServerSocket(0, 6, InetAddress.getByName("127.0.0.1"))
    private val prefix = "/${UUID.randomUUID()}/"
    private val resources = LinkedHashMap<String, String>(32, .75f, true)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, 6, 10, TimeUnit.SECONDS, SynchronousQueue())
    private val host = "http://127.0.0.1:${server.localPort}"
    val url = register(uri, mime.contains("mpegurl", true))

    init {
        Thread({
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                clients.add(socket)
                try { workers.execute {
                    try { socket.use(::serve) } catch (_: IOException) { /* Player closed this range or upstream failed. */ }
                    finally { clients.remove(socket) }
                } } catch (_: java.util.concurrent.RejectedExecutionException) { clients.remove(socket); socket.close() }
            }
        }, "Castora platform media").start()
    }

    @Synchronized private fun register(uri: String, playlist: Boolean = false): String {
        val parsed = URI(uri)
        require(uri.length <= 8192 && parsed.scheme?.lowercase() in setOf("http","https","mlhls","nfhls"))
        val ext = if (playlist) "m3u8" else parsed.path.orEmpty().substringAfterLast('.',"").lowercase()
            .takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) }.orEmpty()
        val path = prefix + UUID.nameUUIDFromBytes(uri.toByteArray()) + "." + ext
        resources[path] = uri
        if (resources.size > 8192) resources.remove(resources.entries.first().key)
        return host + path
    }
    @Synchronized private fun resolve(path: String) = resources[path]

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().buffered()
        val output = socket.getOutputStream().buffered()
        val first = line(input).split(' ')
        if (first.size != 3 || first[0] !in setOf("GET", "HEAD")) { status(output, 400); return }
        val uri = resolve(first[1]) ?: run { status(output, 404); return }
        var range: LongRange? = null
        var headerCount = 0
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            if (++headerCount > 40) { status(output, 400); return }
            if (header.startsWith("Range:", true)) {
                range = parseRange(header.substringAfter(':').trim()) ?: run { status(output, 416); return }
            }
        }
        val source = factory.createDataSource()
        var sent = false
        try {
            val playlist = first[1].endsWith(".m3u8", true)
            val offset = if (playlist) 0L else range?.first ?: 0L
            val available = source.open(DataSpec.Builder().setUri(Uri.parse(uri)).setPosition(offset).build())
            val buffer = ByteArray(32 * 1024)
            val prefixBytes = if (offset == 0L) {
                var n = 0
                while (n < 7) { val count = source.read(buffer, n, 7 - n); if (count <= 0) break; n += count }
                buffer.copyOf(n)
            } else byteArrayOf()
            if (prefixBytes.decodeToString() == "#EXTM3U") {
                val bytes = ByteArrayOutputStream()
                bytes.write(prefixBytes)
                while (true) {
                    val n = source.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    if (n == 0 || bytes.size() + n > 4 * 1024 * 1024) throw IOException("Invalid playlist size")
                    bytes.write(buffer, 0, n)
                }
                val original = bytes.toByteArray()
                val manifest = preparePlaylist?.let { it(original) ?: throw IOException("Invalid sender playlist") } ?: original
                val base = URI(source.uri?.toString() ?: uri)
                val rewritten = rewritePlaylist(manifest.decodeToString()) { ref, nested -> register(base.resolve(ref).toString(), nested) }.encodeToByteArray()
                val start = range?.first ?: 0
                if (start >= rewritten.size) { status(output, 416); return }
                val last = minOf(range?.last ?: Long.MAX_VALUE, rewritten.size - 1L)
                val length = last - start + 1
                sent = true
                response(output, "application/vnd.apple.mpegurl", length, range?.let { "bytes $start-$last/${rewritten.size}" })
                if (first[0] == "GET") output.write(rewritten, start.toInt(), length.toInt())
            } else {
                if (offset == 0L && (range?.first ?: 0L) > 0L) {
                    status(output, 416)
                    return
                }
                val total = if (available >= 0) Math.addExact(offset, available) else -1
                val requested = range?.takeIf { it.last != Long.MAX_VALUE }?.let { it.last - it.first + 1 }
                var left = when { available < 0 -> requested ?: -1; requested == null -> available; else -> minOf(requested, available) }
                if (range != null && (left == 0L || (left < 0 && offset > 0))) { status(output, 416); return }
                val contentRange = if (range != null && left > 0) "bytes $offset-${offset + left - 1}/${if (total < 0) "*" else total}" else null
                val type = source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }
                    ?.value?.firstOrNull()?.substringBefore(';')?.takeIf { SAFE_MIME.matches(it) } ?: "application/octet-stream"
                sent = true
                response(output, type, left, contentRange)
                if (first[0] == "GET") {
                    val n = if (left < 0) prefixBytes.size else minOf(left, prefixBytes.size.toLong()).toInt()
                    output.write(prefixBytes, 0, n)
                    if (left >= 0) left -= n
                    while (left != 0L && !socket.isClosed) {
                        val count = source.read(buffer, 0, if (left < 0) buffer.size else minOf(left, buffer.size.toLong()).toInt())
                        if (count <= 0) break
                        output.write(buffer, 0, count)
                        if (left > 0) left -= count
                    }
                }
            }
            output.flush()
        } catch (_: Exception) {
            if (!sent) status(output, 502)
        } finally { source.close() }
    }
    private fun line(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() < 4096) {
            when (val value = input.read()) {
                -1 -> throw IOException("Incomplete request")
                10 -> return bytes.toString("US-ASCII").trimEnd('\r')
                else -> bytes.write(value)
            }
        }
        throw IOException("Request header too large")
    }
    private fun status(out: OutputStream, code: Int) {
        out.write("HTTP/1.1 $code Error\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush()
    }
    private fun response(out: OutputStream, type: String, length: Long, range: String?) {
        val header = buildString {
            append(if (range == null) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\nContent-Range: $range\r\n")
            append("Content-Type: $type\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
            if (length >= 0) append("Content-Length: $length\r\n")
            append("\r\n")
        }
        out.write(header.toByteArray()); out.flush()
    }
    override fun close() {
        server.close(); workers.shutdownNow(); clients.forEach { it.close() }
        synchronized(this) { resources.clear() }
    }
    companion object {
        private val SAFE_MIME = Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+")
        private val URI_ATTRIBUTE = Regex("\\bURI=\"([^\"]+)\"")
        internal fun parseRange(header: String): LongRange? {
            val match = Regex("bytes=([0-9]+)-([0-9]*)", RegexOption.IGNORE_CASE).matchEntire(header) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].let { if (it.isEmpty()) Long.MAX_VALUE else it.toLongOrNull() ?: return null }
            return (start..end).takeIf { start <= end && start < Long.MAX_VALUE }
        }
        internal fun rewritePlaylist(text: String, link: (String, Boolean) -> String): String {
            require(text.lineSequence().firstOrNull()?.trim() == "#EXTM3U")
            var nextPlaylist = false
            return text.lineSequence().joinToString("\n") { line ->
                when {
                    line.startsWith("#") -> {
                        if (line.startsWith("#EXT-X-STREAM-INF:")) nextPlaylist = true
                        URI_ATTRIBUTE.replace(line) { match ->
                            val nested = line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")
                            "URI=\"${link(match.groupValues[1], nested)}\""
                        }
                    }
                    line.isBlank() -> line
                    else -> link(line.trim(), nextPlaylist).also { nextPlaylist = false }
                }
            }
        }
    }
}
