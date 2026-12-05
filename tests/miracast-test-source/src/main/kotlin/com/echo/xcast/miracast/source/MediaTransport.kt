package com.echo.xcast.miracast.source

import java.net.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.PriorityQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import com.echo.xcast.miracast.hdcp.*
import com.echo.xcast.miracast.wire.HdcpPes
import com.echo.xcast.miracast.wire.RtcpCodec
import com.echo.xcast.miracast.wire.RtcpRoundTrip
import com.echo.xcast.media.ts.PesPayload

internal class SourceUdp private constructor(val rtp: DatagramSocket, val rtcp: DatagramSocket) : AutoCloseable {
    val ports get() = rtp.localPort to rtcp.localPort
    override fun close() { rtp.close(); rtcp.close() }
    companion object {
        fun bind(local: InetAddress): SourceUdp {
            repeat(100) {
                val rtp = DatagramSocket(null)
                var rtcp: DatagramSocket? = null
                try {
                    rtp.bind(InetSocketAddress(local, 0))
                    if (rtp.localPort and 1 == 0 && rtp.localPort < 65535) {
                        rtcp = DatagramSocket(null)
                        rtcp.bind(InetSocketAddress(local, rtp.localPort + 1))
                        rtp.sendBufferSize = 256 * 1024
                        rtcp.soTimeout = 1
                        return SourceUdp(rtp, rtcp)
                    }
                } catch (_: BindException) { } catch (failure: Throwable) { rtp.close(); rtcp?.close(); throw failure }
                rtp.close(); rtcp?.close()
            }
            error("Could not allocate an even RTP/RTCP port pair")
        }
    }
}

