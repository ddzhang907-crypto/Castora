package com.echo.xcast.miracast.transport

import java.nio.ByteBuffer
import java.nio.ByteOrder

object RtcpReports {
    data class SenderReport(val ssrc: Long, val ntpMiddle: Long)
    /** Validate the entire compound datagram before accepting timing or learning a port. */
    fun senderReport(bytes: ByteArray, size: Int, expectedSsrc: Long?): SenderReport? {
        if (expectedSsrc == null) return null
        val packets = runCatching { com.echo.xcast.miracast.wire.RtcpCodec.decode(bytes, size) }.getOrNull() ?: return null
        if (packets.any { packet ->
            when (packet) {
                is com.echo.xcast.miracast.wire.RtcpCodec.Sr -> packet.ssrc != expectedSsrc
                is com.echo.xcast.miracast.wire.RtcpCodec.Rr -> packet.ssrc != expectedSsrc
                is com.echo.xcast.miracast.wire.RtcpCodec.Sdes -> packet.chunks.keys.any { it != expectedSsrc }
                is com.echo.xcast.miracast.wire.RtcpCodec.App -> packet.ssrc != expectedSsrc
                is com.echo.xcast.miracast.wire.RtcpCodec.Bye -> packet.sources.any { it != expectedSsrc }
                else -> false
            }
        }) return null
        val reports = packets.filterIsInstance<com.echo.xcast.miracast.wire.RtcpCodec.Sr>()
        return reports.lastOrNull()?.let { SenderReport(it.ssrc, it.ntpMiddle) }
    }
    fun encode(receiverSsrc: Int, stats: RtpReceptionStats.Report): ByteArray {
        val cname = "XCast".toByteArray(Charsets.US_ASCII)
        return ByteBuffer.allocate(48).order(ByteOrder.BIG_ENDIAN)
            .put(0x81.toByte()).put(201.toByte()).putShort(7).putInt(receiverSsrc)
            .putInt(stats.ssrc.toInt()).putInt((stats.fractionLost shl 24) or (stats.lost.toInt() and 0xffffff))
            .putInt(stats.highest.toInt()).putInt(stats.jitter.toInt()).putInt(stats.lsr.toInt()).putInt(stats.dlsr.toInt())
            .put(0x81.toByte()).put(202.toByte()).putShort(3).putInt(receiverSsrc)
            .put(1).put(cname.size.toByte()).put(cname).put(0).array()
    }
}
