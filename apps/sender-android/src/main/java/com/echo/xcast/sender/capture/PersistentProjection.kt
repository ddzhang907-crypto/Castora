package com.echo.xcast.sender.capture

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.BuildConfig
import com.echo.xcast.sender.ProjectionService
import com.echo.xcast.sender.R
import com.echo.xcast.sender.SenderState
import com.echo.xcast.sender.control.HandshakeClient
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ManualEndpoint
import com.echo.xcast.sender.encode.AudioCapture
import com.echo.xcast.sender.encode.AudioCaptureEncoder
import com.echo.xcast.sender.encode.OpusCaptureEncoder
import com.echo.xcast.sender.encode.VideoEncoder
import com.echo.xcast.sender.transport.MirrorMediaSender
import com.echo.xcast.wire.AudioCodec
import com.echo.xcast.wire.AudioConfig
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaSelection
import com.echo.xcast.wire.ReceiverHello
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.adaptive.AdaptiveVideoTier
import com.echo.xcast.wire.adaptive.MediaLoad
import com.echo.xcast.wire.adaptive.TierRatePolicy
import com.echo.xcast.wire.adaptive.TierSession
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTiers
import com.echo.xcast.wire.string

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import com.echo.xcast.wire.*
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlin.io.encoding.Base64

