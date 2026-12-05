package app.castora.airplay

import app.castora.core.SenderResources
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** One queue per playback item. Media3 workers may wait; the single protocol pump never waits for data. */
internal class SenderReads : SenderResources {
    private class Read(val uri: String, val position: Long, val length: Long) {
        val ready = CountDownLatch(1)
        var sent = false
        var retried = false
        var result: ByteArray? = null
        fun range() = if (position == 0L && length < 0) "" else "bytes=$position-" + if (length < 0) "" else (position + length - 1).toString()
    }
    private val pending = linkedMapOf<Long, Read>()
    private val completed = linkedMapOf<Long,String>()
    private var closed = false
    override fun read(uri: String, position: Long, length: Long): ByteArray {
        if ((!SenderResources.handles(uri) && !uri.startsWith("http://") && !uri.startsWith("https://")) ||
            uri.length > 4096 || uri.any { it <= ' ' || it == '\\' } ||
            position < 0 || length < -1 || (length > 0 && position > Long.MAX_VALUE - length))
            throw IOException("Invalid sender resource")
        if (length == 0L) return byteArrayOf()
        val request = Read(uri, position, length)
        val id = synchronized(this) {
            if (closed || pending.size >= 6) throw IOException("Sender resource unavailable")
            ids.getAndIncrement().also { pending[it] = request }
        }
        try {
            if (!request.ready.await(8, TimeUnit.SECONDS)) throw IOException("Sender resource timed out")
            return request.result ?: throw IOException("Sender resource unavailable")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Sender resource cancelled")
        } finally { synchronized(this) { pending.remove(id) } }
    }
    @Synchronized fun take(): Array<String>? {
        val (id, request) = pending.entries.firstOrNull { !it.value.sent } ?: return null
        request.sent = true
        return arrayOf(id.toString(), request.uri, request.range())
    }
    @Synchronized fun deliver(id: Long, uri: String, status: Int, contentRange: String, data: ByteArray): Int {
        val request = pending[id] ?: return if (completed[id] == uri) 200 else 410
        if (!request.sent || uri != request.uri) return 409
        if (request.ready.count == 0L) return 200
        val first = when (status) {
            0 -> if (request.range().isEmpty() && data.isNotEmpty() && contentRange.isEmpty()) 0L else return 400
            200 -> request.position
            206 -> {
                val match = rangePattern.matchEntire(contentRange) ?: return 400
                val start = match.groupValues[1].toLongOrNull() ?: return 400
                val end = match.groupValues[2].toLongOrNull() ?: return 400
                val total = match.groupValues[3].toLongOrNull() ?: return 400
                if (request.range().isEmpty() || start != request.position || end < start || end >= total ||
                    end - start + 1 != data.size.toLong() || (request.length >= 0 && data.size > request.length)) return 400
                0L
            }
            else -> { request.ready.countDown(); return 200 }
        }
        if (first > data.size) { request.ready.countDown(); return 416 }
        val end = if (request.length < 0) data.size else minOf(data.size.toLong(), first + request.length).toInt()
        request.result = if (first == 0L && end == data.size) data else data.copyOfRange(first.toInt(), end)
        if (completed.size >= 32) completed.remove(completed.keys.first())
        completed[id] = uri
        request.ready.countDown()
        return 200
    }
    @Synchronized fun retry() {
        pending.values.filter { it.sent && !it.retried && it.ready.count > 0 }.forEach { it.sent = false; it.retried = true }
    }
    @Synchronized override fun close() {
        closed = true
        pending.values.forEach { it.ready.countDown() }
        pending.clear()
        completed.clear()
    }
    companion object {
        private val ids = AtomicLong()
        private val rangePattern = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)")
    }
}
