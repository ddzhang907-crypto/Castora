package com.echo.xcast.miracast.wire

import java.nio.ByteBuffer
import java.nio.ByteOrder

class TsRtpPacketizer(var ssrc: Int, var sequence: Int, private val originUs: Long, private val timestampBase: Int, mtu: Int = 1500) {
    private val perPacket = minOf(7, (mtu - 40) / 188).also { require(it >= 1) }
    var packetCount = 0L; private set
    var octetCount = 0L; private set
    fun timestamp(nowUs: Long): Int = (timestampBase.toLong() + (nowUs - originUs) * 90 / 1000).toInt()
    fun packetize(ts: List<ByteArray>, nowUs: Long, discontinuity: Boolean = false): List<ByteArray> = ts.chunked(perPacket).mapIndexed { index, group ->
        require(group.all { it.size == 188 && it[0] == 0x47.toByte() })
        ByteBuffer.allocate(12 + group.size * 188).order(ByteOrder.BIG_ENDIAN)
            .put(0x80.toByte()).put((33 or if (discontinuity && index == 0) 128 else 0).toByte())
            .putShort((sequence++ and 65535).toShort()).putInt(timestamp(nowUs)).putInt(ssrc).apply { group.forEach { put(it) } }.array()
    }
    /** Count actual transmissions, excluding injected loss; include duplicated datagrams actually sent. */
    fun sent(packet: ByteArray) { packetCount++; octetCount += packet.size - 12 }
    fun restart(newSsrc: Int) { ssrc = newSsrc; sequence = 0; packetCount = 0; octetCount = 0 }
}

object Rtcp {
    data class ReceiverReport(val fractionLost: Int, val lost: Int, val highest: Long, val jitter: Long, val lsr: Long, val dlsr: Long)
    fun senderReport(ssrc: Int, wallMs: Long, rtpTime: Int, packets: Long, octets: Long): ByteArray {
        val ntpSeconds = wallMs / 1000 + 2_208_988_800L
        val fraction = (wallMs % 1000) * 0x1_0000_0000L / 1000
        val cname = "XCastSource".toByteArray(Charsets.US_ASCII)
        val sdesSize = (4 + 4 + 2 + cname.size + 1 + 3) / 4 * 4
        return ByteBuffer.allocate(28 + sdesSize).order(ByteOrder.BIG_ENDIAN)
            .put(0x80.toByte()).put(200.toByte()).putShort(6).putInt(ssrc)
            .putInt(ntpSeconds.toInt()).putInt(fraction.toInt()).putInt(rtpTime).putInt(packets.toInt()).putInt(octets.toInt())
            .put(0x81.toByte()).put(202.toByte()).putShort((sdesSize / 4 - 1).toShort()).putInt(ssrc)
            .put(1).put(cname.size.toByte()).put(cname).array()
    }
    fun bye(ssrc: Int) = ByteBuffer.allocate(8).put(0x81.toByte()).put(203.toByte()).putShort(1).putInt(ssrc).array()
    fun reports(bytes: ByteArray, expectedSsrc: Int): List<ReceiverReport> {
        return RtcpCodec.decode(bytes).flatMap { packet -> when (packet) {
            is RtcpCodec.Sr -> packet.reports
            is RtcpCodec.Rr -> packet.reports
            else -> emptyList()
        } }.filter { it.ssrc.toInt() == expectedSsrc }.map {
            ReceiverReport(it.fractionLost, it.lost, it.highest, it.jitter, it.lsr, it.dlsr)
        }
    }
    fun rttMs(nowWallMs: Long, report: ReceiverReport): Long? {
        if (report.lsr == 0L) return null
        val middle = (((nowWallMs / 1000 + 2_208_988_800L) shl 16) + nowWallMs % 1000 * 65536 / 1000) and 0xffffffffL
        val ticks = (middle - report.lsr - report.dlsr) and 0xffffffffL
        return (ticks * 1000 / 65536).takeIf { it < 60000 }
    }
}
