package com.echo.xcast.miracast.transport

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.SocketException
import com.echo.xcast.miracast.sink.SinkDiscontinuity
import com.echo.xcast.miracast.sink.SinkMediaPort
import java.util.concurrent.atomic.AtomicBoolean

/** Sockets are bound to this P2P interface address, never to the process default Network. */
class RtpReceiver(local: InetAddress, private val remote: InetAddress, private val producer: SinkMediaPort,
    private val diagnostic: (String) -> Unit = {}, private val firstPacket: () -> Unit = {},
    private val nowUs: () -> Long = { System.nanoTime() / 1000 },
    private val rtcpDiagnostics: () -> Boolean = { false },
    private val ingressFactory: RtpIngress.Factory = RtpIngress.DATAGRAM) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val sockets = allocate(local)
    private val rtp = sockets.first
    private val rtcp = sockets.second
    private val actualReceiveBufferBytes = rtp.receiveBufferSize
    private val statistics = RtpReceptionStats()
    val rtpPort get() = rtp.localPort
    val rtcpPort get() = rtcp.localPort
    @Volatile private var sourcePort: Int? = null
    @Volatile private var controlPort: Int? = null
    @Volatile private var expectedAtUs: Long? = null
    @Volatile private var paused = false
    @Volatile private var ingress: RtpIngress? = null
    fun playStarted() { expectedAtUs = nowUs(); paused = false }
    fun pause() { paused = true; expectedAtUs = null }
    fun configure(rtpPort: Int?, rtcpPort: Int?) { sourcePort = rtpPort; controlPort = rtcpPort }
    fun receive() {
        if (closed.get()) return
        val input = ingressFactory.open(rtp, remote, nowUs).also { ingress = it }
        // close() may have raced with construction/publication of the native reader.
        if (closed.get()) { input.close(); return }
        val data = ByteArray(65535)
        val packet = DatagramPacket(data, data.size)
        val reorder = RtpReorder({ value, time -> if (!paused) producer.offerPacket(value, time) },
            { producer.discontinuity(SinkDiscontinuity.PACKET_LOSS) }, statistics,
            { producer.discontinuity(SinkDiscontinuity.SOURCE_RESET) })
        var lastData = nowUs()
        val faults = com.echo.xcast.common.TransportFaultWindow()
        var sampledEpoch = -1L
        var lastDetail = lastData
        var lastLog = lastData
        var invalid = 0L
        var first = true
        fun report(reason: String) = diagnostic("RTP ssrc=${statistics.source()} received=${reorder.received} missing=${reorder.loss} " +
            "reordered=${reorder.recovered} duplicate=${reorder.duplicates} late=${reorder.late} invalid=$invalid " +
            "peak=${reorder.peak} waitUs=${reorder.waitedUs} direct=${reorder.direct} retained=${reorder.retained} " +
            "${producer.discardDiagnostics()} ${input.diagnostics()} report=$reason")
        try { while (!closed.get()) {
            try {
                packet.length = data.size
                val arrived = input.receive(packet)
                if (arrived == null) reorder.drain(minOf(nowUs(), input.pendingArrivalUs() ?: Long.MAX_VALUE)) else {
                    if (packet.address != remote || sourcePort?.let { packet.port != it } == true) continue
                    val value = RtpPacket.parseView(data, packet.length)
                    if (value == null) { invalid++; continue }
                    if (sourcePort == null) sourcePort = packet.port
                    lastData = nowUs()
                    if (first) {
                        first = false
                        diagnostic("RTP socket localPort=${rtp.localPort} requestedReceiveBuffer=$RECEIVE_BUFFER_BYTES actualReceiveBuffer=$actualReceiveBufferBytes ${input.diagnostics()}")
                        firstPacket()
                    }
                    reorder.accept(value, arrived)
                }
            } catch (_: SocketTimeoutException) { reorder.drain(nowUs()) }
            catch (failure: SocketException) { if (closed.get()) return else throw failure }
            if (first) expectedAtUs?.let { expected ->
                check(nowUs() - maxOf(lastData, expected) < 15_000_000) { "Miracast RTP timed out" }
            }
            val now = nowUs()
            producer.diagnosticLost = reorder.loss
            producer.diagnosticEpoch = reorder.diagnosticEpoch
            if (now - lastLog >= 500_000) {
                if (sampledEpoch != reorder.diagnosticEpoch) { faults.reset(); sampledEpoch = reorder.diagnosticEpoch }
                val phase = faults.sample(now, reorder.loss + reorder.recovered + reorder.duplicates + reorder.late + invalid)
                if (phase != null) report(phase)
                else if (producer.debugEnabled && now - lastDetail >= 2_000_000) { report("periodic"); lastDetail = now }
                lastLog = now
            }
        } } finally { input.close(); if (!first) report("closed") }
    }
    fun receiveControl() {
        val data = ByteArray(2048)
        val packet = DatagramPacket(data, data.size)
        val receiverSsrc = java.util.Random().nextInt()
        var lastReport = 0L
        var lastDetail = 0L
        var senderEnded = false
        while (!closed.get()) {
            try {
                packet.length = data.size; rtcp.receive(packet)
                if (packet.address != remote || controlPort?.let { packet.port != it } == true) continue
                val decoded = runCatching { com.echo.xcast.miracast.wire.RtcpCodec.decode(data, packet.length) }.getOrNull()
                val expected = statistics.source()
                val sender = RtcpReports.senderReport(data, packet.length, expected)
                if (sender != null) {
                    if (controlPort == null) controlPort = packet.port
                    statistics.senderReport(sender.ssrc, sender.ntpMiddle, nowUs()); senderEnded = false
                }
                if (decoded?.filterIsInstance<com.echo.xcast.miracast.wire.RtcpCodec.Bye>()?.any { expected in it.sources } == true) senderEnded = true
            } catch (_: SocketTimeoutException) { Unit }
            catch (failure: SocketException) { if (closed.get()) return else throw failure }
            val now = nowUs()
            val destination = controlPort
            if (!closed.get() && destination != null && now - lastReport >= 1_000_000) {
                statistics.report(now)?.let {
                    val report = RtcpReports.encode(receiverSsrc, it)
                    try { rtcp.send(DatagramPacket(report, report.size, remote, destination)) }
                    catch (failure: SocketException) { if (!closed.get()) throw failure }
                    lastReport = now
                    if (rtcpDiagnostics() && now - lastDetail >= 2_000_000) {
                        diagnostic("RTCP RR ssrc=${it.ssrc} lost=${it.lost} fraction=${it.fractionLost} jitter=${it.jitter} lsr=${it.lsr} dlsr=${it.dlsr} senderEnded=$senderEnded")
                        lastDetail = now
                    }
                }
            }
        }
    }
    override fun close() { if (closed.compareAndSet(false, true)) { rtp.close(); rtcp.close(); ingress?.close() } }
    companion object {
        // Match XCastMediaBackend's bounded capacity for short IDR/network bursts.
        // The OS may cap this; report the read-back value instead of assuming it.
        private const val RECEIVE_BUFFER_BYTES = 2 * 1024 * 1024
        private fun allocate(local: InetAddress): Pair<DatagramSocket, DatagramSocket> {
            repeat(64) {
                val first = DatagramSocket(null)
                var second: DatagramSocket? = null
                try {
                    first.bind(InetSocketAddress(local, 0))
                    if (first.localPort % 2 != 0 || first.localPort == 65535) { first.close(); return@repeat }
                    second = DatagramSocket(null)
                    second.bind(InetSocketAddress(local, first.localPort + 1))
                    first.receiveBufferSize = RECEIVE_BUFFER_BYTES
                    // Configure before publication: close may win the race with worker start.
                    first.soTimeout = 10
                    second.soTimeout = 500
                    return first to second
                } catch (_: Exception) { second?.close(); first.close() }
            }
            error("No P2P RTP/RTCP socket pair available")
        }
    }
}