/** One projection, UDP transport and audio capture for the session. Only changed tracks retire. */
internal class PersistentProjection(
    private val context: Context,
    private val projection: MediaProjection,
    private val lan: LanConnection,
    private val endpoint: ManualEndpoint,
    private val client: HandshakeClient,
    private val receiver: ReceiverHello,
    private val local: MediaCapabilities,
    private val originUs: Long,
    private val requests: StateFlow<ProjectionService.CaptureRequest>,
    private val rebuild: (Int) -> Unit,
    private val tier: (ProjectionService.TierTarget) -> Unit,
    private val audioUnavailable: () -> Unit,
    private val state: (SenderState) -> Unit,
    private val onFirstPresentation: () -> Unit,
    private val stage: (String) -> Unit,
) {
    suspend fun run(): Unit = coroutineScope {
        val work = this
        val socket = DatagramSocket(null)
        var display: VirtualDisplay? = null
        var encoder: VideoEncoder? = null
        var drain: Job? = null
        var sound: AudioCapture? = null
        var audioJob: Job? = null
        var transport: MirrorMediaSender? = null
        var sending: Job? = null
        var config: MediaConfig? = null
        var mode: VideoMode? = null
        var lastRebuild = 0
        var key: Pair<Pair<Int, Int>, VideoPreference>? = null
        var ladder = emptyList<MediaSelection>()
        var adaptation: AdaptiveVideoTier? = null
        val tierSession = TierSession()
        val rejectedModes = mutableSetOf<VideoMode>()
        var generation = 0
        var lastStatusUs = 0L
        val opusFailed = java.util.concurrent.atomic.AtomicBoolean()
        // Failover is local to audio; it wakes this collector without changing the video request.
        val audioRevision = kotlinx.coroutines.flow.MutableStateFlow(0)
        val experiments = context.getSharedPreferences("transport_experiments", Context.MODE_PRIVATE)
        val opusFrameUs = if (BuildConfig.DEBUG && experiments.getInt("opusFrameUs", 10_000) == 5_000) 5_000 else 10_000
        val forceAac = BuildConfig.DEBUG && experiments.getBoolean("aac", false)
        val aimd = BuildConfig.DEBUG && experiments.getBoolean("aimd", false)
        val repairMode = if (BuildConfig.DEBUG) experiments.getInt("repairMode", 2) else 2
        val noFec = repairMode < 2 || BuildConfig.DEBUG && experiments.getBoolean("noFec", false)
        try {
            val remote = InetAddress.getByName(endpoint.address)
            lan.bindSocket(socket, remote)
            kotlinx.coroutines.flow.combine(requests, audioRevision) { request, revision -> request to revision }.collect { (request, _) ->
                withContext(Dispatchers.IO) {
                    val nextKey = request.size to request.preference
                    if (nextKey != key) {
                        val previousSpec = if (key?.second == request.preference) ladder.getOrNull(adaptation?.index ?: 0)?.tier else null
                        ladder = VideoTiers.ladder(local.copy(video = local.video.filter { it !in rejectedModes && (mode == null || it.mime == mode?.mime) }), requireNotNull(receiver.media), request.size.first, request.size.second, request.preference)
                        check(ladder.isNotEmpty()) { "No compatible video tier" }
                        adaptation = AdaptiveVideoTier(ladder, nowUs(), tierSession, previousSpec); key = nextKey
                        AndroidLogSink.i("XCastRate", "availableTiers=" + ladder.joinToString { "${it.tier}:${it.encoder.width}x${it.encoder.height}@${it.encoder.fps}" })
                    }
                    val decision = request.tier?.takeIf { it.size == request.size && it.preference == request.preference && it.decision == adaptation?.pending }?.decision
                    var selected = ladder[(decision?.index ?: adaptation?.index ?: 0).coerceIn(ladder.indices)]
                    var minimum = maxOf(selected.encoder.minBitrate, selected.decoder.minBitrate)
                    var maximum = minOf(selected.encoder.maxBitrate, selected.decoder.maxBitrate)
                    var bitrate = (decision?.bitrate ?: request.rebuild.takeIf { it > 0 && it != lastRebuild } ?: selected.bitrate).coerceIn(minimum, maximum)
                    val videoChanged = selected.encoder != mode || request.rebuild != lastRebuild
                    val useOpus = !forceAac && !opusFailed.get() && local.opus && receiver.media?.opus == true
                    val wantedCodec = if (!request.audio || !receiver.playbackAudio) null else if (useOpus) AudioCodec.OPUS
                        else AudioCodec.AAC.takeIf { local.aacLc && receiver.media?.aacLc == true }
                    val audioChanged = config?.audio?.codec != wantedCodec || audioJob?.isCompleted == true
                    if (!videoChanged && !audioChanged && config != null) return@withContext
                    if (videoChanged) {
                        encoder?.output = null
                        transport?.pauseVideo()
                        drain?.cancelAndJoin()
                        display?.surface = null
                        encoder?.close(); encoder = null
                        while (true) {
                            try {
                                stage("video_encoder")
                                val nextEncoder = VideoEncoder(selected.encoder, bitrate, rebuild, strictRate = request.rebuild > 0)
                                encoder = nextEncoder
                                val nextMode = selected.encoder
                                if (display == null) display = projection.createVirtualDisplay("XCast", nextMode.width, nextMode.height,
                                    context.resources.configuration.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, nextEncoder.surface, null, null)
                                else requireNotNull(display).apply {
                                    resize(nextMode.width, nextMode.height, context.resources.configuration.densityDpi); surface = nextEncoder.surface
                                }
                                drain = work.launch(Dispatchers.IO) {
                                    try { nextEncoder.drain() }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) { if (config != null) throw failure }
                                }
                                val (sps, pps) = withTimeout(8_000) { nextEncoder.parameters.await() }
                                val candidate = VideoConfig(nextMode.width, nextMode.height, nextMode.fps, bitrate, 1, 0,
                                    Base64.encode(sps), Base64.encode(pps), nextMode.profile, nextMode.level, nextMode.mime,
                                    nextEncoder.vps?.let { Base64.encode(it) })
                                MediaConfig.parse(MediaConfig(1, socket.localPort, candidate, null,
                                    performanceTiers = true, realtimeV2 = true, extendedVideo = true).json())
                                break
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                drain?.cancelAndJoin(); drain = null; display?.surface = null
                                encoder?.close(); encoder = null
                                if (config != null) throw failure
                                rejectedModes += selected.encoder
                                ladder = VideoTiers.ladder(local.copy(video = local.video.filter { it !in rejectedModes }),
                                    requireNotNull(receiver.media), request.size.first, request.size.second, request.preference)
                                if (ladder.isEmpty()) throw failure
                                selected = ladder.first(); minimum = maxOf(selected.encoder.minBitrate, selected.decoder.minBitrate)
                                maximum = minOf(selected.encoder.maxBitrate, selected.decoder.maxBitrate)
                                bitrate = selected.bitrate.coerceIn(minimum, maximum)
                                adaptation = AdaptiveVideoTier(ladder, nowUs(), tierSession)
                                AndroidLogSink.w("XCastSender", "Initial encoder unavailable; trying ${selected.encoder.mime} ${selected.encoder.width}x${selected.encoder.height}@${selected.encoder.fps}", failure)
                            }
                        }
                    }
                    val activeEncoder = requireNotNull(encoder)
                    if (audioChanged) {
                        sound?.output = null; audioJob?.cancelAndJoin(); audioJob = null; sound = null
                        if (wantedCodec != null) {
                            val capture: AudioCapture = if (wantedCodec == AudioCodec.OPUS) OpusCaptureEncoder(projection, opusFrameUs) else AudioCaptureEncoder(projection)
                            sound = capture
                            audioJob = work.launch(Dispatchers.IO) {
                                try { capture.run() }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (failure: Exception) {
                                    if (wantedCodec == AudioCodec.OPUS && local.aacLc && receiver.media?.aacLc == true) {
                                        AndroidLogSink.w("XCastSenderAudio", "Opus unavailable; replace only audio with AAC", failure)
                                        opusFailed.set(true); audioRevision.value++
                                    } else { AndroidLogSink.w("XCastSenderAudio", "Audio unavailable; continue video", failure); audioUnavailable() }
                                }
                            }
                        }
                    }
                    val (sps, pps) = withTimeout(8_000) { activeEncoder.parameters.await() }
                    val old = config
                    val video = if (!videoChanged) requireNotNull(old).video else selected.encoder.let {
                        VideoConfig(it.width, it.height, it.fps, bitrate, ssrc(old), random(), Base64.encode(sps), Base64.encode(pps), it.profile, it.level, it.mime, activeEncoder.vps?.let { bytes -> Base64.encode(bytes) })
                    }
                    val audio = if (!audioChanged) old?.audio else sound?.let {
                        AudioConfig(ssrc(old, video.ssrc), random(), Base64.encode(withTimeout(8_000) { it.parameters.await() }), requireNotNull(wantedCodec),
                            if (wantedCodec == AudioCodec.OPUS) opusFrameUs else 21_333)
                    }
                    val fec = !noFec && "shortFec" in receiver.features
                    var fecSsrc = if (fec && !videoChanged) requireNotNull(old).fecSsrc else 0L
                    if (fec && videoChanged) do { fecSsrc = ssrc(old, video.ssrc) } while (fecSsrc == audio?.ssrc || fecSsrc == old?.fecSsrc)
                    val next = MediaConfig(++generation, socket.localPort, video, audio,
                        adaptiveBitrate = "adaptiveBitrate" in receiver.features, performanceTiers = true, realtimeV2 = true, trackUpdates = true,
                        congestionFeedback = "congestionFeedback" in receiver.features, shortFec = fec, fecSsrc = fecSsrc,
                        burstTolerance = "burstTolerance" in receiver.features && "congestionFeedback" in receiver.features,
                        fecControl = fec && "fecControl" in receiver.features,
                        adaptiveTransport = "adaptiveTransport" in receiver.features && "burstTolerance" in receiver.features &&
                            "congestionFeedback" in receiver.features, extendedVideo = "extendedVideo" in receiver.features &&
                            receiver.media?.video?.any { it.mime == video.mime && it.width == video.width && it.height == video.height } == true)
                    stage("configure_transport")
                    val ready = if (old == null) client.configure(next) else client.updateTracks(next)
                    decision?.let { adaptation?.applied(it, nowUs()) }
                    val observe: (MediaLoad) -> TierRatePolicy? = { load ->
                        if (load.sampledAtUs - lastStatusUs >= 1_000_000) {
                            lastStatusUs = load.sampledAtUs
                            val label = context.getString(if (audio != null) R.string.xcast_sender_mirroring_audio else R.string.xcast_sender_mirroring, video.width, video.height)
                            state(SenderState(true, "$label · ${video.fps} fps · ${context.getString(R.string.xcast_sender_target_bitrate, load.targetBitrate / 1_000_000.0)}", audio != null))
                        }
                        adaptation?.observe(load)?.let {
                            AndroidLogSink.i("XCastRate", "tier=${ladder[it.index].tier} index=${it.index} reason=${it.reason} bitrate=${it.bitrate}")
                            tier(ProjectionService.TierTarget(request.size, request.preference, it))
                        }
                        adaptation?.ratePolicy
                    }
                    if (transport == null) {
                        socket.connect(InetSocketAddress(remote, ready.udpPort))
                        stage("media_transport")
                        val sender = MirrorMediaSender(socket, ready, originUs, sps, pps, activeEncoder::requestIdr,
                            minimum, maximum, activeEncoder::setBitrate, rebuild, observe, delayBased = !aimd, retransmission = repairMode != 0,
                            traceDirectory = context.cacheDir, setFecState = client::fecState, setTransportBudget = client::transportBudget, onFirstPresentation = onFirstPresentation)
                        transport = sender
                        client.start()
                        sending = work.launch(Dispatchers.IO) { sender.run() }
                    } else requireNotNull(transport).update(ready, sps, pps, minimum, maximum, activeEncoder::requestIdr, activeEncoder::setBitrate, observe)
                    val sender = requireNotNull(transport)
                    config = next; mode = selected.encoder; lastRebuild = request.rebuild
                    activeEncoder.output = sender::offer
                    sound?.output = if (audio != null) sender::offerAudio else null
                    if (videoChanged) activeEncoder.requestIdr()
                    val label = context.getString(if (audio != null) R.string.xcast_sender_mirroring_audio else R.string.xcast_sender_mirroring, video.width, video.height)
                    state(SenderState(true, "$label · ${video.fps} fps · ${context.getString(R.string.xcast_sender_target_bitrate, video.bitrate / 1_000_000.0)}", audio != null))
                    AndroidLogSink.i("XCastSender", "${if (old == null) "STARTED" else "TRACKS_READY"} session=${receiver.sessionId} generation=$generation videoChanged=$videoChanged audioChanged=$audioChanged audioSsrc=${audio?.ssrc} udp=${socket.localPort} ${video.width}x${video.height} fps=${video.fps}")
                }
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                encoder?.output = null; sound?.output = null
                transport?.close(); socket.close(); sending?.cancelAndJoin()
                audioJob?.cancelAndJoin(); drain?.cancelAndJoin()
                display?.surface = null; display?.release(); encoder?.close()
            }
        }
    }
    private fun ssrc(old: MediaConfig?, other: Long = 0): Long {
        var value: Long
        do { value = random() } while (value == other || value == old?.video?.ssrc || value == old?.audio?.ssrc || value == old?.fecSsrc)
        return value
    }
    private fun random(): Long { var value: Long; do { value = SecureRandom().nextInt().toLong() and 0xffff_ffffL } while (value == 0L); return value }
    private fun nowUs() = System.nanoTime() / 1000
}
