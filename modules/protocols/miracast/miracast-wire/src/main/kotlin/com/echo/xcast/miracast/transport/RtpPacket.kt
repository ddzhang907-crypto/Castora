package com.echo.xcast.miracast.transport

/** A parsed view borrows the receive buffer until the next socket read. Retain only across that boundary. */
class RtpPacket private constructor(val sequence: Int, val timestamp: Long, val ssrc: Long, val payload: ByteArray,
    val offset: Int, val length: Int, private val borrowed: Boolean) {
    constructor(sequence: Int, timestamp: Long, ssrc: Long, payload: ByteArray) :
        this(sequence, timestamp, ssrc, payload, 0, payload.size, false)
    fun retain(): RtpPacket = if (borrowed)
        RtpPacket(sequence, timestamp, ssrc, payload.copyOfRange(offset, offset + length)) else this

    companion object {
        fun parse(data: ByteArray, size: Int): RtpPacket? = parseView(data, size)?.retain()
        fun parseView(data: ByteArray, size: Int): RtpPacket? {
            if (size < 12 || size > data.size) return null
            fun u(i: Int) = data[i].toInt() and 255
            fun word(i: Int) = (u(i) shl 8) or u(i + 1)
            fun dword(i: Int) = (word(i).toLong() shl 16) or word(i + 2).toLong()
            val type = u(1) and 127
            if (u(0) ushr 6 != 2 || type != 33 && type != 96) return null
            var offset = 12 + (u(0) and 15) * 4
            if (offset > size) return null
            if (u(0) and 16 != 0) {
                if (offset + 4 > size) return null
                offset += 4 + word(offset + 2) * 4
            }
            val padding = if (u(0) and 32 != 0) u(size - 1) else 0
            if (u(0) and 32 != 0 && padding == 0 || offset >= size - padding) return null
            val length = size - padding - offset
            if (length % 188 != 0) return null
            var position = offset
            while (position < size - padding) {
                if (u(position) != 0x47) return null
                position += 188
            }
            return RtpPacket(word(2), dword(4), dword(8), data, offset, length, borrowed = true)
        }
    }
}
