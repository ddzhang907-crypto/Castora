package com.echo.xcast.miracast.wire

/** HDCP IIA transport metadata. Cryptography and key ownership are deliberately absent. */
object HdcpPes {
    val registration get() = byteArrayOf(5, 5, 0x48, 0x44, 0x43, 0x50, 0x20)
    fun registered(descriptors: ByteArray): Boolean {
        var offset = 0
        var found = false
        while (offset < descriptors.size) {
            require(offset + 2 <= descriptors.size)
            val length = descriptors[offset + 1].toInt() and 255
            val end = offset + 2 + length
            require(end <= descriptors.size)
            if (descriptors.copyOfRange(offset, end).contentEquals(registration)) found = true
            offset = end
        }
        return found
    }
    fun encode(streamCounter: Int, inputCounter: Long): ByteArray {
        val bytes = ByteArray(16); var bit = 0
        fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) {
            val pos = bit++; bytes[pos / 8] = (bytes[pos / 8].toInt() or (((value ushr i) and 1).toInt() shl (7 - pos % 8))).toByte()
        } }
        put(0, 13); put(streamCounter.toLong() ushr 30, 2); put(1, 1)
        put(streamCounter.toLong() ushr 15, 15); put(1, 1); put(streamCounter.toLong(), 15); put(1, 1)
        put(0, 11); put(inputCounter ushr 60, 4); put(1, 1)
        for (shift in listOf(45, 30, 15, 0)) { put(inputCounter ushr shift, 15); put(1, 1) }
        return bytes
    }
    fun decode(bytes: ByteArray): Pair<Int, Long> {
        require(bytes.size == 16); var bit = 0
        fun get(count: Int): Long { var value = 0L; repeat(count) {
            val pos = bit++; value = (value shl 1) or ((bytes[pos / 8].toInt() ushr (7 - pos % 8)) and 1).toLong()
        }; return value }
        require(get(13) == 0L)
        var stream = get(2); require(get(1) == 1L)
        repeat(2) { stream = (stream shl 15) or get(15); require(get(1) == 1L) }
        require(get(11) == 0L)
        var input = get(4); require(get(1) == 1L)
        repeat(4) { input = (input shl 15) or get(15); require(get(1) == 1L) }
        return stream.toInt() to input
    }
}
