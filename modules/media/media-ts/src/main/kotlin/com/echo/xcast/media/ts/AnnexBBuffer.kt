package com.echo.xcast.media.ts

/** Owned, bounded NAL input. Consuming a prefix moves a cursor instead of copying the suffix. */
internal class AnnexBBuffer {
    private var bytes = byteArrayOf()
    private var start = 0
    private var end = 0
    val size get() = end - start
    fun isEmpty() = size == 0
    fun isNotEmpty() = size != 0
    fun startCode(from: Int): Pair<Int, Int>? {
        var i = start + from
        while (i < end - 2) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) {
                if (bytes[i + 2] == 1.toByte()) return i - start to 3
                if (i + 3 < end && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte()) return i - start to 4
            }
            i++
        }
        return null
    }
    fun append(input: ByteArray, offset: Int = 0, length: Int = input.size - offset) {
        require(offset >= 0 && length >= 0 && offset <= input.size - length)
        val retained = size
        val needed = retained + length
        require(needed <= TsDemuxer.MAX_SAMPLE_BYTES)
        if (needed > bytes.size) {
            val capacity = maxOf(needed, maxOf(4096, bytes.size * 2)).coerceAtMost(TsDemuxer.MAX_SAMPLE_BYTES)
            bytes = ByteArray(capacity).also { bytes.copyInto(it, 0, start, end) }
            start = 0; end = retained
        } else if (end + length > bytes.size) {
            bytes.copyInto(bytes, 0, start, end)
            start = 0; end = retained
        }
        input.copyInto(bytes, end, offset, offset + length)
        end += length
    }
    fun copyOfRange(from: Int, to: Int): ByteArray {
        require(from in 0..to && to <= size)
        return bytes.copyOfRange(start + from, start + to)
    }
    fun discard(count: Int) {
        require(count in 0..size)
        start += count
        if (start == end) clear()
    }
    fun clear() { start = 0; end = 0 }
}
