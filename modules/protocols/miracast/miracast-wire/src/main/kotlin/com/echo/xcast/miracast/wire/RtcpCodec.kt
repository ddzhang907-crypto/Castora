package com.echo.xcast.miracast.wire

import java.nio.ByteBuffer

/** One bounded parser for both roles. No packet mutates statistics until the whole datagram validates. */
object RtcpCodec {
    data class Block(val ssrc: Long, val fractionLost: Int, val lost: Int, val highest: Long,
        val jitter: Long, val lsr: Long, val dlsr: Long)
    sealed interface Packet
    data class Sr(val ssrc: Long, val ntpSeconds: Long, val ntpFraction: Long, val rtp: Long,
        val packets: Long, val octets: Long, val reports: List<Block>) : Packet {
        val ntpMiddle get() = ((ntpSeconds and 65535) shl 16) or (ntpFraction ushr 16)
    }
    data class Rr(val ssrc: Long, val reports: List<Block>) : Packet
    data class Sdes(val chunks: Map<Long, Map<Int, ByteArray>>) : Packet
    data class Bye(val sources: List<Long>, val reason: String?) : Packet
    data class App(val ssrc: Long, val subtype: Int, val name: Int, val payload: ByteArray) : Packet
    data class Unknown(val type: Int) : Packet

    fun decode(bytes: ByteArray, size: Int = bytes.size): List<Packet> {
        require(size in 4..minOf(bytes.size, 65535) && size % 4 == 0)
        fun u(i: Int) = bytes[i].toInt() and 255
        fun word(i: Int) = ByteBuffer.wrap(bytes, i, 4).int.toLong() and 0xffffffffL
        fun block(p: Int) = Block(word(p), u(p + 4),
            (((u(p + 5) shl 16) or (u(p + 6) shl 8) or u(p + 7)) shl 8) shr 8,
            word(p + 8), word(p + 12), word(p + 16), word(p + 20))
        val result = ArrayList<Packet>()
        var p = 0
        while (p < size) {
            require(p + 4 <= size && u(p) ushr 6 == 2)
            val count = u(p) and 31
            val length = (((u(p + 2) shl 8) or u(p + 3)) + 1) * 4
            require(length <= size - p)
            val pad = if (u(p) and 32 != 0) u(p + length - 1).also {
                require(p + length == size && it in 1..length - 4)
            } else 0
            val end = p + length - pad
            result += when (val type = u(p + 1)) {
                200, 201 -> {
                    val base = if (type == 200) 28 else 8
                    require(end - p == base + count * 24)
                    val reports = List(count) { block(p + base + it * 24) }
                    if (type == 200) Sr(word(p + 4), word(p + 8), word(p + 12), word(p + 16), word(p + 20), word(p + 24), reports)
                    else Rr(word(p + 4), reports)
                }
                202 -> {
                    var cursor = p + 4
                    val chunks = linkedMapOf<Long, Map<Int, ByteArray>>()
                    repeat(count) {
                        require(cursor + 4 <= end)
                        val ssrc = word(cursor); cursor += 4
                        val items = linkedMapOf<Int, ByteArray>()
                        while (true) {
                            require(cursor < end)
                            val item = u(cursor++)
                            if (item == 0) {
                                while ((cursor - p) % 4 != 0) { require(cursor < end && u(cursor++) == 0) }
                                break
                            }
                            require(cursor < end)
                            val n = u(cursor++); require(cursor + n <= end)
                            require(items.put(item, bytes.copyOfRange(cursor, cursor + n)) == null)
                            cursor += n
                        }
                        require(chunks.put(ssrc, items) == null)
                    }
                    require(cursor == end); Sdes(chunks)
                }
                203 -> {
                    require(p + 4 + count * 4 <= end)
                    val sources = List(count) { word(p + 4 + it * 4) }
                    var cursor = p + 4 + count * 4
                    val reason = if (cursor < end) {
                        val n = u(cursor++); require(cursor + n <= end)
                        String(bytes, cursor, n, Charsets.UTF_8).also { cursor += n }
                    } else null
                    require(end - cursor <= 3)
                    while (cursor < end) require(u(cursor++) == 0)
                    Bye(sources, reason)
                }
                204 -> {
                    require(end - p >= 12)
                    App(word(p + 4), count, word(p + 8).toInt(), bytes.copyOfRange(p + 12, end))
                }
                else -> Unknown(type)
            }
            p += length
        }
        return result
    }
}

/** Correlate only SRs actually sent in this SSRC epoch; monotonic time survives wall-clock changes. */
class RtcpRoundTrip {
    private val sent = linkedMapOf<Long, Long>()
    fun record(ntpMiddle: Long, nowUs: Long) {
        sent[ntpMiddle] = nowUs
        while (sent.size > 32) sent.remove(sent.keys.first())
    }
    fun reset() = sent.clear()
    fun milliseconds(lsr: Long, dlsr: Long, nowUs: Long): Long? {
        if (lsr == 0L) return null // RFC 3550: no sender report has been received.
        val at = sent[lsr] ?: return null
        val elapsed = nowUs - at - dlsr * 1_000_000L / 65536
        return (elapsed / 1000).takeIf { elapsed >= 0 && it < 60_000 }
    }
}
