package com.echo.xcast.sender.transport

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.diagnostics.LiveDiagnosticSwitch
import com.echo.xcast.sender.diagnostics.SenderLatencyWindow
import com.echo.xcast.sender.diagnostics.SenderWorkDiagnostics
import com.echo.xcast.sender.diagnostics.VideoFrameAgeDiagnostics
import com.echo.xcast.sender.encode.EncodedAudio
import com.echo.xcast.sender.encode.EncodedVideo
import com.echo.xcast.sender.session.SenderRecoveryProgress
import com.echo.xcast.wire.AudioCodec
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.ReceivePressure
import com.echo.xcast.wire.Rtcp
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.RttTracker
import com.echo.xcast.wire.SenderClock
import com.echo.xcast.wire.VideoNals
import com.echo.xcast.wire.adaptive.AdaptiveRateController
import com.echo.xcast.wire.adaptive.AdaptiveTransportPolicy
import com.echo.xcast.wire.adaptive.EncoderResponseMonitor
import com.echo.xcast.wire.adaptive.FeedbackBudget
import com.echo.xcast.wire.adaptive.FrameSendBudget
import com.echo.xcast.wire.adaptive.MediaLoad
import com.echo.xcast.wire.adaptive.MediaPacer
import com.echo.xcast.wire.adaptive.PacketFeedbackTracker
import com.echo.xcast.wire.adaptive.RateControl
import com.echo.xcast.wire.adaptive.RateState
import com.echo.xcast.wire.adaptive.RealtimeRateController
import com.echo.xcast.wire.adaptive.RecoveryPressure
import com.echo.xcast.wire.adaptive.RetransmissionCache
import com.echo.xcast.wire.adaptive.TierRatePolicy
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.adaptive.TransportHealth
import com.echo.xcast.wire.adaptive.TransportWindow
import com.echo.xcast.wire.adaptive.VideoLatencyBudget
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.PictureLoss
import com.echo.xcast.wire.transport.RepairBudget
import com.echo.xcast.wire.transport.ShortFecEncoder
import com.echo.xcast.wire.transport.TransportTrace
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoRtp

