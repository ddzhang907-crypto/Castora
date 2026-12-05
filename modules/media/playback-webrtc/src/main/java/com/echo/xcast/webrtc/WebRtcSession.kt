package com.echo.xcast.webrtc

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.util.Log
import com.echo.xcast.api.*
import com.echo.xcast.common.android.AndroidLanMonitor
import com.echo.xcast.common.android.HardwareVideoDecoders
import com.echo.xcast.ui.api.ContentGeometry
import com.echo.xcast.webcast.api.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/** Owns one native stack. All native mutations run on worker, callbacks only enqueue bounded work. */
internal class WebRtcSession(private val context: Context, private val scope: CoroutineScope,
    private val lease: WebcastLease, focus: AudioFocusPort, private val events: PlaybackEventSink) : RenderSession, AudioControl {
    override val capabilities = RenderCapabilities.LIVE.copy(mirrorSync = true)
    override val timeline: TimelineControl? = null
    override val audio: AudioControl = this
    private val pcmOutput = WebRtcPcmOutput()
    private var mirrorMode = MirrorPlaybackMode.FAST
    private var modeRevision = 0L
    private var videoReceiver: RtpReceiver? = null
    private var lastModeState: MirrorPlaybackState? = null
    override val mirrorPlayback = MirrorPlaybackControl { mode, revision -> post {
        if (revision >= modeRevision) { mirrorMode = mode; modeRevision = revision; applyMirrorMode() }
    } }
    private fun applyMirrorMode() {
        val enabled = mirrorMode == MirrorPlaybackMode.SYNCHRONIZED
        val clockReady = pcmOutput.timestampValid
        // Missing device-clock evidence must also remove the native synchronization hold.
        // Keep the user's request so a fresh clock can resume it on the next observation.
        val result = videoReceiver?.setReceiveSynchronization(enabled && clockReady, 200) ?: 0
        val status = when {
            result < 0 -> MirrorSyncStatus.UNAVAILABLE
            !enabled -> MirrorSyncStatus.FAST
            !clockReady -> MirrorSyncStatus.WAITING_FOR_CLOCK
            result == 2 -> MirrorSyncStatus.SYNCHRONIZED
            result == 3 -> MirrorSyncStatus.LIMITED
            result == 4 -> MirrorSyncStatus.APPLYING
            else -> MirrorSyncStatus.WAITING_FOR_CLOCK
        }
        val state = MirrorPlaybackState(mirrorMode,
            if (enabled && result >= 2) MirrorPlaybackMode.SYNCHRONIZED else MirrorPlaybackMode.FAST, status, modeRevision)
        if (state != lastModeState) {
            lastModeState = state
            emit(PlaybackEvent.MirrorPlaybackChanged(version, state))
            Log.i("Webcast", "mirrorMode=$state nativeState=$result")
        }
    }
    val geometry = MutableStateFlow(ContentGeometry())
    var retired: () -> Unit = {}
    private val closed = AtomicBoolean(false)
    private val output = AtomicBoolean(false)
    private val queued = AtomicInteger()
    private val retirement = CompletableDeferred<Unit>()
    private val worker = Executors.newSingleThreadScheduledExecutor { action -> Thread(action, "WebcastPeer").apply { isDaemon = true } }
    private val signals = Channel<PlaybackEvent>(64)
    private val eventJob = scope.launch { for (event in signals) events.send(event) }
    private var incomingJob: Job? = null
    @Volatile private var version = 0L
    @Volatile private var admission = VideoAdmission.NONE
    @Volatile private var gain = 0.0
    @Volatile private var focusAllowed = false
    @Volatile private var hasAudio = false
    private var volume = 0
    private var muted = true
    private val focusLease = focus.register { allowed ->
        focusAllowed = allowed
        post { applyGain() }
        emit(PlaybackEvent.AudioOutputAllowed(version, allowed && gain > 0))
    }
    private var egl: EglBase? = null
    @Volatile private var renderer: EglRenderer? = null
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var video: VideoTrack? = null
    private var audioTrack: AudioTrack? = null
    private var data: DataChannel? = null
    private var surface: SurfaceTexture? = null
    @Volatile private var surfaceAttached = false
    private var remoteSet = false
    private var answerSent = false
    private val candidates = ArrayList<WebcastSignal.Ice>()
    private val localCandidates = ArrayList<IceCandidate>()
    private var localIceCount = 0
    private var remoteIceCount = 0
    private var iceFailure: ScheduledFuture<*>? = null
    private var heartbeat: ScheduledFuture<*>? = null
    private var statistics: ScheduledFuture<*>? = null
    private var statisticsPending = false
    private val receiverStats = ReceiverStats()
    private var loggedPair: String? = null
    private val renderedFrames = AtomicLong()
    private val largestRenderGapMs = AtomicLong()
    private val lastRenderNs = AtomicLong()
    private var lastPeer = 0L
    private val sink = VideoSink { frame ->
        if (!closed.get()) {
            val w = frame.rotatedWidth; val h = frame.rotatedHeight
            if (geometry.value.width != w || geometry.value.height != h) geometry.value = ContentGeometry(w, h)
            renderer?.onFrame(frame)
        }
    }

    override fun setVideoAdmission(admission: VideoAdmission) { this.admission = admission }
    override fun load(media: MediaItem, version: Long) {
        check(this.version == 0L && !closed.get())
        this.version = version
        incomingJob = scope.launch {
            try { for (signal in lease.incoming) post { handle(signal) } }
            finally { close() }
        }
    }
    private fun handle(signal: WebcastSignal) {
        when (signal) {
            is WebcastSignal.Offer -> {
                check(pc == null)
                require(signal.sdp.length <= 49_152 && Regex("(?m)^m=video ").findAll(signal.sdp).count() == 1 &&
                    Regex("(?m)^m=audio ").findAll(signal.sdp).count() == 1 && signal.sdp.contains("H264/90000", true) && signal.sdp.contains("opus/48000", true))
                initialize()
                pc!!.setRemoteDescription(sdpObserver(onSet = {
                    remoteSet = true
                    candidates.toList().also { candidates.clear() }.forEach(::addIce)
                    pc!!.createAnswer(sdpObserver(onCreate = { answer ->
                        pc!!.setLocalDescription(sdpObserver(onSet = {
                            check(lease.send(WebcastSignal.Answer(answer.description))) { "Signaling unavailable during answer" }
                            answerSent = true
                            Log.i("WebcastIce", "answer sent")
                            localCandidates.toList().also { localCandidates.clear() }.forEach(::sendIce)
                        }), answer)
                    }), MediaConstraints())
                }), SessionDescription(SessionDescription.Type.OFFER, signal.sdp))
            }
            is WebcastSignal.Ice -> if (remoteSet) addIce(signal) else { check(candidates.size < 128); candidates.add(signal) }
            is WebcastSignal.End -> close()
            else -> error("Unexpected inbound signal")
        }
    }
    private fun initialize() {
        initializeLibrary(context)
        val shared = EglBase.create().also { egl = it }
        renderer = EglRenderer("Webcast").also { r ->
            r.init(shared.eglBaseContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
            r.addRenderListener {
                val renderNs = System.nanoTime()
                val previousNs = lastRenderNs.getAndSet(renderNs)
                renderedFrames.incrementAndGet()
                if (previousNs > 0) largestRenderGapMs.accumulateAndGet((renderNs - previousNs) / 1_000_000, ::maxOf)
                if (!closed.get() && surfaceAttached && output.compareAndSet(false, true)) {
                    val now = System.nanoTime() / 1_000_000
                    emit(PlaybackEvent.FirstOutput(version, OutputKind.VIDEO, now, now, OutputObservation.GL_OUTPUT))
                    emit(PlaybackEvent.Presented(version))
                }
            }
            surface?.let { r.createEglSurface(it); surfaceAttached = true }
        }
        val hardware = HardwareVideoDecoderFactory(shared.eglBaseContext, HardwareVideoDecoders::isAllowed)
        val decoders = object : VideoDecoderFactory {
            override fun getSupportedCodecs(): Array<VideoCodecInfo> = hardware.supportedCodecs.filter { it.name.equals("H264", true) }.toTypedArray()
            override fun createDecoder(info: VideoCodecInfo): VideoDecoder? {
                if (!info.name.equals("H264", true)) return null
                val decoder = hardware.createDecoder(info) ?: return null
                return object : VideoDecoder by decoder {
                    private var admittedWidth = 0
                    private var admittedHeight = 0
                    private fun admitSize(width: Int, height: Int) {
                        if (admittedWidth == width && admittedHeight == height) return
                        admit(width, height); admittedWidth = width; admittedHeight = height
                    }
                    override fun initDecode(settings: VideoDecoder.Settings, callback: VideoDecoder.Callback): VideoCodecStatus {
                        return try {
                            admitSize(settings.width, settings.height)
                            Log.i("Webcast", "hardware decoder=${decoder.implementationName} size=${settings.width}x${settings.height}")
                            decoder.initDecode(settings, callback).also { if (it != VideoCodecStatus.OK) fail("Hardware decoder initialization failed") }
                        } catch (_: Exception) { fail("Unsupported hardware video mode"); VideoCodecStatus.ERROR }
                    }
                    override fun decode(frame: EncodedImage, info: VideoDecoder.DecodeInfo?): VideoCodecStatus {
                        return try {
                            if (frame.encodedWidth > 0 && frame.encodedHeight > 0) admitSize(frame.encodedWidth, frame.encodedHeight)
                            decoder.decode(frame, info)
                        } catch (_: Exception) { fail("Video format exceeds admitted bounds"); VideoCodecStatus.ERROR }
                    }
                }
            }
        }
        check(decoders.supportedCodecs.isNotEmpty()) { "No permitted H264 hardware decoder" }
        val audio = JavaAudioDeviceModule.builder(context)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setUseStereoOutput(true).setOutputSampleRate(48000).setPcmOutput(pcmOutput).setUseLowLatency(true).setEnableVolumeLogger(false)
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(error: String) { fail("System audio initialization failed") }
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode, error: String) { fail("System audio start failed") }
                override fun onWebRtcAudioTrackError(error: String) { fail("System audio output failed") }
            }).createAudioDeviceModule().also { adm = it; it.setSpeakerMute(true) }
        val hotspots = AndroidLanMonitor.currentHotspotEndpoints(context)
        val options = PeerConnectionFactory.Options().apply {
            // Soft AP has no ConnectivityManager Network. The SDK monitor marks it
            // unavailable, so use native interface enumeration/socket binding for this session.
            disableNetworkMonitor = hotspots.isNotEmpty()
        }
        Log.i("WebcastIce", "networkMonitor=${!options.disableNetworkMonitor} hotspotInterfaces=${hotspots.map { it.interfaceName }.distinct()}")
        factory = PeerConnectionFactory.builder().setOptions(options)
            .setAudioDeviceModule(audio).setVideoDecoderFactory(decoders).createPeerConnectionFactory()
        pc = factory!!.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            audioJitterBufferFastAccelerate = true
        }, observer) ?: error("PeerConnection creation failed")
        applyGain()
    }
    private fun admit(width: Int, height: Int) {
        check(maxOf(width, height) <= 1920 && minOf(width, height) <= 1080 && width > 0 && height > 0)
        admission.admit(VideoResourceDemand("video/avc", width, height, 30))
    }
    private fun addIce(ice: WebcastSignal.Ice) {
        ice.candidate?.let {
            check(pc?.addIceCandidate(IceCandidate(ice.mid, ice.line ?: 0, it)) == true)
            remoteIceCount++
            logIce("remote", remoteIceCount, it)
        }
    }
    private fun sendIce(ice: IceCandidate) {
        check(lease.send(WebcastSignal.Ice(ice.sdp, ice.sdpMid, ice.sdpMLineIndex))) { "Signaling unavailable during ICE" }
        localIceCount++
        logIce("local", localIceCount, ice.sdp)
    }
    private fun logIce(direction: String, count: Int, candidate: String) {
        // Only classify the candidate. Never log addresses, ports, ICE credentials or SDP.
        val fields = candidate.split(' ')
        val protocol = fields.getOrNull(2)?.lowercase().takeIf { it == "udp" || it == "tcp" } ?: "unknown"
        val type = fields.getOrNull(7).takeIf { it in listOf("host", "srflx", "prflx", "relay") } ?: "unknown"
        val address = fields.getOrNull(4).orEmpty()
        val family = when {
            address.endsWith(".local", true) -> "mdns"
            ':' in address -> "ipv6"
            address.matches(Regex("[0-9]+(?:\\.[0-9]+){3}")) -> "ipv4"
            else -> "unknown"
        }
        Log.i("WebcastIce", "$direction candidate=$count protocol=$protocol type=$type family=$family")
    }
    private fun sdpObserver(onSet: () -> Unit = {}, onCreate: (SessionDescription) -> Unit = {}) = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) { post { onCreate(sdp) } }
        override fun onSetSuccess() { post(onSet) }
        override fun onCreateFailure(error: String) { fail("SDP creation failed") }
        override fun onSetFailure(error: String) { fail("SDP rejected") }
    }
    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i("WebcastIce", "iceConnection=$state")
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) { post {
            Log.i("WebcastIce", "gathering=$state localCandidates=$localIceCount remoteCandidates=$remoteIceCount")
        } }
        override fun onIceCandidate(candidate: IceCandidate) { post {
            if (answerSent) sendIce(candidate) else { check(localCandidates.size < 128); localCandidates.add(candidate) }
        } }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track()
            post {
                when (track) {
                    is VideoTrack -> { check(video == null); videoReceiver = transceiver.receiver; applyMirrorMode(); video = track; track.addSink(sink) }
                    is AudioTrack -> {
                        check(audioTrack == null); track.setVolume(0.0); track.setEnabled(false)
                        audioTrack = track; hasAudio = true; scope.launch { refreshFocus() }; applyGain()
                    }
                }
            }
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) { post {
            Log.i("WebcastIce", "peerConnection=$state localCandidates=$localIceCount remoteCandidates=$remoteIceCount")
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> { iceFailure?.cancel(false); iceFailure = null; startHeartbeat(); startStatistics() }
                PeerConnection.PeerConnectionState.DISCONNECTED -> if (iceFailure == null) iceFailure = worker.schedule({ fail("LAN connection timed out") }, 10, TimeUnit.SECONDS)
                PeerConnection.PeerConnectionState.FAILED -> fail("LAN connection failed")
                else -> Unit
            }
        } }
        override fun onDataChannel(channel: DataChannel) { post {
            check(data == null && channel.label() == "webcast-control-v1")
            data = channel
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary || buffer.data.remaining() > 1024) return
                    val bytes = ByteArray(buffer.data.remaining()); buffer.data.get(bytes)
                    post { control(String(bytes, Charsets.UTF_8)) }
                }
            })
            startHeartbeat()
        } }
    }
    private fun startHeartbeat() {
        if (heartbeat != null) return
        lastPeer = System.nanoTime()
        heartbeat = worker.scheduleAtFixedRate({
            if (!closed.get()) {
                if (System.nanoTime() - lastPeer > 20_000_000_000L) fail("Peer heartbeat timed out")
                else sendControl("ping")
            }
        }, 5, 5, TimeUnit.SECONDS)
    }
    private fun startStatistics() {
        if (statistics != null) return
        statistics = worker.scheduleWithFixedDelay({
            if (!closed.get() && !statisticsPending) {
                applyMirrorMode()
                val current = pc
                if (current != null) {
                    statisticsPending = true
                    runCatching {
                        current.getStats { report -> post {
                            statisticsPending = false
                            if (pc === current) runCatching {
                                val points = report.statsMap.values.map { RtcStatsPoint(it.id, it.type, it.timestampUs, it.members) }
                                if (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                                    receiverStats.selectedPair(points)?.let { pair ->
                                        val id = pair["pairId"].toString()
                                        if (id != loggedPair) {
                                            loggedPair = id
                                            Log.d("WebcastStats", JSONObject(pair).put("event", "selected-pair")
                                                .put("sessionId", lease.identity.sessionId).toString())
                                        }
                                    }
                                }
                                val value = JSONObject().put("sessionId", lease.identity.sessionId).put("generation", lease.identity.generation)
                                    .put("atMs", System.nanoTime() / 1_000_000)
                                    .put("renderedFrames", renderedFrames.getAndSet(0))
                                    .put("largestRenderGapMs", largestRenderGapMs.getAndSet(0))
                                    .put("sinceLastRenderMs", lastRenderNs.get().takeIf { it > 0 }?.let { (System.nanoTime() - it) / 1_000_000 } ?: JSONObject.NULL)
                                    .put("streams", org.json.JSONArray(receiverStats.sample(points).map { fields ->
                                        JSONObject().also { json -> fields.forEach { (key, value) -> json.put(key, value ?: JSONObject.NULL) } }
                                    }))
                                Log.d("WebcastStats", value.toString())
                            }.onFailure { Log.d("WebcastStats", "sample unavailable: ${it.javaClass.simpleName}") }
                        } }
                    }.onFailure {
                        statisticsPending = false
                        Log.d("WebcastStats", "getStats unavailable: ${it.javaClass.simpleName}")
                    }
                }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }
    private fun control(raw: String) {
        val value = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (value.optString("sessionId") != lease.identity.sessionId || value.optInt("generation") != lease.identity.generation) return
        when (value.optString("type")) {
            "ping" -> { lastPeer = System.nanoTime(); sendControl("pong") }
            "pong" -> lastPeer = System.nanoTime()
            "end" -> { lease.send(WebcastSignal.End("sender-ended")); close() }
        }
    }
    private fun sendControl(type: String) {
        val channel = data ?: return
        if (channel.state() != DataChannel.State.OPEN || channel.bufferedAmount() > 4096) return
        val text = JSONObject().put("type", type).put("sessionId", lease.identity.sessionId).put("generation", lease.identity.generation).toString()
        channel.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8)), false))
    }
    override fun setVolume(level: Int, muted: Boolean) { volume = level.coerceIn(0, 100); this.muted = muted; refreshFocus() }
    private fun refreshFocus() {
        gain = if (!muted && !closed.get()) volume / 100.0 else 0.0
        focusLease.update(hasAudio && gain > 0)
        post { applyGain() }
    }
    private fun applyGain() {
        val allowed = focusAllowed && gain > 0 && !closed.get()
        audioTrack?.setVolume(if (allowed) gain else 0.0)
        audioTrack?.setEnabled(allowed)
        pcmOutput.allowed = allowed
        adm?.setSpeakerMute(!allowed)
    }
    fun attach(texture: SurfaceTexture) { post {
        if (surface === texture) return@post
        renderer?.releaseEglSurface { }
        surface = texture; renderer?.createEglSurface(texture); surfaceAttached = renderer != null
    } }
    fun detach(texture: SurfaceTexture, releaseTexture: Boolean = false) {
        val released = AtomicBoolean(false)
        val release = { if (releaseTexture && released.compareAndSet(false, true)) texture.release() }
        // A concurrent close may discard queued UI work. Keep ownership until EGL retirement,
        // even if the ordinary detach action never runs.
        val retirementRelease = if (releaseTexture) retirement.invokeOnCompletion { release() } else null
        if (closed.get()) return
        post {
            if (surface === texture) {
                surfaceAttached = false; surface = null
                val r = renderer
                if (r != null) r.releaseEglSurface { release(); retirementRelease?.dispose() }
                else { release(); retirementRelease?.dispose() }
            } else { release(); retirementRelease?.dispose() }
        }
    }
    private fun post(action: () -> Unit) {
        if (closed.get()) return
        if (queued.incrementAndGet() > 160) { queued.decrementAndGet(); fail("WebRTC callback queue overflow"); return }
        try {
            worker.execute {
                try { if (!closed.get()) action() }
                catch (failure: Exception) { fail("WebRTC ${failure.javaClass.simpleName} at ${failure.stackTrace.firstOrNull()}") }
                catch (failure: LinkageError) {
                    // Native/JNI packaging errors must retire this session, not silently disappear
                    // into ScheduledThreadPoolExecutor's Future and leave a startup hanging.
                    fail("WebRTC linkage: ${failure.javaClass.simpleName}: ${failure.message}")
                }
                finally { queued.decrementAndGet() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { queued.decrementAndGet() }
    }
    private fun emit(event: PlaybackEvent) {
        if (!closed.get() && !signals.trySend(event).isSuccess) fail("Playback event queue overflow")
    }
    private fun fail(reason: String) {
        if (closed.get()) return
        signals.trySend(PlaybackEvent.Failed(version, "网页投屏中断，请重新连接。"))
        Log.w("Webcast", reason)
        close()
    }
    override fun stop(version: Long) { close() }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        incomingJob?.cancel(); iceFailure?.cancel(false); heartbeat?.cancel(false); statistics?.cancel(false)
        scope.launch {
            focusLease.close()
            worker.execute {
                try {
                    runCatching { sendControl("end") }
                    runCatching { audioTrack?.setVolume(0.0); audioTrack?.setEnabled(false); adm?.setSpeakerMute(true) }
                    runCatching { video?.removeSink(sink) }; video = null; audioTrack = null
                    runCatching { data?.unregisterObserver(); data?.close(); data?.dispose() }; data = null
                    runCatching { pc?.close(); pc?.dispose() }; pc = null
                    videoReceiver = null
                    runCatching { factory?.dispose() }; factory = null
                    runCatching { adm?.release() }; adm = null
                    surfaceAttached = false
                    runCatching { renderer?.release() }; renderer = null
                    runCatching { egl?.release() }; egl = null
                } finally {
                    lease.close(); signals.close(); retirement.complete(Unit); retired(); worker.shutdown()
                }
            }
        }
    }
    override fun closeWhenReleased(released: () -> Unit) { close(); retirement.invokeOnCompletion { released() } }
    companion object {
        private var initialized = false
        @Synchronized private fun initializeLibrary(context: Context) {
            if (initialized) return
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
            initialized = true
        }
    }
}
