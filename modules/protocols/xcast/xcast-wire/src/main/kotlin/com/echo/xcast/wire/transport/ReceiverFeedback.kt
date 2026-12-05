package com.echo.xcast.wire.transport

import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.ReceivePressure
import com.echo.xcast.wire.Rtcp
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.SenderClock
import com.echo.xcast.wire.adaptive.CongestionReception
import com.echo.xcast.wire.adaptive.FeedbackBudget
import com.echo.xcast.wire.adaptive.RtpReception
import com.echo.xcast.wire.adaptive.TransportHealth

/** Transport-scoped receiver reporting. No sockets or Android/playback dependencies. */
class ReceiverFeedback(private val config: MediaConfig, private val feedbackSsrc: Long) {
    private val video = RtpReception(config.video.ssrc, 90_000)
    private val audio = config.audio?.let { RtpReception(it.ssrc, 48_000) }
    private val cname = RtcpPacket.Cname(feedbackSsrc, "xcast-${feedbackSsrc.toString(16)}")
    // Budget against the lowest negotiable media rate, even after the sender reduces its target.
    private val budget = FeedbackBudget(.04, 500_000 + if (audio != null) 128_000 else 0)
    // Packet feedback cannot starve the receiver/decoder report or urgent recovery traffic.
    private val congestionBudget = FeedbackBudget(.025, 500_000)
    private var lastReportUs: Long? = null
    private var sequence = 0L
    private var expired = 0L
    private var pliAt = Long.MIN_VALUE / 2
    private val videoCongestion = CongestionReception(config.video.ssrc)
    private val audioCongestion = config.audio?.let { CongestionReception(it.ssrc) }
    private val fecCongestion = if (config.shortFec) CongestionReception(config.fecSsrc) else null
    private val clock = SenderClock(System.nanoTime() / 1000, System.currentTimeMillis())
    private var lastCongestionUs = Long.MIN_VALUE / 2
    private var congestionRate = 500_000
    private var trafficBytes = 0L
    private var trafficSince: Long? = null
    fun video(packet: VideoPacketView, size: Int, nowUs: Long) {
        if (packet.ssrc == config.video.ssrc) {
            video.receive(packet.sequence, packet.timestamp, size, nowUs)
            videoCongestion.receive(packet.sequence, nowUs); traffic(size, nowUs)
        }
    }
    fun audio(packet: AudioRtp, size: Int, nowUs: Long) {
        if (packet.ssrc == config.audio?.ssrc) {
            audio?.receive(packet.sequence, packet.timestamp, size, nowUs)
            audioCongestion?.receive(packet.sequence, nowUs); traffic(size, nowUs)
        }
    }
    private fun traffic(size: Int, nowUs: Long) {
        trafficBytes += size + 28
        val since = trafficSince ?: nowUs.also { trafficSince = it }
        if (nowUs - since >= 200_000) {
            congestionRate = (trafficBytes * 8_000_000 / (nowUs - since)).coerceIn(500_000, 20_000_000).toInt()
            trafficBytes = 0; trafficSince = nowUs
        }
    }
    fun fec(bytes: ByteArray, size: Int, nowUs: Long) {
        if (size !in 28..1200 || size > bytes.size || bytes[0].toInt() and 255 != 128 || bytes[1].toInt() and 255 != 99) return
        val b = java.nio.ByteBuffer.wrap(bytes)
        if (b.getInt(8).toLong() and 0xffff_ffffL != config.fecSsrc) return
        fecCongestion?.receive(b.getShort(2).toInt() and 65535, nowUs); traffic(size, nowUs)
    }
    fun congestion(nowUs: Long): ByteArray? {
        if (!config.congestionFeedback || nowUs - lastCongestionUs < 50_000) return null
        // A budget rejection must neither rebuild a large report for every arriving
        // datagram nor consume its unsent sequence range.
        lastCongestionUs = nowUs
        // Even after a bandwidth collapse, the largest pending block must fit the
        // low-rate token bucket, otherwise its unsent cursor can never progress.
        val videoLimit = (congestionRate / 20_000).coerceIn(64, 400)
        val histories = listOfNotNull(videoCongestion to videoLimit, audioCongestion?.let { it to 32 }, fecCongestion?.let { it to 32 })
        val reports = histories.mapNotNull { (history, limit) -> history.report(nowUs, limit, advance = false)?.let { history to it } }
        val blocks = reports.map { it.second }
        if (blocks.isEmpty()) return null
        val packet = RtcpPacket.Congestion(feedbackSsrc, blocks, (clock.ntp(nowUs) ushr 16) and 0xffff_ffffL)
        val bytes = Rtcp.compound(RtcpPacket.Receiver(feedbackSsrc, emptyList()), cname, packet)
        if (!congestionBudget.allow(bytes.size, nowUs, congestionRate)) return null
        reports.forEach { (history, block) -> history.reported(block) }
        return bytes
    }
    fun receive(bytes: ByteArray, size: Int, nowUs: Long) {
        val packets = Rtcp.parse(bytes, size) ?: return
        packets.filterIsInstance<RtcpPacket.Sender>().forEach {
            video.senderReport(it, nowUs); audio?.senderReport(it, nowUs)
        }
    }
    fun report(nowUs: Long, expiredAu: Long, receiveAgeUs: Long, decodeAgeUs: Long,
        decoded: Long, presented: Long, playbackWindowMs: Long, ingress: ReceivePressure? = null,
        health: TransportHealth? = null): ByteArray? {
        val last = lastReportUs
        if (last != null && nowUs - last < if (config.congestionFeedback) 200_000 else 100_000) return null
        if (!budget.allow((if (ingress != null) 240 else 200) + (if (health != null) 60 else 0), nowUs, if (config.congestionFeedback) congestionRate else 500_000 + if (audio != null) 128_000 else 0)) return null
        val v = video.snapshot(nowUs); val a = audio?.snapshot(nowUs)
        val stats = NetworkFeedback(config.generation.toLong(), sequence++ and 0xffff_ffffL,
            if (last == null) 100 else ((nowUs - last) / 1000).coerceIn(1, 10_000),
            v.expected, v.received, v.bytes, a?.received ?: 0, a?.bytes ?: 0,
            (expiredAu - expired).coerceAtLeast(0), receiveAgeUs, decodeAgeUs, decoded, presented, playbackWindowMs)
        lastReportUs = nowUs; expired = expiredAu
        return Rtcp.compound(listOfNotNull(RtcpPacket.Receiver(feedbackSsrc, listOfNotNull(v.report, a?.report)), cname,
            RtcpPacket.App(feedbackSsrc, stats), ingress?.let { RtcpPacket.Ingress(feedbackSsrc, stats.generation, stats.sequence, it) },
            health?.let { RtcpPacket.Health(feedbackSsrc, stats.generation, stats.sequence, it) }))
    }
    fun recovery(nowUs: Long, missing: List<Int> = emptyList(), pli: Boolean = false): ByteArray? {
        if (pli && nowUs - pliAt < 500_000 || !pli && missing.isEmpty()) return null
        val feedback = if (pli) RtcpPacket.Pli(feedbackSsrc, config.video.ssrc)
            else RtcpPacket.Nack(feedbackSsrc, config.video.ssrc, missing.take(64))
        val bytes = Rtcp.compound(RtcpPacket.Receiver(feedbackSsrc, emptyList()), cname, feedback)
        if (!budget.allow(bytes.size, nowUs, urgent = true)) return null
        if (pli) pliAt = nowUs
        return bytes
    }
}