import android.util.Log
import com.echo.xcast.wire.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Codec offers never wait for IO. One send worker owns pacing, reports, cache and rate decisions. */
internal class MirrorMediaSender(private val socket: DatagramSocket, @Volatile private var ready: MediaReady,
    private val originUs: Long, private var sps: ByteArray, private var pps: ByteArray,
    private var requestIdr: () -> Unit, minimum: Int = ready.config.video.bitrate,
    maximum: Int = ready.config.video.bitrate, private var setBitrate: (Int) -> Unit = {},
    private val reconfigure: (Int) -> Unit = {}, private var observeLoad: (MediaLoad) -> TierRatePolicy? = { null },
    private val delayBased: Boolean = true, private val retransmission: Boolean = true,
    private val traceDirectory: java.io.File? = null,
    private val setFecState: suspend (FecState) -> Boolean = { false },
    private val setTransportBudget: suspend (TransportBudgetRequest) -> Boolean = { false },
    private val onFirstPresentation: () -> Unit = {}) : AutoCloseable {
    private var presentationReported = false
    @Volatile private var config = ready.config
    private val lock = Any()
    private val frames = ArrayDeque<EncodedVideo>()
    private val audioFrames = ArrayDeque<EncodedAudio>()
    private val incoming = ArrayDeque<List<RtcpPacket>>()
    private val retransmits = ArrayDeque<Int>()
    private val encoded = ArrayDeque<Pair<Long, Int>>()
    private val commands = ArrayDeque<() -> Unit>()
    private var pausedVideo = false
    private val closed = AtomicBoolean()
    private var bytes = 0
    private var inFlightBytes = 0
    private var inFlightKeyFrame = false
    private var waitingIdr = true
    private var chain = 0L
    private var recoveryDeadlineUs: Long? = null // guarded by lock, fixed for the whole dependency chain
    private var recoveryRequired = true
    private var recoverySentUs = Long.MAX_VALUE
    private val recoveryProgress = SenderRecoveryProgress()
    private var recoveryReason = "startup"
    private var catchUpCount = 0L
    private var catchingUp = false
    private var admissionRejects = 0L
    private var burstGraceFrames = 0L
    private var audioSequence = SecureRandom().nextInt(65536)
    private fun packetizer() = VideoPacketizer(config.video.ssrc, SecureRandom().nextInt(65536), if (config.shortFec) ShortFecEncoder.SOURCE_MTU else 1200, config.video.mime)
    private var packetizer = packetizer()
    private var fec = if (config.shortFec) ShortFecEncoder(config.fecSsrc) else null
    private val repairs = RepairBudget()
    private val parity = ArrayDeque<Pair<ByteArray, Long>>()
    private var fecEnabled = false
    private var fecDesired = false
    private var fecReady = false
    private var fecRevision = 0
    private var fecHealthySinceUs: Long? = null
    private var fecActivationAfterUs = 0L
    private var fecRetryAtUs = Long.MAX_VALUE
    private val fecRequests = Channel<FecState>(Channel.CONFLATED)
    private val transportRequests = Channel<TransportBudgetRequest>(Channel.CONFLATED)
    private var transportBudget = TransportBudget.NORMAL
    private var transportRevision = 0
    private var transportPending = false
    private var transportRetryUs = 0L
    private var nextTransportUs = 0L
    private val transportPolicy = AdaptiveTransportPolicy()
    private val sendSpans = TransportWindow()
    private val jitterSamples = TransportWindow(64)
    private var jitterUs = 0L
    private var remoteHealth: TransportHealth? = null
    private var remoteHealthAtUs = Long.MIN_VALUE / 2
    private var assemblyPressureUntilUs = 0L
    private var gracePressureUntilUs = 0L
    private var receiverExpired = 0L
    private var receiverRejects = 0L
    private var receiverRecoveries = 0L
    private var decodedFrames = 0L
    private var playbackSerial = 0L
    private var playbackWindowMs = 0L
    private var expectedPackets = 0L
    private var receivedPackets = 0L
    private var rateReducedAtUs = Long.MIN_VALUE
    private var observationActive = false
    private var playbackFeedbackAtUs = Long.MIN_VALUE / 2
    private var frameSending = false
    private var randomLossReports = 0
    private var fecPackets = 0L
    private var pacer = MediaPacer(config.video.bitrate, if (config.audio != null) 128_000 else 0)
    private var cache = RetransmissionCache()
    private var controller: RateControl = if (config.congestionFeedback && delayBased)
        RealtimeRateController(config.generation.toLong(), minimum, maximum, config.video.bitrate, nowUs(), if (config.audio != null) 128_000 else 0,
            adaptiveTransport = config.adaptiveTransport)
        else AdaptiveRateController(config.generation.toLong(), minimum, maximum, config.video.bitrate, nowUs())
    private var packetFeedback = PacketFeedbackTracker()
    private var monitor = EncoderResponseMonitor(tolerateBursts = config.adaptiveTransport)
    private val rtt = RttTracker()
    private val clock = SenderClock(nowUs(), System.currentTimeMillis())
    private val cname = UUID.randomUUID().toString()
    private val controlBudget = FeedbackBudget(.01, minimum + if (config.audio != null) 128_000 else 0)
    private var nextSrUs = 0L
    private var nextControlUs = 0L
    private var nextLogUs = nowUs() + 30_000_000
    private var nextLoadUs = 0L
    private var pliAt = Long.MIN_VALUE / 2
    private var videoPackets = 0L
    private var videoOctets = 0L
    private var audioPackets = 0L
    private var audioOctets = 0L
    private var networkBytes = 0L
    private var logBytes = 0L
    private var logAtUs = nowUs()
    private var sentFrames = 0L
    private var droppedFrames = 0L
    private val transportFaults = com.echo.xcast.common.TransportFaultWindow()
    private var peerMissing = 0L
    private var nacks = 0L
    private var retries = 0L
    private var plis = 0L
    private var reports = 0L
    private var rebuildRequested = false
    private var encoderRebuilt = false
    private var trackStartedUs = nowUs()
    private var lastControlState: RateState? = null
    private var lastControlReason: String? = null
    private var controlChanges = 0L
    private var nextControlLogUs = 0L
    private var nextFecFailureLogUs = 0L
    private var fecFailures = 0L
    private var maximumQueueUs = 0L
    private var recentPressureUs = Long.MIN_VALUE / 2
    private val recoveryPressure = RecoveryPressure()
    private var lastIdrBytes = 0
    private var lastIdrSendUs = 0L
    private val audioQueueAge = SenderLatencyWindow()
    private val videoAges = VideoFrameAgeDiagnostics(false,
        { "generation=${config.generation} ssrc=${config.video.ssrc} format=${config.video.width}x${config.video.height}@${config.video.fps}" },
        { Log.isLoggable("XCastLatency", Log.DEBUG) }, { Log.i("XCastLatency", it) })
    private val diagnosticSwitch = LiveDiagnosticSwitch {
        runCatching { Log.isLoggable("XCastAdapt", Log.DEBUG) }.getOrDefault(false)
    }
    private val adaptationDiagnostics get() = diagnosticSwitch.enabled
    private val sendWork = SenderWorkDiagnostics()
    private var diagnosticAtUs = 0L
    private var diagnosticNetworkBytes = 0L
    private var diagnosticSent = 0L
    private var diagnosticDropped = 0L
    private var diagnosticEpoch = 0L
    private var measuringFrame = false
    private var frameSocketUs = 0L
    private val timerSlack = SenderTimerSlack(changed = { AndroidLogSink.i("XCastRate", it) })
    private var nextAdaptationLogUs = 0L
    private var nextAdmissionLogUs = 0L
    private var nextBurstGraceLogUs = 0L
    private var nextRecoveryLogUs = 0L
    private val trace = if (runCatching { Log.isLoggable("XCastTrace", Log.DEBUG) }.getOrDefault(false)) TransportTrace("send") else null

    private suspend fun command(action: () -> Unit) {
        val done = CompletableDeferred<Unit>()
        synchronized(lock) { check(!closed.get()); commands += { runCatching(action).fold({ done.complete(Unit) }, { done.completeExceptionally(it) }) } }
        withTimeout(2_000) { done.await() }
    }
    suspend fun pauseVideo() = command {
        videoAges.endSegment(nowUs(), "video_pause")
        resetDiagnostics(nowUs())
        synchronized(lock) {
            pausedVideo = true; frames.clear(); bytes = 0; chain++; waitingIdr = true
            recoveryDeadlineUs = null; recoveryRequired = true; recoverySentUs = Long.MAX_VALUE
            recoveryProgress.reset()
        }
    }
    suspend fun update(next: MediaReady, sps: ByteArray, pps: ByteArray, minimum: Int, maximum: Int,
        requestIdr: () -> Unit, setBitrate: (Int) -> Unit, observeLoad: (MediaLoad) -> TierRatePolicy?) = command {
        synchronized(lock) {
            next.config.validateUpdate(config)
            resetDiagnostics(nowUs())
            val videoChanged = config.video != next.config.video
            if (videoChanged) videoAges.endSegment(nowUs(), "track_change")
            val initialRate = if (videoChanged) next.config.video.bitrate else controller.bitrate.coerceIn(minimum, maximum)
            if (config.audio != next.config.audio) { audioFrames.clear(); audioSequence = SecureRandom().nextInt(65536); audioPackets = 0; audioOctets = 0 }
            config = next.config; ready = next
            transportRevision = 0; transportPending = false; transportRetryUs = 0
            if (config.fecControl) {
                fecDesired = false; fecReady = false; fecEnabled = false; fecRevision = 0
                fecHealthySinceUs = null; fecRetryAtUs = Long.MAX_VALUE; fecActivationAfterUs = 0
                randomLossReports = 0; parity.clear(); fec?.clear()
            }
            this.sps = sps; this.pps = pps; this.requestIdr = requestIdr; this.setBitrate = setBitrate; this.observeLoad = observeLoad
            if (videoChanged) {
                encoderRebuilt = encoderRebuilt || rebuildRequested
                trackStartedUs = nowUs()
                frames.clear(); bytes = 0; chain++; waitingIdr = true
                recoveryDeadlineUs = null; recoveryRequired = true; recoverySentUs = Long.MAX_VALUE
                recoveryProgress.reset()
                packetizer = packetizer()
                fec = if (config.shortFec) ShortFecEncoder(config.fecSsrc) else null
                parity.clear(); fecEnabled = false; randomLossReports = 0
                encoded.clear(); retransmits.clear(); cache = RetransmissionCache()
                monitor = EncoderResponseMonitor(tolerateBursts = config.adaptiveTransport)
                if (!config.adaptiveTransport) recoveryPressure.healthy()
                remoteHealth = null
                videoPackets = 0; videoOctets = 0
            }
            val currentController = controller
            if (currentController is RealtimeRateController) {
                currentController.updateGeneration(config.generation.toLong(), minimum, maximum, initialRate,
                    if (config.audio != null) 128_000 else 0, videoChanged, nowUs())
                if (videoChanged) packetFeedback.beginObservation(nowUs())
                setBitrate(currentController.bitrate)
            } else {
                controller = AdaptiveRateController(config.generation.toLong(), minimum, maximum, initialRate, nowUs())
                packetFeedback = PacketFeedbackTracker()
            }
            pacer = MediaPacer(controller.networkBudget, if (config.audio != null) 128_000 else 0)
            pausedVideo = false; nextSrUs = 0; incoming.clear()
        }
    }

    fun offerAudio(frame: EncodedAudio) = synchronized(lock) {
        if (closed.get() || config.audio == null) return@synchronized
        // AudioPlaybackCapture may deliver 30ms at once. Keep the same time budget in
        // the 5ms experiment; a three-packet limit would discard half of each burst.
        val capacity = if (config.audio?.codec == AudioCodec.OPUS && config.audio?.frameUs == 5_000) 6 else 3
        while (audioFrames.size >= capacity) audioFrames.removeFirst()
        audioFrames += frame
    }
    fun offer(frame: EncodedVideo) = synchronized(lock) {
        if (closed.get() || pausedVideo) return@synchronized
        val now = nowUs()
        frame.offeredUs = now
        encoded += now to frame.size
        while (encoded.size > 120 || encoded.firstOrNull()?.let { now - it.first > 1_000_000 } == true) encoded.removeFirst()
        val age = frames.firstOrNull()?.let { now - it.enqueuedUs } ?: 0
        maximumQueueUs = maxOf(maximumQueueUs, age)
        // Time admission belongs to the send worker. An enqueue must never abort an
        // already admitted AU halfway through its FU fragments.
        val maxBytes = if (config.burstTolerance) VideoLatencyBudget.MAX_BYTES else VideoRtp.MAX_AU
        val maxFrames = if (config.burstTolerance) VideoLatencyBudget.maxFrames(config.adaptiveTransport) else 12
        if (bytes + inFlightBytes + frame.size > maxBytes || frames.size + (if (config.burstTolerance && inFlightBytes > 0) 1 else 0) >= maxFrames) {
            if (config.burstTolerance && retainQueuedIdr(now, frame)) return@synchronized
            dropChain("hard_capacity", preserveQueued = false)
        }
        if (frame.size > VideoRtp.MAX_AU || frame.size + inFlightBytes > maxBytes) { droppedFrames++; return@synchronized }
        if (waitingIdr && !frame.keyFrame) { droppedFrames++; return@synchronized }
        waitingIdr = false; frames += frame; bytes += frame.size
    }
    /** Unsent complete IDR suffixes are safe recovery points, including while the old AU finishes. */
    private fun retainQueuedIdr(now: Long, incoming: EncodedVideo? = null): Boolean {
        val candidates = frames.toList() + listOfNotNull(incoming)
        val index = candidates.indexOfLast { it.keyFrame && now < it.enqueuedUs + VideoLatencyBudget.recoveryUs(config.adaptiveTransport) }
        if (index < 0) return false
        val suffix = candidates.subList(index, candidates.size)
        val until = recoveryDeadlineUs ?: (suffix.first().enqueuedUs + VideoLatencyBudget.recoveryUs(config.adaptiveTransport))
        if (now >= until || suffix.size + (if (inFlightBytes > 0) 1 else 0) > VideoLatencyBudget.maxFrames(config.adaptiveTransport) ||
            suffix.any { it.size > VideoRtp.MAX_AU } || suffix.sumOf { it.size.toLong() } + inFlightBytes > VideoLatencyBudget.MAX_BYTES) return false
        droppedFrames += index; frames.clear(); frames.addAll(suffix); bytes = suffix.sumOf { it.size }
        waitingIdr = false; recoveryRequired = false; recoveryDeadlineUs = until; recoverySentUs = Long.MAX_VALUE
        recoveryProgress.reset()
        recoveryReason = "queued_idr"; if (inFlightBytes == 0) chain++
        return true
    }
    private fun dropChain(reason: String = "reference_loss", preserveQueued: Boolean = true) {
        val now = nowUs()
        if (waitingIdr && frames.isEmpty()) return
        if (config.burstTolerance && preserveQueued && retainQueuedIdr(now)) return
        recoveryPressure.failed(now)
        droppedFrames += frames.size; frames.clear(); bytes = 0; waitingIdr = true
        recoveryDeadlineUs = null; recoveryRequired = true; recoverySentUs = Long.MAX_VALUE; recoveryReason = reason
        recoveryProgress.reset()
        if (inFlightBytes == 0) chain++
        requestIdr()
    }
    suspend fun run() {
        try { runTransport() }
        finally {
            videoAges.endSegment(nowUs(), "sender_stop")
            AndroidLogSink.i("XCastSender", "closed generation=${config.generation} sent=$sentFrames dropped=$droppedFrames " +
                "audioPackets=$audioPackets nack=$nacks rtx=$retries pli=$plis fec=$fecPackets fecFailures=$fecFailures " +
                "catchUps=$catchUpCount admissionRejects=$admissionRejects state=${controller.state} reason=${controller.reason} pendingChanges=$controlChanges")
            runCatching { trace?.dump(archive = { name, bytes ->
                traceDirectory?.let { java.io.File(it, name).writeBytes(bytes) }
            }) { Log.i("XCastTrace", it) } }.onFailure { Log.w("XCastTrace", "Trace export failed", it) }
        }
    }
    private suspend fun runTransport(): Unit = coroutineScope {
        val transportControlWorker = launch(Dispatchers.IO) {
            for (request in transportRequests) {
                if (request.generation != config.generation) continue
                val accepted = try { setTransportBudget(request) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                synchronized(lock) { commands += {
                    if (request.generation == config.generation && request.revision == transportRevision) {
                        // An unacknowledged expansion is never used. A timed-out shrink remains
                        // safe locally even if the peer applied it and its ACK was lost.
                        if (accepted) transportBudget = request.budget
                        transportPending = false; transportRetryUs = nowUs() + if (accepted) 0 else 2_000_000
                        AndroidLogSink.i("XCastRate", "transport=${request.budget} revision=${request.revision} acknowledged=$accepted")
                    }
                } }
            }
        }
        val fecControlWorker = launch(Dispatchers.IO) {
            for (request in fecRequests) {
                if (request.generation != config.generation) continue
                val accepted = try { setFecState(request) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { false }
                synchronized(lock) { commands += {
                    if (request.generation == config.generation && request.revision == fecRevision) {
                        if (accepted) { fecReady = request.enabled; fecRetryAtUs = Long.MAX_VALUE }
                        else if (request.enabled) {
                            fecActivationAfterUs = nowUs() + 2_000_000
                            changeFec(false)
                        } else fecRetryAtUs = nowUs() + 1_000_000
                        if (!accepted) fecFailures++
                        if (accepted || nowUs() >= nextFecFailureLogUs) {
                            AndroidLogSink.i("XCastFec", "request=$request acknowledged=$accepted failures=$fecFailures")
                            if (!accepted) nextFecFailureLogUs = nowUs() + 30_000_000
                        }
                    }
                } }
            }
        }
        launch(Dispatchers.IO) {
            val buffer = ByteArray(1201); val packet = DatagramPacket(buffer, buffer.size)
            socket.soTimeout = 100
            while (isActive && !closed.get()) {
                try {
                    packet.length = buffer.size; socket.receive(packet)
                    val parsed = if (config.adaptiveBitrate) Rtcp.parse(buffer, packet.length)
                        else if (PictureLoss.matches(buffer, packet.length, ready.feedbackSsrc, config.video.ssrc))
                            listOf(RtcpPacket.Pli(ready.feedbackSsrc, config.video.ssrc)) else null
                    if (parsed != null && parsed.all { it.ssrc == ready.feedbackSsrc }) synchronized(lock) {
                        while (incoming.size >= 16) incoming.removeFirst()
                        incoming += parsed
                    }
                } catch (_: SocketTimeoutException) { }
                catch (failure: java.io.IOException) { if (closed.get()) break else throw failure }
            }
        }
        val sendDispatcher = Executors.newSingleThreadExecutor { work ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
                work.run()
            }, "XCastUdpSend").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        try { withContext(sendDispatcher) {
            try {
                while (isActive && !closed.get()) {
                    maintain(); sendAudio(); sendRetransmit(); sendParity()
                    val frame = synchronized(lock) {
                        frames.removeFirstOrNull()?.also { bytes -= it.size; inFlightBytes = it.size; inFlightKeyFrame = it.keyFrame }
                    }
                    if (frame == null) { delay(2); continue }
                    try { sendFrame(frame) }
                    finally { synchronized(lock) { inFlightBytes = 0; inFlightKeyFrame = false } }
                }
            } finally { timerSlack.close() }
        } } finally { transportControlWorker.cancel(); fecControlWorker.cancel(); sendDispatcher.close() }
    }
    private fun observeTransport(now: Long) {
        if (!config.adaptiveTransport || frameSending || transportPending || now < nextTransportUs || now < transportRetryUs ||
            controller.feedbackAgeUs(now) >= 500_000 || now - remoteHealthAtUs >= 500_000) return
        nextTransportUs = now + 200_000
        jitterUs = jitterSamples.percentile(now, 95)
        val health = remoteHealth ?: return
        val pressure = recoveryPressure.active(now) || controller.networkCongested
        val assemblyNeed = maxOf(health.assemblyP95Us, when {
            now < assemblyPressureUntilUs && jitterUs >= 20_000 -> 200_000
            now < gracePressureUntilUs -> 130_000
            else -> 0
        })
        val wanted = transportPolicy.select(transportBudget, now, assemblyNeed, sendSpans.percentile(now, 95),
            jitterUs, controller.networkHealthy && !controller.receiverCongested, pressure)
        // Local decoder/ingress capacity must be solved by reducing offered video work.
        if (wanted == transportBudget || wanted.ordinal > transportBudget.ordinal && controller.receiverCongested) return
        if (wanted.ordinal < transportBudget.ordinal) transportBudget = wanted
        transportPending = true
        transportRequests.trySend(TransportBudgetRequest(config.generation, ++transportRevision, wanted))
    }
    private fun changeFec(enabled: Boolean) {
        if (!config.fecControl) {
            fecEnabled = enabled
            if (!enabled) { fec?.clear(); parity.clear() }
            return
        }
        if (fecDesired == enabled) return
        fecDesired = enabled; fecReady = false; fecEnabled = false
        fec?.clear(); parity.clear(); fecRetryAtUs = Long.MAX_VALUE
        fecRequests.trySend(FecState(config.generation, ++fecRevision, enabled))
    }
    private fun observeFec(now: Long, ingress: ReceivePressure?) {
        if (!config.fecControl) { changeFec(config.shortFec && randomLossReports >= 3); return }
        val overloaded = controller.receiverCongested || controller.networkCongested ||
            ingress?.let { it.droppedPackets > 0 || it.queueUs >= 10_000 } == true
        if (overloaded) { fecHealthySinceUs = null; changeFec(false); return }
        if (randomLossReports >= 3) {
            fecHealthySinceUs = null
            if (now >= fecActivationAfterUs) changeFec(true)
        } else if (controller.lossPercent < .5 && controller.networkExcessUs < 5_000) {
            val since = fecHealthySinceUs ?: now.also { fecHealthySinceUs = it }
            if (now - since >= 2_000_000) changeFec(false)
        } else fecHealthySinceUs = null
    }
    private fun maintain() {
        while (true) (synchronized(lock) { commands.removeFirstOrNull() } ?: break).invoke()
        val now = nowUs()
        timerSlack.refresh(now)
        if (diagnosticSwitch.poll(now)) {
            resetDiagnostics(now)
            if (adaptationDiagnostics) Log.i("XCastAdapt", "event=diagnostics_enabled generation=${config.generation} ssrc=${config.video.ssrc}")
        }
        videoAges.report(now)
        while (true) {
            val packets = synchronized(lock) { incoming.removeFirstOrNull() } ?: break
            val report = packets.filterIsInstance<RtcpPacket.Receiver>().flatMap { it.reports }.firstOrNull { it.ssrc == config.video.ssrc }
            val app = packets.filterIsInstance<RtcpPacket.App>().singleOrNull()
            val ingress = packets.filterIsInstance<RtcpPacket.Ingress>().singleOrNull()?.takeIf {
                app != null && it.generation == app.stats.generation && it.sequence == app.stats.sequence
            }?.pressure
            val measuredRtt = report?.let { rtt.receive(it, now) }
            if (app != null && report != null && (report.lastSr == 0L || measuredRtt != null) &&
                controller.feedback(app.stats.copy(ingress = ingress), now, measuredRtt)) {
                if (!presentationReported && app.stats.presented > 0) {
                    presentationReported = true
                    onFirstPresentation()
                }
                reports++
                expectedPackets += app.stats.videoExpected
                peerMissing += (app.stats.videoExpected - app.stats.videoReceived).coerceAtLeast(0)
                receivedPackets += app.stats.videoReceived
                decodedFrames += app.stats.decoded
                if (app.stats.playbackWindowMs > 0) {
                    playbackFeedbackAtUs = now; playbackSerial++; playbackWindowMs = app.stats.playbackWindowMs
                }
                var recoveryDamaged = false
                packets.filterIsInstance<RtcpPacket.Health>().singleOrNull()?.takeIf {
                    config.adaptiveTransport && it.generation == app.stats.generation && it.sequence == app.stats.sequence
                }?.health?.let { health ->
                    recoveryDamaged = health.expiredFrames > (remoteHealth?.expiredFrames ?: 0) ||
                        health.gapFrames > (remoteHealth?.gapFrames ?: 0) ||
                        health.admissionRejects > (remoteHealth?.admissionRejects ?: 0) ||
                        health.recoveries > (remoteHealth?.recoveries ?: 0)
                    if (health.expiredFrames > (remoteHealth?.expiredFrames ?: 0)) assemblyPressureUntilUs = now + 2_000_000
                    if (health.graceFrames > (remoteHealth?.graceFrames ?: 0)) gracePressureUntilUs = now + 2_000_000
                    receiverExpired += (health.expiredFrames - (remoteHealth?.expiredFrames ?: 0)).coerceAtLeast(0)
                    receiverRejects += (health.admissionRejects - (remoteHealth?.admissionRejects ?: 0)).coerceAtLeast(0)
                    receiverRecoveries += (health.recoveries - (remoteHealth?.recoveries ?: 0)).coerceAtLeast(0)
                    remoteHealth = health; remoteHealthAtUs = now
                }
                randomLossReports = if (controller.lossPercent in .5..5.0 && controller.networkExcessUs < 5_000 &&
                    (ingress == null || ingress.droppedPackets == 0L && ingress.queueUs < 10_000)) randomLossReports + 1 else 0
                observeFec(now, ingress)
                synchronized(lock) {
                    if (config.adaptiveTransport)
                        recoveryProgress.observe(app.stats, now, recoverySentUs, recoveryDamaged)
                    if (!config.adaptiveTransport && config.burstTolerance && recoveryDeadlineUs != null && now >= recoverySentUs &&
                        app.stats.decoded > 0 && app.stats.receiveQueueUs <= VideoLatencyBudget.SOFT_AGE_US &&
                        app.stats.decodeQueueUs <= VideoLatencyBudget.SOFT_AGE_US && frames.size <= VideoLatencyBudget.SOFT_FRAMES &&
                        frames.firstOrNull()?.let { now - it.enqueuedUs <= VideoLatencyBudget.SOFT_AGE_US } != false) {
                        recoveryDeadlineUs = null; recoveryRequired = false; recoveryReason = "caught_up"
                    }
                }
            }
            packets.forEach {
                when (it) {
                    is RtcpPacket.Congestion -> if (config.congestionFeedback) packetFeedback.feedback(it, now)?.let { timing ->
                        controller.timing(timing, now)
                        if (config.adaptiveTransport) jitterSamples.add(now, timing.jitterP95Us)
                    }
                    is RtcpPacket.Pli -> if (it.mediaSsrc == config.video.ssrc && now - pliAt >= 500_000) {
                        pliAt = now; plis++
                        synchronized(lock) { if (!inFlightKeyFrame && frames.none { frame -> frame.keyFrame }) dropChain() }
                    }
                    is RtcpPacket.Nack -> if (it.mediaSsrc == config.video.ssrc) {
                        nacks += it.sequences.size
                        it.sequences.forEach { sequence -> if (retransmits.size < 256) retransmits += sequence }
                    }
                    else -> Unit
                }
            }
        }
        if (!config.adaptiveBitrate || pausedVideo || now < nextControlUs) return
        nextControlUs = now + 10_000
        if (config.fecControl && now >= fecRetryAtUs) {
            fecRetryAtUs = Long.MAX_VALUE
            fecRequests.trySend(FecState(config.generation, fecRevision, false))
        }
        cache.expire(now)
        val (age, count, actual) = synchronized(lock) {
            while (encoded.firstOrNull()?.let { now - it.first > 1_000_000 } == true) encoded.removeFirst()
            // A packetizing AU consumes its known pacing budget; backlog is work waiting behind it.
            // Counting its serialization time as congestion cuts the rate in the middle of a healthy burst.
            val oldest = frames.firstOrNull()?.enqueuedUs ?: now
            val age = now - oldest
            if (age > 30_000) recentPressureUs = now
            val effectiveAge = if (recoveryPressure.active(now)) maxOf(age, 30_001)
                else age
            Triple(effectiveAge, encoded.size, encoded.sumOf { it.second.toLong() } * 8)
        }
        val previousRate = controller.bitrate
        controller.tick(now, age, count, actual)?.let {
            if (adaptationDiagnostics) Log.i("XCastAdapt", "event=rate_decision ssrc=${config.video.ssrc} generation=${config.generation} " +
                "sampleUs=$now previous=$previousRate next=${it.bitrate} budget=${it.networkBudget} reason=${it.reason} " +
                "encodedBps=$actual produced=$count sendQueueUs=$age decodeQueueUs=${controller.decodeQueueUs(now)} " +
                "receiverQueueUs=${controller.receiverQueueUs} loss=${controller.lossPercent} networkExcessUs=${controller.networkExcessUs} rttUs=${controller.rttUs} " +
                "feedbackAgeUs=${controller.feedbackAgeUs(now)} ${(controller as? RealtimeRateController)?.feedbackDiagnostic(now)} ${packetFeedback.diagnostic(now)}")
            if (it.bitrate < previousRate) rateReducedAtUs = now
            if (!frameSending) pacer.update(it.networkBudget)
            setBitrate(it.bitrate)
            if (controller is RealtimeRateController) packetFeedback.beginObservation(now)
        }
        if (config.fecControl && (controller.receiverCongested || controller.networkCongested)) changeFec(false)
        val catchUp = config.burstTolerance && (age > VideoLatencyBudget.SOFT_AGE_US || synchronized(lock) { frames.size > VideoLatencyBudget.SOFT_FRAMES })
        if (catchUp && !catchingUp) catchUpCount++
        catchingUp = catchUp
        if (!frameSending) pacer.update(controller.pacingBudget(now, age > 5_000 || inFlightKeyFrame))
        observeTransport(now)
        if (controller.state != lastControlState || controller.reason != lastControlReason) {
            lastControlState = controller.state
            lastControlReason = controller.reason
            controlChanges++
        }
        if (adaptationDiagnostics && controlChanges > 0 && now >= nextControlLogUs) {
            Log.d("XCastRate", "generation=${config.generation} state=${controller.state} reason=${controller.reason} " +
                "target=${controller.bitrate} budget=${controller.networkBudget} changes=$controlChanges")
            controlChanges = 0
            nextControlLogUs = now + 5_000_000
        }
        val responseAge = if (now - recentPressureUs <= 300_000) maxOf(age, 30_001) else age
        val encoderUnresponsive = now - trackStartedUs >= 1_500_000 &&
            monitor.unresponsive(now, controller.bitrate, actual, responseAge)
        if (!rebuildRequested && monitor.refreshRecommended) {
            setBitrate(controller.bitrate)
            AndroidLogSink.i("XCastRate", "reason=encoder_rate_refresh target=${controller.bitrate} encodedBps=$actual queueAgeUs=$responseAge")
        }
        if (!rebuildRequested && encoderUnresponsive) {
            rebuildRequested = true
            AndroidLogSink.w("XCastRate", "reason=encoder_unresponsive target=${controller.bitrate} budget=${controller.networkBudget} encodedBps=$actual")
            reconfigure(controller.bitrate)
        }
        if (now >= nextLoadUs) {
            nextLoadUs = now + 100_000
            // Bridge short empty gaps after a dependency-chain reset with only the last
            // 300ms of observed queue pressure; one reset must not erase sustained overload.
            val pressureAge = if (now - recentPressureUs <= 300_000) maxOf(age, 30_001) else age
            val policy = observeLoad(MediaLoad(now, controller.bitrate, actual, count, pressureAge, controller.decodeQueueUs(now),
                controller.lossPercent, controller.feedbackAgeUs(now), controller.networkBudget, controller.networkCongested,
                controller.networkHealthy, controller.adaptationReady, encoderRebuilt && encoderUnresponsive,
                controller.validatedBitrate, controller.receiverCongested, controller.receiverQueueUs,
                admissionRejects + receiverRejects, receiverExpired, maxOf(recoveryPressure.total, receiverRecoveries),
                decodedFrames, now - playbackFeedbackAtUs < 1_000_000, now - trackStartedUs < 1_500_000,
                controller.state == RateState.SETTLING, reports, expectedPackets, receivedPackets,
                rateReducedAtUs, config.adaptiveTransport && now - remoteHealthAtUs < 500_000,
                jitterSamples.percentile(now, 95), controller.networkExcessUs, controller.rttUs, controller.minimumRttUs,
                controller.capacityBps, controller.capacityAtUs, playbackSerial, playbackWindowMs))
            policy?.let {
                controller.tierPolicy(it)
                if (it.observing != observationActive) {
                    observationActive = it.observing
                    AndroidLogSink.i("XCastRate", "continuityObservation=$observationActive target=${controller.bitrate} generation=${config.generation}")
                }
            }
        }
        if (now >= nextSrUs) sendReports(now)
        if (adaptationDiagnostics && now >= nextAdaptationLogUs) {
            nextAdaptationLogUs = now + 2_000_000
            val queue = synchronized(lock) {
                "queued=${frames.size} bytes=$bytes waitingIdr=$waitingIdr recoveryReason=$recoveryReason " +
                    "recoveryRemainingUs=${recoveryDeadlineUs?.minus(now)} senderRecoveries=${recoveryPressure.total} " +
                    "oldestQueueUs=${frames.firstOrNull()?.let { now - it.enqueuedUs } ?: 0} " +
                    "inFlightBytes=$inFlightBytes inFlightKey=$inFlightKeyFrame chain=$chain"
            }
            val interval = now - diagnosticAtUs
            val wireRate = if (interval > 0) ((networkBytes - diagnosticNetworkBytes) * 8_000_000 / interval).toString() else "unknown"
            Log.i("XCastAdapt", "event=sender_sample ssrc=${config.video.ssrc} generation=${config.generation} sampleUs=$now " +
                "format=${config.video.width}x${config.video.height}@${config.video.fps} state=${controller.state} reason=${controller.reason} " +
                "target=${controller.bitrate} budget=${controller.networkBudget} wireBps=${pacer.bitrate} encodedBps=$actual produced=$count " +
                "intervalUs=$interval sentDelta=${sentFrames - diagnosticSent} droppedDelta=${droppedFrames - diagnosticDropped} wireActualBps=$wireRate " +
                "observing=$observationActive sendQueueUs=$age receiverQueueUs=${controller.receiverQueueUs} decodeQueueUs=${controller.decodeQueueUs(now)} " +
                "feedbackAgeUs=${controller.feedbackAgeUs(now)} playbackAgeUs=${now - playbackFeedbackAtUs} playbackWindowMs=$playbackWindowMs " +
                "decoded=$decodedFrames expected=$expectedPackets received=$receivedPackets loss=${controller.lossPercent} " +
                "networkHealthy=${controller.networkHealthy} networkCongested=${controller.networkCongested} receiverCongested=${controller.receiverCongested} " +
                "networkExcessUs=${controller.networkExcessUs} rttUs=${controller.rttUs} jitterUs=$jitterUs " +
                "senderRejects=$admissionRejects burstGraceFrames=$burstGraceFrames receiverRejects=$receiverRejects receiverExpired=$receiverExpired receiverRecoveries=$receiverRecoveries " +
                "sent=$sentFrames dropped=$droppedFrames nack=$nacks rtx=$retries pli=$plis transport=$transportBudget $queue " +
                "${(controller as? RealtimeRateController)?.feedbackDiagnostic(now)} ${packetFeedback.diagnostic(now)}")
            Log.i("XCastAdapt", "event=send_work generation=${config.generation} ssrc=${config.video.ssrc} intervalUs=$interval ${sendWork.summary(now)}")
            sendWork.clear()
            diagnosticAtUs = now; diagnosticNetworkBytes = networkBytes
            diagnosticSent = sentFrames; diagnosticDropped = droppedFrames
        }
        val anomaly = transportFaults.sample(now, droppedFrames + nacks + fecFailures + peerMissing)
        if (anomaly != null) {
            val message = "event=transport_health phase=$anomaly protocol=xcast role=sender generation=${config.generation} " +
                "localDroppedFrames=$droppedFrames rtcpMissing=$peerMissing rtcpNack=$nacks retransmitted=$retries fecFailures=$fecFailures"
            if (anomaly == "recovered") AndroidLogSink.i("XCastSender", message) else AndroidLogSink.w("XCastSender", message)
        }
        if (adaptationDiagnostics && now >= nextLogUs) {
            val observedAge = synchronized(lock) { maxOf(age, maximumQueueUs).also { maximumQueueUs = 0 } }
            val networkRate = (networkBytes - logBytes) * 8_000_000 / (now - logAtUs).coerceAtLeast(1)
            Log.d("XCastSender", "generation=${config.generation} state=${controller.state} reason=${controller.reason} " +
                "target=${controller.bitrate} budget=${controller.networkBudget} wireBps=${pacer.bitrate} encodedBps=$actual networkBps=$networkRate " +
                "queuePeakUs=$observedAge receiverQueueUs=${controller.receiverQueueUs} rttUs=${controller.rttUs} " +
                "sent=$sentFrames dropped=$droppedFrames nack=$nacks rtx=$retries pli=$plis fec=$fecPackets fecEnabled=$fecEnabled " +
                "catchUps=$catchUpCount admissionRejects=$admissionRejects burstGraceFrames=$burstGraceFrames expired=$receiverExpired recoveries=$receiverRecoveries transport=$transportBudget jitterUs=$jitterUs idrBytes=$lastIdrBytes idrSendUs=$lastIdrSendUs " +
                "audioQueueUs[${audioQueueAge.summary()}]")
            nextLogUs = now + 30_000_000; logAtUs = now; logBytes = networkBytes
        }
    }
    private fun resetDiagnostics(now: Long) {
        diagnosticEpoch++
        sendWork.clear()
        diagnosticAtUs = now; diagnosticNetworkBytes = networkBytes
        diagnosticSent = sentFrames; diagnosticDropped = droppedFrames
        nextAdaptationLogUs = now + 2_000_000
        nextAdmissionLogUs = 0; nextBurstGraceLogUs = 0; nextRecoveryLogUs = 0
    }
    private fun sendReports(now: Long) {
        val ntp = clock.ntp(now)
        val packets = mutableListOf<RtcpPacket>(RtcpPacket.Sender(config.video.ssrc, ntp,
            timestamp(now, 90_000, config.video.rtpTimestampBase), videoPackets, videoOctets), RtcpPacket.Cname(config.video.ssrc, cname))
        config.audio?.let {
            packets += RtcpPacket.Sender(it.ssrc, ntp, timestamp(now, 48_000, it.rtpTimestampBase), audioPackets, audioOctets)
            packets += RtcpPacket.Cname(it.ssrc, cname)
        }
        val data = Rtcp.compound(packets)
        if (controlBudget.allow(data.size, now)) { rawSend(data); rtt.sent(ntp, now); nextSrUs = now + 500_000 }
    }
    private class ExpiredFrame : RuntimeException(null, null, false, false)
    private fun sendFrame(frame: EncodedVideo) {
        val traceSsrc = config.video.ssrc
        val ageGeneration = config.generation
        val stamp = timestamp(frame.ptsUs, 90_000, config.video.rtpTimestampBase)
        val nals = if (frame.keyFrame) listOfNotNull(config.video.vps?.let { kotlin.io.encoding.Base64.decode(it) }, sps, pps) + frame.nals.filter { VideoNals.type(it, config.video.mime) !in (if (config.video.mime == "video/hevc") 32..34 else 7..8) } else frame.nals
        val epoch = synchronized(lock) { chain }
        val legacyRate = maxOf(config.video.bitrate.toLong(), nals.sumOf { it.size.toLong() } * 8_000 / 40)
        var legacyNext = nowUs()
        val beginUs = nowUs()
        val measureWork = adaptationDiagnostics
        val measuredEpoch = diagnosticEpoch
        val measureTiming = measureWork || trace != null
        measuringFrame = measureTiming; frameSocketUs = 0
        frameSending = true
        if (config.fecControl && fecDesired && fecReady && !fecEnabled) { fec?.clear(); fecEnabled = true }
        var deadline = frame.enqueuedUs + if (frame.keyFrame) 350_000 else 120_000
        val frameTransport = transportBudget
        var repairDeadline = deadline
        var outcome = 0L
        var requestedParkUs = 0L
        var actualParkUs = 0L
        var maintenanceUs = 0L
        var sendUs = 0L
        var predictedSendUs = -1L
        var predictedWireBytes = 0L
        var packetCount = 0L
        var admissionPath = "legacy"
        var completed = false
        try {
            if (controller is RealtimeRateController || config.burstTolerance) {
                val wire = packetizer.wireSize(nals)
                pacer.update(controller.pacingBudget(beginUs, frame.keyFrame || beginUs - frame.enqueuedUs > 5_000))
                var predictedEnd = pacer.wireCompletionUs(wire.second, beginUs)
                // Scene changes produce large P frames too. Consult the same bounded,
                // receiver-verified burst budget before rejecting a newly arrived frame.
                if (config.adaptiveTransport && !frame.keyFrame && predictedEnd - beginUs > 20_000) {
                    pacer.update(controller.pacingBudget(beginUs, true))
                    predictedEnd = pacer.wireCompletionUs(wire.second, beginUs)
                }
                predictedSendUs = predictedEnd - beginUs
                predictedWireBytes = wire.second.toLong()
                if (config.adaptiveTransport && !frame.keyFrame) sendSpans.add(beginUs, predictedEnd - beginUs)
                val recoveryEnd = synchronized(lock) {
                    recoveryProgress.observeLocalQueue(frames.size + 1,
                        predictedEnd - minOf(frame.enqueuedUs, frames.firstOrNull()?.enqueuedUs ?: frame.enqueuedUs))
                    // Decode feedback and local draining need not arrive at the same instant.
                    // Count the dequeued AU too, and include its predicted send time. This only
                    // exits a proven recovery; absent/stale evidence retains the fixed deadline.
                    if (config.adaptiveTransport && config.burstTolerance && recoveryDeadlineUs != null &&
                        !waitingIdr && !recoveryRequired && recoveryProgress.caughtUp(beginUs, frames.size + 1,
                            predictedEnd - minOf(frame.enqueuedUs, frames.firstOrNull()?.enqueuedUs ?: frame.enqueuedUs))) {
                        if (adaptationDiagnostics && beginUs >= nextRecoveryLogUs) {
                            nextRecoveryLogUs = beginUs + 2_000_000
                            Log.i("XCastAdapt", "event=recovery_complete ssrc=${config.video.ssrc} generation=${config.generation} " +
                                "remainingUs=${recoveryDeadlineUs?.minus(beginUs)} frameAgeUs=${beginUs - frame.enqueuedUs}")
                        }
                        recoveryDeadlineUs = null; recoveryRequired = false; recoveryReason = "caught_up"
                        recoveryProgress.reset()
                    }
                    // Large periodic IDRs also need to protect the P frames queued behind them.
                    if (config.burstTolerance && frame.keyFrame && recoveryDeadlineUs == null &&
                        (recoveryRequired || predictedEnd - frame.enqueuedUs > VideoLatencyBudget.SOFT_AGE_US)) {
                        recoveryDeadlineUs = frame.enqueuedUs + VideoLatencyBudget.recoveryUs(config.adaptiveTransport)
                        recoveryRequired = false; recoverySentUs = Long.MAX_VALUE
                        recoveryProgress.reset()
                    }
                    recoveryDeadlineUs
                }
                var repairAgeEnd = recoveryEnd
                var admitted = FrameSendBudget.admit(frame.enqueuedUs, beginUs, predictedEnd,
                    frame.keyFrame, config.burstTolerance, recoveryEnd, frameTransport.takeIf { config.adaptiveTransport }, jitterUs)
                if (config.adaptiveTransport && config.burstTolerance && !frame.keyFrame && recoveryEnd == null)
                    admitted = SenderRecoveryProgress.capLocalDeadline(frame.enqueuedUs, predictedEnd, admitted)
                admissionPath = if (recoveryEnd != null) "recovery" else "normal"
                val logAdmission = admitted == null && adaptationDiagnostics && beginUs >= nextAdmissionLogUs
                val logGrace = admitted == null && adaptationDiagnostics && beginUs >= nextBurstGraceLogUs
                var graceDiagnostic: String? = null
                var graceAdmission = "not_attempted"
                if (admitted == null && config.adaptiveTransport && !frame.keyFrame) {
                    graceAdmission = "blocked"
                    val grace = synchronized(lock) {
                        if (waitingIdr || recoveryRequired || chain != epoch) {
                            if (logAdmission) graceDiagnostic = "graceReason=" + when {
                                chain != epoch -> "chain_changed"
                                waitingIdr -> "waiting_idr"
                                else -> "recovery_required"
                            } + " waitingIdr=$waitingIdr recoveryRequired=$recoveryRequired chain=$chain frameChain=$epoch"
                            null
                        } else {
                            // Only the rare rejected-frame path measures the remaining tail.
                            // Use real RTP wire cost, including parameter sets on queued IDRs.
                            val tailWire = wire.second + run {
                                frames.sumOf { queued ->
                                    val queuedNals = if (queued.keyFrame) listOfNotNull(config.video.vps?.let { kotlin.io.encoding.Base64.decode(it) }, sps, pps) + queued.nals.filter { VideoNals.type(it, config.video.mime) !in (if (config.video.mime == "video/hevc") 32..34 else 7..8) }
                                        else queued.nals
                                    packetizer.wireSize(queuedNals).second
                                }
                            }
                            val completion = pacer.wireCompletionUs(tailWire, beginUs)
                            recoveryProgress.burstDeadline(frame.enqueuedUs, beginUs, recoveryEnd, completion,
                                diagnostic = if (logAdmission || logGrace) { detail ->
                                    graceDiagnostic = "$detail tailFrames=${frames.size + 1} " +
                                        "tailWireBytes=$tailWire queuedFrames=${frames.size} " +
                                        "keyAgeUs=${recoverySentUs.takeIf { it != Long.MAX_VALUE }?.let { beginUs - it }}"
                                } else null)
                        }
                    }
                    if (grace != null) {
                        admitted = FrameSendBudget.admit(frame.enqueuedUs, beginUs, predictedEnd, false, true, grace, frameTransport, jitterUs)
                        graceAdmission = if (admitted == null) "frame_send_limit" else "accepted"
                        if (admitted != null) {
                            admissionPath = if (recoveryEnd == null) "grace_local" else "grace_recovery"
                            repairAgeEnd = grace; burstGraceFrames++
                            if (logGrace) {
                                nextBurstGraceLogUs = beginUs + 2_000_000
                                Log.i("XCastAdapt", "event=sender_burst_grace generation=${config.generation} " +
                                    "ssrc=$traceSsrc encoderFrame=${frame.encoderFrame} bytes=${frame.size} wireBytes=${wire.second} " +
                                    "kind=${if (recoveryEnd == null) "local_queue" else "recovery_tail"} count=$burstGraceFrames " +
                                    "ageUs=${beginUs - frame.enqueuedUs} predictedSendUs=${predictedEnd - beginUs} remainingUs=${grace - beginUs} " +
                                    "target=${controller.bitrate} budget=${controller.networkBudget} wireBps=${pacer.bitrate} $graceDiagnostic")
                            }
                        }
                    }
                }
                if (admitted == null) {
                    admissionPath = "rejected"
                    admissionRejects++
                    if (logAdmission) {
                        nextAdmissionLogUs = beginUs + 2_000_000
                        val limitDiagnostic = if (config.adaptiveTransport && config.burstTolerance) {
                            val ageEnd = recoveryEnd ?: (frame.enqueuedUs + if (frame.keyFrame)
                                VideoLatencyBudget.SCENE_RECOVERY_US else frameTransport.receiverUs)
                            val sendLimit = if (frame.keyFrame) VideoLatencyBudget.SCENE_KEY_SEND_US else frameTransport.sendUs(jitterUs)
                            val reserve = VideoLatencyBudget.SCENE_COMPLETION_RESERVE_US
                            val ageSlack = ageEnd - predictedEnd - reserve
                            val sendSlack = beginUs + sendLimit - predictedEnd - reserve
                            val reason = when {
                                ageSlack < 0 && sendSlack < 0 -> "age_and_send_limit"
                                sendSlack < 0 -> "frame_send_limit"
                                recoveryEnd != null -> "recovery_deadline"
                                else -> "enqueue_age"
                            }
                            "admissionReason=$reason ageSlackUs=$ageSlack sendSlackUs=$sendSlack sendLimitUs=$sendLimit completionReserveUs=$reserve"
                        } else "admissionReason=legacy_budget"
                        Log.i("XCastAdapt", "event=admission_reject ssrc=${config.video.ssrc} generation=${config.generation} sampleUs=$beginUs " +
                            "count=$admissionRejects key=${frame.keyFrame} bytes=${frame.size} wireBytes=${wire.second} " +
                            "ageUs=${beginUs - frame.enqueuedUs} predictedSendUs=${predictedEnd - beginUs} " +
                            "predictedAgeUs=${predictedEnd - frame.enqueuedUs} recoveryRemainingUs=${recoveryEnd?.minus(beginUs)} " +
                            "transport=$frameTransport assemblyBudgetUs=${frameTransport.sendUs(jitterUs)} receiverBudgetUs=${frameTransport.receiverUs} " +
                            "target=${controller.bitrate} budget=${controller.networkBudget} wireBps=${pacer.bitrate} jitterUs=$jitterUs " +
                            "$limitDiagnostic graceAdmission=$graceAdmission " +
                            (graceDiagnostic ?: "graceReason=${if (frame.keyFrame) "key_frame" else "adaptive_disabled"}"))
                    }
                    outcome = 1; throw ExpiredFrame()
                }
                deadline = admitted
                if (config.adaptiveTransport) repairDeadline = minOf(
                    repairAgeEnd ?: (frame.enqueuedUs + if (frame.keyFrame) VideoLatencyBudget.SCENE_RECOVERY_US else frameTransport.receiverUs),
                    beginUs + if (frame.keyFrame) VideoLatencyBudget.SCENE_RECOVERY_US else frameTransport.repairUs)
            }
            packetizer.packetize(nals, stamp) { data ->
                while (true) {
                    if (closed.get()) throw CancellationException("Sender closed")
                    val maintenanceAt = if (measureTiming) nowUs() else 0L
                    maintain(); sendAudio(); sendRetransmit(); sendParity()
                    if (measureTiming) maintenanceUs += nowUs() - maintenanceAt
                    val now = nowUs()
                    if (synchronized(lock) { chain != epoch }) { outcome = 2; throw ExpiredFrame() }
                    if (now >= deadline) { outcome = 3; throw ExpiredFrame() }
                    val wait = if (config.adaptiveBitrate) pacer.waitUs(now) else (legacyNext - now).coerceAtLeast(0)
                    if (wait < 500) break
                    val parkAt = if (measureTiming) nowUs() else 0L
                    LockSupport.parkNanos(minOf(wait, 1000) * 1000)
                    if (measureTiming) { requestedParkUs += minOf(wait, 1000); actualParkUs += nowUs() - parkAt }
                }
                val now = nowUs()
                rawSend(data); videoPackets++; videoOctets += data.size - 12
                packetCount++
                if (measureTiming) sendUs += nowUs() - now
                repairs.source(data.size, now)
                if (fecEnabled) fec?.offer(data, now)?.let { if (parity.size < 4) parity += it to minOf(deadline, now + 20_000) }
                if (config.adaptiveBitrate) {
                    val seq = ((data[2].toInt() and 255) shl 8) or (data[3].toInt() and 255)
                    if (config.adaptiveTransport) cache.put(seq, data, now, repairDeadline,
                        if (frame.keyFrame) VideoLatencyBudget.SCENE_REPAIR_US else frameTransport.receiverUs)
                    else cache.put(seq, data, now, minOf(deadline + 20_000, now + if (frame.keyFrame) 150_000 else 50_000))
                } else legacyNext += data.size * 8_000_000L / legacyRate
            }
            sentFrames++
            completed = true
            if (!config.adaptiveTransport && !frame.keyFrame && nowUs() - frame.enqueuedUs < 30_000) recoveryPressure.healthy()
            if (frame.keyFrame) {
                lastIdrBytes = frame.size; lastIdrSendUs = nowUs() - beginUs
                synchronized(lock) { recoverySentUs = nowUs(); recoveryProgress.reset() }
            }
        } catch (_: ExpiredFrame) {
            synchronized(lock) { if (chain == epoch) dropChain(if (outcome == 1L) "admission_hard_limit" else "frame_interrupted") }; droppedFrames++
        } finally {
            frameSending = false
            measuringFrame = false
            val endUs = nowUs()
            // Commands can replace tracks during maintain(); do not attribute an interrupted old AU to the new track.
            if (config.generation == ageGeneration) {
                videoAges.send(frame, beginUs, endUs, completed)
                if (measureWork && adaptationDiagnostics && diagnosticEpoch == measuredEpoch) {
                    sendWork.record(frame, beginUs, endUs, completed, admissionPath, predictedSendUs, predictedWireBytes,
                        packetCount, requestedParkUs, actualParkUs, maintenanceUs, sendUs, frameSocketUs)
                }
            }
            trace?.record(2, traceSsrc, stamp, frame.enqueuedUs, beginUs, nowUs(),
                frame.size.toLong() or (if (frame.keyFrame) 1L shl 32 else 0) or (outcome shl 40), controller.networkBudget.toLong())
            trace?.record(3, traceSsrc, stamp, beginUs, requestedParkUs, actualParkUs, maintenanceUs, sendUs)
        }
    }
    private fun sendAudio() {
        val audio = config.audio ?: return
        if (config.adaptiveBitrate && pacer.waitUs(nowUs()) > 1000) return
        val frame = synchronized(lock) { audioFrames.removeFirstOrNull() } ?: return
        val now = nowUs()
        if (now - frame.enqueuedUs > 50_000) return
        audioQueueAge.add(now - frame.enqueuedUs)
        val data = AudioRtp(audioSequence, timestamp(frame.ptsUs, 48_000, audio.rtpTimestampBase), audio.ssrc, frame.bytes, audio.codec).bytes()
        audioSequence = (audioSequence + 1) and 65535
        rawSend(data); audioPackets++; audioOctets += data.size - 12
        repairs.source(data.size, now)
    }
    private fun sendRetransmit() {
        if (!config.adaptiveBitrate || !retransmission || pacer.waitUs(nowUs()) > 500) return
        val sequence = retransmits.removeFirstOrNull() ?: return
        cache.take(sequence, nowUs(), controller.rttUs ?: 20_000)?.let {
            if ((!config.shortFec && !config.adaptiveTransport) || repairs.allow(it.size, nowUs())) { rawSend(it); retries++; videoPackets++; videoOctets += it.size - 12 }
        }
    }
    private fun sendParity() {
        val now = nowUs()
        while (parity.firstOrNull()?.let { now >= it.second } == true) parity.removeFirst()
        if (!fecEnabled || pacer.waitUs(now) > 500 || synchronized(lock) { frames.firstOrNull()?.let { now - it.enqueuedUs > 10_000 } == true }) return
        val packet = parity.removeFirstOrNull() ?: return
        if (repairs.allow(packet.first.size, now)) { rawSend(packet.first); fecPackets++ }
    }
    private fun rawSend(data: ByteArray) {
        if (config.congestionFeedback && !Rtcp.isRtcp(data, data.size) && data.size >= 12) {
            val buffer = java.nio.ByteBuffer.wrap(data)
            packetFeedback.sent(buffer.getInt(8).toLong() and 0xffff_ffffL, buffer.getShort(2).toInt() and 65535, data.size, nowUs())
        }
        val timed = trace != null || measuringFrame
        val sendAt = if (timed) nowUs() else 0L
        var sentAt = 0L
        try { socket.send(DatagramPacket(data, data.size)) }
        finally {
            if (timed) sentAt = nowUs()
            if (measuringFrame) frameSocketUs += sentAt - sendAt
        }
        networkBytes += data.size + 28
        if (config.adaptiveBitrate) pacer.sent(data.size, nowUs())
        trace?.packet(1, data, data.size, sendAt, sentAt)
    }
    private fun timestamp(ptsUs: Long, rate: Int, base: Long) = (base + (ptsUs - originUs).coerceAtLeast(0) * rate / 1_000_000) and 0xffff_ffffL
    /** Stop workers but keep the old UDP endpoint bound until the peer acknowledges a new CONFIG.
     * Closing it earlier turns an in-flight RTCP report into ICMP Port Unreachable on direct LAN. */
    fun retire() {
        closed.set(true)
        synchronized(lock) { frames.clear(); audioFrames.clear(); incoming.clear(); encoded.clear(); bytes = 0 }
    }
    override fun close() { retire(); socket.close() }
    private fun nowUs() = System.nanoTime() / 1000
}