internal class MediaTransport(private val sockets: SourceUdp, private val peer: InetAddress,
    private val destination: Pair<Int, Int?>, private val config: SourceConfig, private val mtu: Int,
    private val requestIdr: () -> Unit, private val log: (String, String) -> Unit, private val raw: Boolean = false,
    private val protection: HdcpTransmitter? = null,
    private val rtcpDiagnostics: () -> Boolean = { config.rtcpDiagnostics }) {
    private class KeyChanged : RuntimeException()
    private val queue = AccessUnitQueue()
    private val rawQueue = Channel<ByteArray>(32)
    private val inputEnded = AtomicBoolean()
    val drained = CompletableDeferred<Unit>()
    suspend fun offerTs(bytes: ByteArray) { require(bytes.size in 188..65535 && bytes.size % 188 == 0); rawQueue.send(bytes) }
    fun finishInput() { inputEnded.set(true) }
    private val paused = AtomicBoolean()
    private val clearPending = AtomicBoolean()
    fun offer(unit: EncodedAccessUnit) { if (!paused.get()) queue.offer(unit, monotonicUs()) }
    fun pause(value: Boolean) { paused.set(value); if (!raw) { queue.clear(); clearPending.set(true) } }
    suspend fun run() {
        val context = currentCoroutineContext()
        val random = SecureRandom()
        val origin = monotonicUs()
        val wallOrigin = System.currentTimeMillis()
        check(!config.hdcp || protection != null)
        check(!raw || protection == null)
        var keyEpoch = protection?.status?.keyEpoch ?: 0L
        val mux = MpegTsMuxer(config.audio, origin, protection?.let { tx -> { track, bytes ->
            val encrypted = try { tx.encrypt(if (track == Track.VIDEO) 0 else 1, bytes) }
            catch (failure: Exception) {
                context.ensureActive()
                if (tx.status.state == HdcpState.RENEWING || tx.status.keyEpoch != keyEpoch) throw KeyChanged()
                throw failure
            }
            if (!tx.status.ready || encrypted.keyEpoch != keyEpoch) throw KeyChanged()
            check(encrypted.bytes.size == bytes.size) { "HDCP changed PES payload size" }
            PesPayload(encrypted.bytes, HdcpPes.encode(encrypted.streamCounter, encrypted.inputCounter))
        } }, if (protection != null) HdcpPes.registration else byteArrayOf(), if (protection != null) 16 else 1)
        val roundTrip = RtcpRoundTrip()
        var renewalAt = 0L
        val rtp = TsRtpPacketizer(random.nextInt(), random.nextInt(65536), origin, random.nextInt(), mtu)
        val faults = PacketFaults(config.faults, origin)
        val pending = PriorityQueue<ScheduledPacket>(compareBy<ScheduledPacket> { it.dueUs }.thenBy { it.order })
        val buffer = ByteArray(8192)
        var pendingBytes = 0
        var rtcpPort = destination.second
        var nextReport = origin + (2_500_000 * (0.5 + random.nextDouble())).toLong()
        var nextMetrics = origin + 5_000_000
        var nextReceive = origin
        var nextIdrRequest = origin
        var nextWire = origin
        var restarted = false
        var sequenceRestarted = false
        var jumped = false
        var shiftUs = 0L
        var marker = false
        var firstPacket = true
        var localDrops = 0L
        // Encoder bitrate is an average, not a packet-link speed. Shaping each large
        // IDR at that average made its first TS fragments older than the Sink's 100ms
        // freshness bound. Frame production controls average traffic; pace bursts at
        // 4x headroom. The explicit bandwidth fault remains an independent limit.
        val wireRate = (config.bitrate.toLong() + if (config.audio == AudioMode.LPCM) 1_536_000 else 128_000) * 4
        fun enqueue(ts: List<ByteArray>, now: Long) {
            rtp.packetize(ts, now, marker).forEach { bytes ->
                val intended = maxOf(now, nextWire)
                ByteBuffer.wrap(bytes).putInt(4, rtp.timestamp(intended))
                nextWire = if (raw) intended else intended + (bytes.size + 28) * 8_000_000L / wireRate
                faults.schedule(bytes, intended).forEach {
                    check(pendingBytes + it.bytes.size <= 8 * 1024 * 1024) { "Fault/pacer queue exceeded 8MiB" }
                    pending.add(it); pendingBytes += it.bytes.size
                }
            }
            if (ts.isNotEmpty()) marker = false
        }
        try {
            while (currentCoroutineContext().isActive) {
                val now = monotonicUs()
                val elapsed = (now - origin) / 1000
                if (protection != null && protection.status.keyEpoch != keyEpoch) {
                    keyEpoch = protection.status.keyEpoch
                    pending.clear(); pendingBytes = 0; queue.clear(); mux.discontinuity(); marker = true
                    nextWire = now; requestIdr()
                }
                if (protection != null && !protection.status.ready) {
                    currentCoroutineContext().ensureActive()
                    check(protection.status.state == HdcpState.RENEWING) { "HDCP lost: ${protection.status}" }
                    if (renewalAt == 0L) { renewalAt = now; pending.clear(); pendingBytes = 0; queue.clear(); mux.discontinuity() }
                    check(now - renewalAt < 10_000_000) { "HDCP renewal timeout" }
                    delay(10); continue
                }
                if (renewalAt != 0L) { renewalAt = 0; requestIdr(); nextWire = now }
                if (clearPending.getAndSet(false)) { pending.clear(); pendingBytes = 0; nextWire = now; mux.discontinuity(); marker = true }
                if (config.faults.restartAtMs > 0 && elapsed >= config.faults.restartAtMs && !restarted) {
                    pending.clear(); pendingBytes = 0
                    rtp.restart(random.nextInt()); roundTrip.reset(); mux.discontinuity(); marker = true; restarted = true
                    log("fault_restart", "ssrc=${rtp.ssrc.toUInt()} sequence=0")
                }
                if (config.faults.timestampJumpAtMs > 0 && elapsed >= config.faults.timestampJumpAtMs && !jumped) {
                    jumped = true; shiftUs = 5_000_000; mux.discontinuity(); marker = true
                    log("fault_timestamp_jump", "ptsShiftUs=$shiftUs")
                }
                if (config.faults.sequenceRestartAtMs > 0 && elapsed >= config.faults.sequenceRestartAtMs && !sequenceRestarted) {
                    pending.clear(); pendingBytes = 0
                    rtp.sequence = 0; sequenceRestarted = true
                    log("fault_sequence_restart", "ssrc=${rtp.ssrc.toUInt()} sequence=0")
                }
                if (!paused.get() && elapsed >= config.faults.firstMediaDelayMs) {
                    if (queue.dropped != localDrops) {
                        localDrops = queue.dropped
                        log("local_au_discard", queue.snapshot()); mux.discontinuity(); marker = true
                    }
                    if (!raw && queue.needsIdr && now >= nextIdrRequest) { requestIdr(); nextIdrRequest = now + 1_000_000 }
                    // Backpressure stays before mux; preserve a complete packetized AU once admitted.
                    if (raw) {
                        val bytes = rawQueue.tryReceive().getOrNull()
                        if (bytes != null) enqueue((bytes.indices step 188).map { bytes.copyOfRange(it, it + 188) }, now)
                        else if (inputEnded.get() && pending.isEmpty()) drained.complete(Unit)
                    } else if (nextWire - now < 200_000) {
                        val au = queue.poll(now)
                        if (au != null) {
                            val audioGap = au.track == Track.AUDIO && config.faults.audioGapDurationMs > 0 &&
                                elapsed >= config.faults.audioGapAtMs && elapsed < config.faults.audioGapAtMs + config.faults.audioGapDurationMs
                            if (!audioGap) {
                                val packets = try { mux.mux(if (shiftUs == 0L) au else au.copy(ptsUs = au.ptsUs + shiftUs), now) }
                                catch (_: KeyChanged) { pending.clear(); pendingBytes = 0; queue.clear(); mux.discontinuity(); continue }
                                enqueue(packets, now)
                            }
                        } else enqueue(mux.tick(now), now)
                    }
                    var burst = 0
                    while (pending.peek()?.dueUs?.let { it <= now } == true && burst++ < 64) {
                        context.ensureActive()
                        if (protection != null && (!protection.status.ready || protection.status.keyEpoch != keyEpoch)) break
                        val packet = pending.remove(); pendingBytes -= packet.bytes.size
                        sockets.rtp.send(DatagramPacket(packet.bytes, packet.bytes.size, peer, destination.first))
                        rtp.sent(packet.bytes)
                        if (firstPacket) { firstPacket = false; log("first_rtp", "ssrc=${rtp.ssrc.toUInt()} destination=${peer.hostAddress}:${destination.first}") }
                    }
                }
                if (now >= nextReceive) {
                    nextReceive = now + 10_000
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        sockets.rtcp.receive(packet)
                        if (packet.address == peer && (rtcpPort == null || packet.port == rtcpPort)) {
                            val reports = runCatching { Rtcp.reports(packet.data.copyOf(packet.length), rtp.ssrc) }.getOrNull()
                            if (!reports.isNullOrEmpty()) {
                                if (rtcpPort == null) rtcpPort = packet.port
                                reports.forEach { report ->
                                    log("rtcp_rr", "lost=${report.lost} fraction=${report.fractionLost} highest=${report.highest} jitter=${report.jitter} rttMs=${roundTrip.milliseconds(report.lsr, report.dlsr, now)}")
                                    if (rtcpDiagnostics()) log("rtcp_detail", "ssrc=${rtp.ssrc.toUInt()} lsr=${report.lsr} dlsr=${report.dlsr} reportOnly=true")
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) { }
                }
                if (now >= nextReport && rtcpPort != null) {
                    val report = Rtcp.senderReport(rtp.ssrc, wallOrigin + (now - origin) / 1000, rtp.timestamp(now), rtp.packetCount, rtp.octetCount)
                    sockets.rtcp.send(DatagramPacket(report, report.size, peer, rtcpPort))
                    roundTrip.record((RtcpCodec.decode(report).first() as RtcpCodec.Sr).ntpMiddle, now)
                    // Two-member AVP session: RFC minimum interval with randomization and compensation.
                    nextReport = now + (5_000_000 * (0.5 + random.nextDouble()) / 1.21828).toLong()
                }
                if (now >= nextMetrics) {
                    log("transport_stats", "ssrc=${rtp.ssrc.toUInt()} sent=${rtp.packetCount} octets=${rtp.octetCount} injectedDrop=${faults.dropped} duplicates=${faults.duplicated} pendingBytes=$pendingBytes ${queue.snapshot()}")
                    nextMetrics = now + 5_000_000
                }
                delay(1)
            }
        } finally {
            rtcpPort?.let { port -> runCatching {
                val now = monotonicUs()
                val bye = Rtcp.senderReport(rtp.ssrc, wallOrigin + (now - origin) / 1000, rtp.timestamp(now), rtp.packetCount, rtp.octetCount) + Rtcp.bye(rtp.ssrc)
                sockets.rtcp.send(DatagramPacket(bye, bye.size, peer, port))
            } }
            log("transport_final", "sent=${rtp.packetCount} injectedDrop=${faults.dropped} duplicates=${faults.duplicated} ${queue.snapshot()}")
            queue.clear()
            rawQueue.cancel()
        }
    }
}
