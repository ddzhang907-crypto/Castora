package com.echo.xcast.miracast.rtsp

import com.echo.xcast.miracast.sink.*
import com.echo.xcast.miracast.rtsp.VideoQuality
import com.echo.xcast.miracast.transport.RtpReceiver
import com.echo.xcast.miracast.transport.RtpIngress
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import com.echo.xcast.miracast.wire.UibcCapabilities
import com.echo.xcast.miracast.wire.RtspWireTrace
import com.echo.xcast.miracast.hdcp.*

sealed interface WfdConnectionResult {
    data object Finished : WfdConnectionResult
    data class RetryableFailure(val cause: Exception) : WfdConnectionResult
}

/** No P2P, Android, Cast commands or playback implementation enters this IP runtime. */
class SinkSession(private val local: InetAddress, private val remote: InetAddress, private val port: Int,
    private val host: SinkHost, private val diagnostic: (String) -> Unit = {},
    private val startup: SinkStartup = IpStartup(), private val traceRtsp: Boolean = false,
    private val capabilityProfile: WfdCapabilityProfile = WfdCapabilityProfile.STANDARD,
    private val video: WfdVideoCapabilities = WfdVideoCapabilities(VideoQuality.NORMAL),
    private val extensions: SinkExtensions = SinkExtensions(),
    private val hdcpProvider: HdcpProvider = HdcpProvider.NONE,
    private val rtcpDiagnostics: () -> Boolean = { extensions.rtcpDiagnostics },
    private val rtpIngress: RtpIngress.Factory = RtpIngress.DATAGRAM) : AutoCloseable {
    val uibc = SinkUibc()
    @Volatile var videoDimensions: Pair<Int, Int>? = null; private set
    @Volatile var videoMime: String = "video/avc"; private set
    @Volatile private var protection: HdcpReceiver? = null
    fun disableInput() = uibc.close()
    private enum class Delivery { TRANSPORT, MEDIA, PLAYING, PAUSED, RESUMED }
    private data class PlaybackCommand(val paused: Boolean, val done: CompletableDeferred<Unit>)
    private val playbackCommands = Channel<PlaybackCommand>(8)
    @Volatile var playbackPaused = false; private set
    suspend fun setPaused(value: Boolean) {
        check(mediaSubmissionStarted && !closed.get() && !stopping.get()) { "No active session" }
        val command = PlaybackCommand(value, CompletableDeferred())
        check(playbackCommands.trySend(command).isSuccess) { "Playback command queue full" }
        withTimeout(6000) { command.done.await() }
    }
    fun requestIdr() { check(!closed.get()); keyFrame.set(true) }
    private val closed = AtomicBoolean()
    private val stopping = AtomicBoolean()
    private val keyFrame = AtomicBoolean(true)
    private val initialIdr = AtomicBoolean(true)
    private val recovering = AtomicBoolean(true)
    @Volatile private var socket: Socket? = null
    @Volatile private var producer: SinkMediaPort? = null
    @Volatile private var rtp: RtpReceiver? = null
    @Volatile var mediaSubmissionStarted: Boolean = false
        private set
    fun teardown() {
        stopping.set(true)
        // Connecting sockets have no RTSP session to close; unblock the bounded connector.
        socket?.takeUnless { it.isConnected }?.let { runCatching { it.close() } }
    }

    suspend fun run(): WfdConnectionResult = withContext(Dispatchers.IO) {
        var submissions: Job? = null
        var playbackCommand: PlaybackCommand? = null
        try {
            val control = connect()
            val connectionAtMs = startup.nowMs()
            startup.connected()
            diagnostic("TCP connected remote=${remote.hostAddress}:$port")
            control.tcpNoDelay = true; control.soTimeout = 20
            check(!closed.get())
            val stream = host.createMedia({ keyFrame.set(true) }, { needed ->
                keyFrame.set(needed)
                if (needed) recovering.set(true)
                else if (recovering.compareAndSet(true, false)) diagnostic("video_recovered")
                if (!needed && producer?.consumerReady == true && initialIdr.compareAndSet(true, false)) {
                    startup.stage("valid_idr")
                    startup.report("video_ready", force = true)
                }
            }, diagnostic).also { producer = it }
            // All sessions retain complete RX/TX messages; optional startup timing is separate.
            val wireTrace = RtspWireTrace(RtspWireTrace.Role.SINK, diagnostic)
            val trace = if (traceRtsp) RtspHandshakeTrace(startup.startedAtMs, connectionAtMs, diagnostic) else null
            val receiver = RtpReceiver(local, remote, stream, diagnostic, { startup.stage("first_rtp") },
                rtcpDiagnostics = rtcpDiagnostics, ingressFactory = rtpIngress).also { rtp = it }
            if (extensions.hdcp && host.protectedPlaybackAvailable && hdcpProvider.capability(HdcpRole.RX).available) {
                protection = hdcpProvider.receiver(local, remote)
            }
            val negotiation = WfdNegotiation(remote.hostAddress!!, receiver.rtpPort, receiver.rtcpPort, diagnostic, capabilityProfile, video,
                if (extensions.uibc) UibcCapabilities.SUPPORTED else UibcCapabilities.NONE, protection?.port)
            val framer = RtspFramer()
            val input = control.getInputStream(); val output = control.getOutputStream()
            val bytes = ByteArray(8192)
            var running = true
            var mediaJob: Job? = null
            var controlJob: Job? = null
            var waitingForConsumerAt = 0L
            var playSent = false
            var playingAt: Long? = null
            var lastHeartbeatMs = 0L
            var renewingAt: Long? = null
            val capabilityRequests = mutableSetOf<Int>()
            // Only TRANSPORT_READY, SetMedia and PROTOCOL_READY use this bounded mailbox.
            // Core admission/publication may run on main; it must never stall RTSP I/O.
            val commands = Channel<Delivery>(8)
            val mediaAccepted = CompletableDeferred<Long>()
            submissions = launch {
                try {
                    startup.stage("core_delivery_wait")
                    withTimeout(startup.remainingMs()) { host.awaitAdmission() }
                    startup.stage("core_delivery_ready")
                    for (command in commands) {
                        ensureActive()
                        if (closed.get() || stopping.get()) break
                        if (command == Delivery.MEDIA) {
                            mediaSubmissionStarted = true
                            startup.stage("media_submit_started")
                        }
                        when (command) {
                            Delivery.MEDIA -> if (negotiation.protectedMedia) host.reserveProtectedMedia(stream, checkNotNull(protection))
                                else host.reserveMedia(stream)
                            Delivery.TRANSPORT -> host.progress(SinkMilestone.TRANSPORT_READY, connectionAtMs)
                            Delivery.PLAYING -> host.progress(SinkMilestone.PROTOCOL_READY, startup.nowMs())
                            Delivery.PAUSED -> host.paused(true)
                            Delivery.RESUMED -> host.paused(false)
                        }
                        if (command == Delivery.MEDIA) {
                            val acceptedAt = startup.nowMs()
                            startup.stage("media_accepted", acceptedAt)
                            mediaAccepted.complete(acceptedAt)
                        }
                    }
                } finally { commands.cancel() }
            }
            commands.trySend(Delivery.TRANSPORT).getOrThrow()
            suspend fun effects(items: List<WfdNegotiation.Effect>) {
                for (effect in items) when (effect) {
                    is WfdNegotiation.Effect.Send -> {
                        if (negotiation.phase in listOf(WfdNegotiation.Phase.CLOSING, WfdNegotiation.Phase.CLOSED) || effect.message.method == "TEARDOWN" ||
                            (effect.message.status ?: 0) >= 400) {
                            diagnostic("RTSP send ${effect.message.method} cseq=${effect.message.cseq}")
                        }
                        val wire = effect.message.encode()
                        val writeStartedAt = startup.nowMs()
                        output.write(wire); output.flush()
                        val sentAt = startup.nowMs()
                        if (effect.message.status != null && capabilityRequests.remove(effect.message.cseq)) {
                            startup.stage("capabilities_sent", sentAt)
                        }
                        if (effect.message.method == "SETUP") startup.stage("setup_sent", sentAt)
                        if (effect.message.method == "PLAY") startup.stage("play_sent", sentAt)
                        wireTrace.sent(effect.message, wire)
                        trace?.sent(effect.message, writeStartedAt, sentAt, negotiation.phase)
                    }
                    is WfdNegotiation.Effect.Transport -> receiver.configure(effect.rtpPort, effect.rtcpPort)
                    is WfdNegotiation.Effect.UibcSelected -> {
                        if (effect.value.available) uibc.configure(CoroutineScope(currentCoroutineContext()), local, remote, effect.value, diagnostic)
                        else uibc.setEnabled(false)
                    }
                    is WfdNegotiation.Effect.UibcEnabled -> uibc.setEnabled(effect.enabled)
                    WfdNegotiation.Effect.ReserveMedia -> {
                        startup.stage("setup_completed")
                        commands.trySend(Delivery.MEDIA).getOrThrow()
                    }
                    WfdNegotiation.Effect.Playing -> {
                        val firstPlay = playingAt == null
                        playingAt = startup.nowMs()
                        if (firstPlay) lastHeartbeatMs = startup.nowMs()
                        receiver.playStarted()
                        playbackPaused = false; uibc.setPaused(false)
                        if (!firstPlay) { stream.discontinuity(SinkDiscontinuity.SOURCE_RESET); keyFrame.set(true) }
                        startup.stage("play_acknowledged")
                        startup.report("playing", force = true)
                        if (firstPlay) commands.trySend(Delivery.PLAYING).getOrThrow()
                        commands.trySend(Delivery.RESUMED).getOrThrow()
                        diagnostic("playback_state=PLAYING")
                        // SetMedia already starts the immediate container backend. RTSP PLAY
                        // is a wire acknowledgement, not a local timeline command or Presented.
                    }
                    WfdNegotiation.Effect.Paused -> {
                        playbackPaused = true; receiver.pause(); uibc.setPaused(true)
                        stream.discontinuity(SinkDiscontinuity.SOURCE_RESET)
                        commands.trySend(Delivery.PAUSED).getOrThrow()
                        diagnostic("playback_state=PAUSED")
                    }
                    WfdNegotiation.Effect.Closed -> running = false
                }
            }
            var closingAt = 0L
            var playbackPendingAt: Long? = null
            try {
                while (running && !closed.get()) {
                    ensureActive()
                    val now = startup.nowMs()
                    if (stopping.get() && closingAt == 0L) { closingAt = now; effects(negotiation.teardown()) }
                    if (closingAt > 0 && now - closingAt >= 500) break
                    if (!stopping.get() && playingAt != null) {
                        if (playbackCommand == null && !negotiation.hasPlaybackPending) {
                            playbackCommands.tryReceive().getOrNull()?.let {
                                playbackCommand = it; effects(negotiation.setPaused(it.paused))
                            }
                        }
                        playbackCommand?.let {
                            if (!negotiation.hasPlaybackPending && playbackPaused == it.paused) {
                                it.done.complete(Unit); playbackCommand = null
                            }
                        }
                        if (negotiation.hasPlaybackPending) {
                            val since = playbackPendingAt ?: now.also { playbackPendingAt = it }
                            check(now - since < 5000) { "Playback control timed out" }
                        } else playbackPendingAt = null
                    }
                    if (mediaAccepted.isCompleted && mediaJob == null && negotiation.phase == WfdNegotiation.Phase.PLAY) {
                        waitingForConsumerAt = mediaAccepted.await()
                        mediaJob = launch { receiver.receive() }
                        controlJob = launch { receiver.receiveControl() }
                    }
                    if (mediaJob != null && !playSent && negotiation.phase == WfdNegotiation.Phase.PLAY && !stopping.get()) {
                        check(now - waitingForConsumerAt < if (negotiation.protectedMedia) 15_000 else 5000) {
                            if (negotiation.protectedMedia) "Consumer/HDCP startup timed out" else "TS consumer startup timed out"
                        }
                        if (stream.consumerReady && (!negotiation.protectedMedia || protection?.status?.ready == true)) {
                            startup.stage("consumer_ready")
                            effects(negotiation.mediaReserved())
                            // The negotiation stays in PLAY until its response arrives.
                            playSent = true
                        }
                    }
                    val idrAllowed = !initialIdr.get() || playingAt?.let { now - it >= 250 } == true
                    if (negotiation.protectedMedia) {
                        val status = checkNotNull(protection).status
                        check(status.state !in listOf(HdcpState.FAILED, HdcpState.CLOSED)) { "HDCP authentication lost" }
                        check(status.state != HdcpState.AUTHENTICATED || status.ready) { "HDCP 2.2 required" }
                        if (status.state == HdcpState.RENEWING) {
                            val since = renewingAt ?: now.also { renewingAt = it }
                            check(now - since < 10_000) { "HDCP renewal timed out" }
                        } else renewingAt = null
                    }
                    effects(negotiation.recoverVideo(keyFrame.get() && idrAllowed, now))
                    if (playingAt == null && closingAt == 0L) {
                        startup.remainingMs()
                        startup.report("waiting_rtsp_${negotiation.phase}")
                    }
                    if (playingAt != null && closingAt == 0L) {
                        val silenceMs = now - lastHeartbeatMs
                        val overdueMs = silenceMs - negotiation.keepAliveMs
                        if (overdueMs >= 60_000) {
                            diagnostic("event=session_timeout_disconnect protocol=miracast peer=${remote.hostAddress}:$port " +
                                "reason=rtsp_heartbeat_missing timeoutMs=60000 elapsedMs=$overdueMs silenceMs=$silenceMs " +
                                "heartbeatIntervalMs=${negotiation.keepAliveMs}")
                            throw SocketTimeoutException("RTSP heartbeat missing")
                        }
                    }
                    try {
                        val count = input.read(bytes)
                        val receivedAt = startup.nowMs()
                        if (count < 0) {
                            diagnostic("RTSP peer closed phase=${negotiation.phase}")
                            if (!stopping.get() && negotiation.phase !in listOf(WfdNegotiation.Phase.CLOSING, WfdNegotiation.Phase.CLOSED))
                                throw java.io.EOFException("RTSP peer closed without TEARDOWN")
                            break
                        }
                        framer.feed(bytes, count) { message, wire ->
                            wireTrace.received(message, wire)
                        }.forEach {
                            // Each message may advance the phase before the next message from this TCP read.
                            trace?.received(it, receivedAt, negotiation.phase)
                            startup.stage("first_rtsp", receivedAt)
                            if (negotiation.phase == WfdNegotiation.Phase.NEGOTIATING) {
                                if (it.method == "GET_PARAMETER" && it.body.isNotBlank()) {
                                    startup.stage("capabilities_requested", receivedAt)
                                    if (capabilityRequests.size < 8) capabilityRequests += it.cseq
                                }
                                if (it.method == "SET_PARAMETER") {
                                    startup.stage("parameters_received", receivedAt)
                                    if (it.body.lineSequence().any { line ->
                                        line.substringBefore(':').trim() == "wfd_trigger_method" &&
                                            line.substringAfter(':').trim() == "SETUP"
                                    }) startup.stage("setup_trigger_received", receivedAt)
                                }
                            }
                            if (negotiation.phase in listOf(WfdNegotiation.Phase.CLOSING, WfdNegotiation.Phase.CLOSED) ||
                                it.method == "TEARDOWN" || (it.status ?: 0) >= 400) {
                                diagnostic("RTSP receive ${it.status ?: it.method} cseq=${it.cseq} phase=${negotiation.phase}")
                            }
                            effects(negotiation.receive(it))
                            if (playingAt != null && it.method == "GET_PARAMETER" && it.body.isBlank()) lastHeartbeatMs = receivedAt
                            videoDimensions = negotiation.videoDimensions
                            videoMime = negotiation.videoMime
                            // A source-triggered TEARDOWN owns the same bounded close window as
                            // a local disconnect, even when playback outlived the startup budget.
                            if (negotiation.phase == WfdNegotiation.Phase.CLOSING && closingAt == 0L) {
                                closingAt = startup.nowMs()
                            }
                        }
                    } catch (_: SocketTimeoutException) { Unit }
                }
            } finally { receiver.close(); mediaJob?.cancel(); controlJob?.cancel() }
            WfdConnectionResult.Finished
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            // Freeze the handoff boundary before deciding whether an IO failure can retry.
            // Otherwise SetMedia could begin between this check and cancellation in finally.
            submissions?.cancelAndJoin()
            when {
                closed.get() || stopping.get() -> WfdConnectionResult.Finished
                !mediaSubmissionStarted && failure is java.io.IOException -> WfdConnectionResult.RetryableFailure(failure)
                else -> throw failure
            }
        } finally {
            playbackCommand?.done?.completeExceptionally(IllegalStateException("Session closed"))
            while (true) (playbackCommands.tryReceive().getOrNull() ?: break).done.completeExceptionally(IllegalStateException("Session closed"))
            playbackCommands.close()
            close()
            withContext(NonCancellable) {
                submissions?.cancelAndJoin()
                withTimeoutOrNull(2000) { host.ended(mediaSubmissionStarted) }
            }
        }
    }
    private suspend fun connect(): Socket {
        currentCoroutineContext().ensureActive(); check(!closed.get() && !stopping.get())
        return P2pTcpConnector.connect(local, remote, port, startup.beginConnect()) { candidate ->
            socket = candidate
            if (closed.get() || stopping.get()) { candidate.close(); error("Miracast connection closed") }
        }
    }
    override fun close() {
        closed.set(true)
        uibc.close(); protection?.close()
        // Repeatable: cancellation may race allocation; run's finally closes the latest resources.
        runCatching { socket?.close() }; rtp?.close(); producer?.close()
    }
    companion object { const val TAG = "XCastMiracast" }
}
