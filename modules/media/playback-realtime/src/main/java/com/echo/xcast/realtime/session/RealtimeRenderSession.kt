package com.echo.xcast.realtime.session

import com.echo.xcast.realtime.RealtimeOptions
import com.echo.xcast.realtime.diagnostics.LatencyWindow
import com.echo.xcast.realtime.diagnostics.VideoDiagnosticLease
import com.echo.xcast.realtime.diagnostics.VideoLatencyTrace
import com.echo.xcast.realtime.diagnostics.VideoStartupDiagnostics
import com.echo.xcast.realtime.surface.CodecSurfaceBinding
import com.echo.xcast.realtime.surface.VideoTarget
import com.echo.xcast.realtime.sync.BoundedAvClock
import com.echo.xcast.realtime.sync.MirrorAvSync
import com.echo.xcast.realtime.video.BoundedVideoOutput
import com.echo.xcast.realtime.video.VideoContinuity
import com.echo.xcast.realtime.video.VideoSchedule
import com.echo.xcast.realtime.video.VideoStartupLease

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaCodecInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSeverity
import com.echo.xcast.common.record
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.HardwareVideoDecoders
import com.echo.xcast.common.android.HardwareVideoUnavailable
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow

/** Single codec thread, one sample buffer. Opt-in A/V correction owns at most four decoded indices.
 * close revokes presentation immediately; worker finally releases codec/lease/Surface in order.
 */
internal class RealtimeRenderSession(
    private val id: SessionId,
    private val samples: SampleStreamResolver,
    private val events: PlaybackEventSink,
    private val log: LogSink,
    private val immediate: Boolean,
    private val audioFocus: AudioFocusPort?,
    private val options: RealtimeOptions,
    private val trace: StartupTraceSink = StartupTraceSink.NONE,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
    private val retired: () -> Unit,
    private val removed: () -> Unit,
) : RenderSession {
    @Volatile private var videoAdmission = VideoAdmission.NONE
    override fun setVideoAdmission(admission: VideoAdmission) { videoAdmission = admission }
    override val capabilities = RenderCapabilities(audio = immediate, mirrorSync = immediate)
    private val mirrorSync = MirrorAvSync()
    override val mirrorPlayback: MirrorPlaybackControl? get() = mirrorSync.takeIf { immediate }
    override val timeline: TimelineControl? = null
    private var prepareVideoOnFormat = options.prepareVideoOnFormat
    private val latencyDiagnostics = runCatching { Log.isLoggable("XCastLatency", Log.DEBUG) }.getOrDefault(false)
    private val avClock = BoundedAvClock()
    private val sound = if (immediate) RealtimeAudioSession(id, samples, events, audioFocus, log, options = options, avClock = avClock, mirrorSync = mirrorSync, diagnostics = diagnostics) else null
    override val audio: AudioControl? = sound
    val dimensions = MutableStateFlow(0 to 0)
    @Volatile private var adaptationFailed = false
    val contentAdaptation get() = options.contentAdaptation && !adaptationFailed
    fun disableContentAdaptation() { adaptationFailed = true }
    val contentDetection get() = options.contentDetection
    val contentGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var glPresentedTarget: VideoTarget? = null
    private var glEpochStartedNs = System.nanoTime()
    @Synchronized private fun resetGlObservation() {
        glEpochStartedNs = System.nanoTime()
        glPresentedTarget = null
        submittedTarget = null
    }
    @Synchronized fun glSubmitted(target: VideoTarget, frameTimestampNs: Long) {
        // The decoder is the only OES producer. Its local release timestamp proves the
        // epoch without racing the video worker's bookkeeping after releaseOutputBuffer.
        if (frameTimestampNs in glEpochStartedNs..System.nanoTime() && isCurrent(target)) {
            glPresentedTarget = target
            reportFirstOutput(System.nanoTime() / 1_000_000, OutputObservation.GL_OUTPUT)
        }
    }
    private var diagnosticResource: MediaResourceId? = null
    @Volatile private var diagnosticTracks = emptyList<MediaTrack>()
    @Volatile private var diagnosticVideo: MediaTrack? = null
    @Volatile private var diagnosticEpoch = 0L
    @Volatile private var diagnosticFrames = 0L
    private val diagnosticHandle = diagnostics.playback(id) {
        if (closed || activeVersion == 0L) null else {
            val video = diagnosticVideo
            val size = dimensions.value
            PlaybackDiagnosticSample(activeVersion, MediaKind.MIRROR, diagnosticResource,
                DiagnosticFormat(size.first, size.second, video?.mimeType,
                    diagnosticTracks.firstOrNull { it.mimeType.startsWith("audio/") }?.mimeType, audioKnown = true),
                diagnosticEpoch, diagnosticFrames, diagnosticResource?.let(samples::receivedVideoBytes))
        }
    }
    val videoSurface get() = options.surface
    val secureSurface get() = options.secureSurface
    private val surfaceBinding = CodecSurfaceBinding(immediate)
    fun revokeSurface(target: VideoTarget) = surfaceBinding.revoke(target)
    private var desired: VideoTarget? = null
    private var job: Job? = null
    private var preparedThread: HandlerThread? = null
    private val preparedHandler = CompletableDeferred<Handler>()
    val preparationState = MutableStateFlow(PreparationState.PREPARING)
    private val workerRetirement = CompletableDeferred<Unit>()
    private var workerScope: CoroutineScope? = null
    @Volatile private var activeVersion = 0L
    private var loadedAtMs = 0L
    @Volatile private var submittedTarget: VideoTarget? = null
    private val firstOutput = java.util.concurrent.atomic.AtomicBoolean()
    private val firstTexture = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var videoDiagnostics: VideoStartupDiagnostics? = null
    fun textureUpdated(target: VideoTarget) {
        if (submittedTarget === target && isCurrent(target)) {
            val now = System.nanoTime() / 1_000_000
            if (prepareVideoOnFormat && firstTexture.compareAndSet(false, true))
                log.write(TAG, "session=${id.value} startup stage=first_texture atMs=$now", null)
            reportFirstOutput(now, OutputObservation.TEXTURE)
        }
    }
    private fun reportFirstOutput(renderedAtMs: Long, observation: OutputObservation) {
        if (closed || activeVersion == 0L || !firstOutput.compareAndSet(false, true)) return
        val observedAtMs = System.nanoTime() / 1_000_000
        // Some older codecs report zero, a different clock, or a future render time.
        // The real, current-surface callback is still evidence of output. Use its
        // receipt time when the driver timestamp is invalid, not a fabricated display time.
        val occurredAtMs = if (renderedAtMs in loadedAtMs..observedAtMs) renderedAtMs else {
            log.write(TAG, "session=${id.value} first output timestamp fallback observation=$observation " +
                "reportedMs=$renderedAtMs observedMs=$observedAtMs loadedMs=$loadedAtMs", null)
            observedAtMs
        }
        videoDiagnostics?.output(observation.name, occurredAtMs)
        val event = PlaybackEvent.FirstOutput(activeVersion, OutputKind.VIDEO, occurredAtMs,
            observedAtMs, observation)
        workerScope?.launch { if (!closed) events.send(event) }
    }
    fun prepareWorker() {
        check(!closed)
        if (preparedThread != null) return
        val queued = System.nanoTime() / 1_000_000
        val thread = object : HandlerThread("XCastVideo-${id.value.take(8)}",
            if (immediate && options.videoLowLatency) android.os.Process.THREAD_PRIORITY_DISPLAY
            else android.os.Process.THREAD_PRIORITY_DEFAULT) {
            override fun onLooperPrepared() {
                trace.span(StartupSpan(this@RealtimeRenderSession.id, "video_worker_ready", queued, queued, System.nanoTime() / 1_000_000))
                preparedHandler.complete(Handler(android.os.Looper.myLooper()!!))
                if (closed) quitSafely() else preparationState.value = PreparationState.READY
            }
            override fun run() {
                try { super.run() }
                finally {
                    if (!preparedHandler.isCompleted) {
                        preparedHandler.completeExceptionally(IllegalStateException("Video worker failed to start"))
                        preparationState.value = PreparationState.FAILED
                    }
                    retired(); workerRetirement.complete(Unit)
                }
            }
        }.apply { start() }
        preparedThread = thread
    }
    @Volatile private var closed = false
    @Synchronized fun attach(target: VideoTarget) {
        if (closed || desired === target) return
        desired?.release(); desired = target.retain()
    }
    @Synchronized fun detach(target: VideoTarget) {
        if (desired !== target) return
        desired = null; target.release()
    }
    @Synchronized private fun acquireTarget() = desired?.takeUnless { it.destroyed }?.retain()
    @Synchronized private fun isCurrent(target: VideoTarget?) = target != null && desired === target && !target.destroyed
    @Synchronized override fun close() {
        if (closed) return
        closed = true; desired?.release(); desired = null
        diagnosticHandle.close()
        preparationState.value = PreparationState.CLOSED
        sound?.close()
        removed()
        if (job == null) {
            if (preparedThread == null) { retired(); workerRetirement.complete(Unit) }
            else preparedHandler.invokeOnCompletion { preparedThread?.quitSafely() }
        } else job?.cancel()
    }
    override fun closeWhenReleased(released: () -> Unit) {
        close()
        val pending = java.util.concurrent.atomic.AtomicInteger(if (sound == null) 1 else 2)
        val done = { if (pending.decrementAndGet() == 0) released() }
        sound?.closeWhenReleased(done)
        workerRetirement.invokeOnCompletion { done() }
    }
    override fun stop(version: Long) = close()

    override fun load(media: MediaItem, version: Long) {
        check(!closed && job == null)
        val input = media.input as MediaInput.SampleStream
        diagnosticResource = input.resource
        diagnosticTracks = input.tracks
        diagnosticVideo = input.tracks.firstOrNull { it.mimeType.startsWith("video/") }
        prepareVideoOnFormat = options.prepareVideoOnFormat || input.prepareVideoOnFormat
        loadedAtMs = System.nanoTime() / 1_000_000
        activeVersion = version
        mirrorSync.configure(input.timebase == SampleTimebase.COMMON_SOURCE)
        sound?.load(input, version)
        prepareWorker()
        val thread = requireNotNull(preparedThread)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch { samples.tracks(input.resource).collect { diagnosticTracks = it } }
        job = scope.launch {
            val handler = preparedHandler.await()
            withContext(handler.asCoroutineDispatcher()) {
                VideoWorker(input, version, handler).run()
            }
        }
        // Also runs when close cancels the coroutine before its first dispatch.
        job?.invokeOnCompletion { scope.cancel(); preparedHandler.invokeOnCompletion { thread.quitSafely() } }
    }
    private data class VideoSourceTiming(val valid: Boolean, val receivedUs: Long, val submittedUs: Long)

    // Worker-owned fields avoid spilling every codec/clock local at every suspension.
    // Keep cancellation/finally small enough for Android's interpreter as well as JIT.
    private inner class VideoWorker(
        private val input: MediaInput.SampleStream,
        private val version: Long,
        private val handler: Handler,
    ) {
        private var lease: SampleStreamLease? = null
        private var target: VideoTarget? = null
        private var codec: MediaCodec? = null
        private var codecHasOutput = false
        private var codecHasSample = false
        private var codecConfigToQueue: List<CodecConfig> = emptyList()
        private var codecGeneration = 0L
        private var rendered = false
        private var reported = false
        private var track: MediaTrack? = null
        private var streamEpoch = 0L
        private var decodedStartupEpoch = 0L
        private var pending: SampleInfo? = null
        private var output = -1
        private var outputPts = 0L
        private val sourcePts = linkedMapOf<Long, VideoSourceTiming>()
        private var syncReportAtUs = 0L
        private var lastSyncState: MirrorPlaybackState? = null
        private val scheduled = BoundedVideoOutput()
        private val avSkew = LatencyWindow()
        private var avScheduledFrames = 0L
        private var pumpSteps = 0
        private val latency = VideoLatencyTrace()
        private val outputInfo = MediaCodec.BufferInfo()
        private val continuity = VideoContinuity()
        private val pool = SampleBufferPool(VideoContinuity.MAX_SAMPLE_BYTES, 1)
        private var submitted = 0L
        private var outputs = 0L
        private var dropped = 0L
        private var debugReportAt = 0L
        private var renderedReportAt = 0L
        private var maxInputAge = 0L
        private var receivedData = false
        private var playbackReportAt = 0L
        private var decoderReady = false
        private fun releaseScheduled(frame: BoundedVideoOutput.Frame, requested: Boolean) {
            val decoder = requireNotNull(codec)
            val now = System.nanoTime() / 1000
            val render = surfaceBinding.render(decoder, frame.index, target, requested && isCurrent(target))
            if (render) {
                outputs++; submittedTarget = target
                mirrorSync.presented(frame.ptsUs, now)
                avClock.skewUs(frame.ptsUs, now)?.let { avSkew.add(kotlin.math.abs(it)) }
            } else dropped++
            latency.release(frame.ptsUs, now, render)
        }
        private suspend fun outputReady() {
            if (!decoderReady) {
                decoderReady = true
                events.send(PlaybackEvent.StartupProgress(version, StartupMilestone.DECODER_READY, System.nanoTime() / 1_000_000))
            }
        }
        private fun resetCodec() {
            pending?.let { videoDiagnostics?.idr("discarded_pending", it, codecGeneration) }
            resetGlObservation()
            codecGeneration++; rendered = false; reported = false
            output = -1; pending = null
            scheduled.clear(); sourcePts.clear(); mirrorSync.clear()
            val old = codec; codec = null
            if (old != null) videoDiagnostics?.codec("RELEASING")
            codecHasOutput = false; codecConfigToQueue = emptyList()
            codecHasSample = false
            decodedStartupEpoch = 0
            surfaceBinding.release(old)
            if (old != null) videoDiagnostics?.codec("RELEASED")
            latency.reset()
            continuity.reset()
        }
        private fun listenForFrames(decoder: MediaCodec, surface: VideoTarget?) {
            diagnosticEpoch++; diagnosticFrames = 0
            val generation = codecGeneration
            decoder.setOnFrameRenderedListener({ _, pts, nanoTime ->
                if (!closed && surface != null && generation == codecGeneration && isCurrent(surface)) {
                    val currentFrame = latency.rendered(pts, nanoTime / 1000, System.nanoTime() / 1000)
                    if (currentFrame) diagnosticFrames++
                    // Some drivers deliver an old surface callback after flush through the
                    // replacement listener. Container recovery requires a frame submitted
                    // and released in this epoch, not that delayed pre-loss callback.
                    if (!surface.gl && (!prepareVideoOnFormat || currentFrame)) {
                        rendered = true
                        reportFirstOutput(nanoTime / 1_000_000, OutputObservation.CODEC)
                    }
                }
            }, handler)
        }
        private fun createCodec(format: MediaTrack, surface: VideoTarget?): MediaCodec {
            videoAdmission.admit(VideoResourceDemand(format.mimeType, format.width, format.height, format.frameRate))
            if (format.frameRate > 0 && !HardwareVideoDecoders.supportsMode(format.mimeType, format.width, format.height, format.frameRate))
                throw HardwareVideoUnavailable("Unsupported hardware video rate ${format.mimeType} ${format.width}x${format.height}@${format.frameRate}")
            diagnosticVideo = format
            val config = MediaFormat.createVideoFormat(format.mimeType, format.width, format.height).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, VideoContinuity.MAX_SAMPLE_BYTES)
                format.codecSpecificData.forEachIndexed { index, csd ->
                    setByteBuffer("csd-$index", ByteBuffer.wrap(csd.copyBytes()))
                }
            }
            val candidate = trace.measure(id, "codec_select") {
                HardwareVideoDecoders.findForVideo(format.mimeType, format.width, format.height)
            }
                ?: throw HardwareVideoUnavailable("No hardware ${format.mimeType} candidate for ${format.width}x${format.height}")
            val name = candidate.name
            val lowLatency = immediate && Build.VERSION.SDK_INT >= 30 && candidate.getCapabilitiesForType(format.mimeType)
                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            if (lowLatency) config.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            if (immediate && options.videoLowLatency) config.setInteger(MediaFormat.KEY_PRIORITY, 0)
            videoDiagnostics?.codec("CREATING")
            val next = trace.measure(id, "codec_create") { MediaCodec.createByCodecName(name) }
            try {
                videoDiagnostics?.codec("CONFIGURING")
                trace.measure(id, "codec_configure") { surfaceBinding.configure(next, config, surface) }
                listenForFrames(next, surface)
                videoDiagnostics?.codec("STARTING")
                trace.measure(id, "codec_start") { next.start() }
                videoDiagnostics?.codec("STARTED")
                log.write(TAG, "session=${id.value} codec=$name hardware=true software=false hardwareCheck=${if (Build.VERSION.SDK_INT >= 29) "platform-flags" else "codec-name"} immediate=$immediate lowLatency=$lowLatency priority=${if (options.videoLowLatency) 0 else -1} surface=${options.surface} hidden=${surface == null} renderTimestamp=${if (immediate) "NOW" else "PTS"} format=${format.formatGeneration} ${format.width}x${format.height}", null)
                return next
            } catch (failure: Exception) { videoDiagnostics?.codec("FAILED"); surfaceBinding.release(next); throw failure }
        }
        private fun createOrFallback(format: MediaTrack, surface: VideoTarget?): MediaCodec? {
            return try { createCodec(format, surface) } catch (failure: Exception) {
                if (surface == null || !surface.gl) throw failure
                // A GL target is optional. Keep this stream/audio alive while the view
                // replaces a driver-incompatible target with its original direct surface.
                disableContentAdaptation()
                detach(surface)
                resetCodec()
                target?.release(); target = null
                (lease as? VideoStartupLease)?.requestVideoKeyFrame()
                surface.switchFailed?.invoke(failure)
                null
            }
        }
        suspend fun run() {
            workerScope = CoroutineScope(currentCoroutineContext())
            try {
                val activeLease = samples.open(input.resource, input.tracks.single { it.mimeType.startsWith("video/") }.id)
                lease = activeLease
                videoDiagnostics = (lease as? VideoDiagnosticLease)?.videoDiagnostics
                val startupLease = lease as? VideoStartupLease
                requireNotNull(pool.acquire()).use { borrowed ->
                    val buffer = borrowed.buffer
                    events.send(PlaybackEvent.Ready(version, null, false))
                    while (currentCoroutineContext().isActive && !closed) {
                        activeLease.setOutputDelayBudgetUs(mirrorSync.outputDelayBudgetUs())
                        var progress = false
                        val next = acquireTarget()
                        if (next != null && target !== next) {
                            // Keep decoding while unbound, dropping outputs. Rebinding can switch
                            // Surface without discarding H.264 reference pictures or waiting for
                            // an IDR that a static iPhone screen might never send again.
                            try {
                                if (target != null && target?.gl != next.gl) {
                                    // Direct and GL queues may require incompatible native buffer
                                    // flags/counts, even for two SurfaceTextures on older TVs.
                                    // Rebuild before setOutputSurface can leave a rejected queue
                                    // connected. This transition cost does not affect steady frames.
                                    resetCodec()
                                    startupLease?.requestVideoKeyFrame()
                                } else codec?.let { active ->
                                    scheduled.discard(::releaseScheduled)
                                    surfaceBinding.switch(active, next)
                                    resetGlObservation()
                                    codecGeneration++; rendered = false; reported = false
                                    listenForFrames(active, next)
                                }
                            } catch (failure: Exception) {
                                // The codec may already refer to next when listener setup fails.
                                // Release it before returning the acquired Surface reference.
                                resetCodec()
                                if (!next.gl && target?.gl != true) {
                                    next.release(); throw failure
                                }
                                // Switching back may be rejected by an old driver. Recreate only
                                // this video codec on the direct target; the audio worker stays alive.
                                log.write(TAG, "Output usage switch requires video-only codec recovery gl=${next.gl}", failure)
                                startupLease?.requestVideoKeyFrame()
                            }
                            target?.release(); target = next
                            log.write(TAG, "session=${id.value} surface bound", null)
                            events.send(PlaybackEvent.StartupProgress(version, StartupMilestone.SURFACE_READY, System.nanoTime() / 1_000_000))
                            events.send(PlaybackEvent.Status(version, PlaybackState.BUFFERING, 0, null, false))
                        } else next?.release()
                        // Hidden mirrors keep decoding. Retain only the newest decoded picture,
                        // so approval can reveal a static screen without another sender IDR.
                        if (target?.gl == true && glPresentedTarget === target) rendered = true
                        if (rendered && !reported) {
                            reported = true
                            events.send(PlaybackEvent.Presented(version))
                            events.send(PlaybackEvent.Status(version, PlaybackState.PLAYING, 0, null, false))
                            val now = System.nanoTime() / 1000
                            if (!prepareVideoOnFormat || now >= renderedReportAt) {
                                log.write(TAG, "session=${id.value} first frame rendered generation=$codecGeneration", null)
                                renderedReportAt = now + 30_000_000
                            }
                        }
                        val decoder = codec
                        if (decoder != null) {
                            scheduled.drain(System.nanoTime() / 1000,
                                force = !isCurrent(target) || mirrorSync.videoDelayUs(System.nanoTime() / 1000) == 0L,
                                release = ::releaseScheduled)
                            if (immediate) {
                                // Drop decoded pictures only. Encoded H.264 reference frames still
                                // reach the decoder in order. Bound draining so close can run.
                                for (attempt in 0 until 16) {
                                    val latest = decoder.dequeueOutputBuffer(outputInfo, 0)
                                    if (latest >= 0) {
                                        if (decodedStartupEpoch != streamEpoch) {
                                            startupLease?.videoFrameDecoded(streamEpoch)
                                            activeLease.reportPlayback(SamplePlaybackFeedback(streamEpoch, requireNotNull(track).formatGeneration, true))
                                            decodedStartupEpoch = streamEpoch
                                            // Recovery evidence must not wait for the next 500ms statistics tick.
                                            playbackReportAt = 0
                                        }
                                        videoDiagnostics?.decoded(outputInfo.presentationTimeUs)
                                        codecHasOutput = true
                                        outputReady()
                                        if (output >= 0) {
                                            surfaceBinding.render(decoder, output, target, false)
                                            latency.release(outputPts, System.nanoTime() / 1000, false); dropped++
                                        }
                                        output = latest; outputPts = outputInfo.presentationTimeUs
                                        latency.output(outputPts, System.nanoTime() / 1000); progress = true
                                    } else if (latest == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                        codecHasOutput = true
                                        val f = decoder.outputFormat
                                        dimensions.value = visibleDimensions(f)
                                        progress = true
                                    } else break
                                }
                            }
                            // The immediate path already drained the codec, including format
                            // changes. Do not repeat the same empty nonblocking query here.
                            if (!immediate && output < 0) {
                                output = decoder.dequeueOutputBuffer(outputInfo, 0)
                                if (output >= 0) {
                                    if (decodedStartupEpoch != streamEpoch) {
                                        startupLease?.videoFrameDecoded(streamEpoch)
                                        activeLease.reportPlayback(SamplePlaybackFeedback(streamEpoch, requireNotNull(track).formatGeneration, true))
                                        decodedStartupEpoch = streamEpoch
                                        playbackReportAt = 0
                                    }
                                    videoDiagnostics?.decoded(outputInfo.presentationTimeUs)
                                    codecHasOutput = true
                                    outputReady()
                                    outputPts = outputInfo.presentationTimeUs
                                    latency.output(outputPts, System.nanoTime() / 1000)
                                }
                                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                    codecHasOutput = true
                                    val f = decoder.outputFormat
                                    dimensions.value = visibleDimensions(f)
                                }
                            }
                            if (output >= 0 && (!immediate || isCurrent(target))) {
                                val decision = if (immediate) VideoSchedule.Decision.RENDER
                                    else VideoSchedule.decide(outputPts, System.nanoTime() / 1000)
                                if (decision != VideoSchedule.Decision.WAIT) {
                                    val releaseAt = System.nanoTime() / 1000
                                    val stamp = sourcePts.remove(outputPts)
                                    mirrorSync.videoReady(outputPts.takeIf { stamp?.valid == true }, stamp?.receivedUs ?: 0,
                                        releaseAt - (stamp?.submittedUs ?: releaseAt), releaseAt)
                                    val correction = mirrorSync.videoWaitUs(outputPts, releaseAt).coerceAtMost(40_000)
                                    if (correction > 0 && immediate) {
                                        if (correction > 0) avScheduledFrames++
                                        scheduled.offer(output, outputPts, releaseAt, correction, ::releaseScheduled)
                                        scheduled.drain(releaseAt, release = ::releaseScheduled)
                                    } else {
                                        val render = surfaceBinding.render(decoder, output, target,
                                            decision == VideoSchedule.Decision.RENDER && isCurrent(target))
                                        latency.release(outputPts, releaseAt, render)
                                        if (render) { outputs++; submittedTarget = target; mirrorSync.presented(outputPts, releaseAt) } else dropped++
                                    }
                                    output = -1
                                    progress = true
                                }
                            }
                        }
                        if (pending == null) {
                            when (val result = activeLease.read(buffer, if (codec == null) 20 else 0)) {
                                is SampleReadResult.FormatChanged -> {
                                    progress = true
                                    // A new format can reuse epoch 1; previous-format decode evidence is invalid.
                                    decodedStartupEpoch = 0
                                    val formatChanged = track != result.track
                                    if (formatChanged) contentGeneration.incrementAndGet()
                                    val active = codec
                                    if (immediate && active != null && track == result.track) {
                                        videoDiagnostics?.codec("FLUSHING")
                                        active.flush()
                                    scheduled.clear(); sourcePts.clear(); mirrorSync.clear()
                                        codecHasSample = false
                                        videoDiagnostics?.codec("STARTED_AFTER_FLUSH")
                                        // Re-submit configuration after every stream reset. Some TV
                                        // AVC decoders discard parameter sets on flush even after
                                        // producing output; the next IDR alone then cannot recover.
                                        codecConfigToQueue = result.track.codecSpecificData
                                        resetGlObservation()
                                        codecGeneration++; rendered = false; reported = false
                                        output = -1; pending = null; latency.reset(); continuity.reset()
                                        listenForFrames(active, target)
                                    } else resetCodec()
                                    continuity.format(result.track, result.streamEpoch)
                                    streamEpoch = result.streamEpoch
                                    track = result.track
                                    events.send(PlaybackEvent.StartupProgress(version, StartupMilestone.FORMAT_READY, System.nanoTime() / 1_000_000))
                                    if (!prepareVideoOnFormat || formatChanged) {
                                        val config = result.track.codecSpecificData.firstOrNull()?.copyBytes()
                                        log.write(TAG, "session=${id.value} stream=${result.streamEpoch} format=${result.track.formatGeneration} " +
                                            "${result.track.width}x${result.track.height} profile=${config?.getOrNull(5)?.toInt()?.and(255)}", null)
                                    }
                                    dimensions.value = result.track.width to result.track.height
                                    events.send(PlaybackEvent.Status(version, PlaybackState.BUFFERING, 0, null, false))
                                }
                                is SampleReadResult.Sample -> {
                                    progress = true
                                    val info = result.info
                                    if (info.receivedTimeUs > 0) maxInputAge = maxOf(maxInputAge, System.nanoTime() / 1000 - info.receivedTimeUs)
                                    // A format/epoch boundary already reset the decoder. Its first
                                    // IDR must not destroy the instance just prepared from CSD.
                                    if (info.discontinuity && codecHasSample) resetCodec()
                                    if (continuity.accept(info)) {
                                        check(info.size == buffer.remaining() && info.size in 1..VideoContinuity.MAX_SAMPLE_BYTES)
                                        if (!receivedData) {
                                            receivedData = true
                                            events.send(PlaybackEvent.StartupProgress(version, StartupMilestone.FIRST_DATA, System.nanoTime() / 1_000_000))
                                        }
                                        pending = info
                                    } else {
                                        videoDiagnostics?.idr("rejected_continuity", info, codecGeneration)
                                        dropped++
                                    }
                                }
                                SampleReadResult.Timeout -> Unit
                                SampleReadResult.EndOfStream -> {
                                    if (codec != null) {
                                        resetCodec()
                                        events.send(PlaybackEvent.Status(version, PlaybackState.BUFFERING, 0, null, false))
                                    }
                                    delay(20) // Native lease can resume after partial TEARDOWN + SETUP.
                                }
                                SampleReadResult.Closed -> break
                                is SampleReadResult.BufferTooSmall -> error("H.264 access unit exceeds bound: ${result.requiredSize}")
                                is SampleReadResult.Error -> error("Sample read failed: ${result.code}")
                            }
                        }
                        if (prepareVideoOnFormat && codec == null && track != null &&
                            (target != null || Build.VERSION.SDK_INT >= 26)) {
                            // A cold decoder can take longer than the 100ms container queue bound.
                            // Pay that cost while waiting for IDR, so it cannot repeatedly expire
                            // the reference frames immediately following each recovery IDR.
                            codec = createOrFallback(requireNotNull(track), target)
                            if (codec == null) { delay(5); continue }
                        }
                        if (codecConfigToQueue.isNotEmpty()) {
                            val active = requireNotNull(codec)
                            val index = active.dequeueInputBuffer(0)
                            if (index >= 0) {
                                val config = codecConfigToQueue.map { it.copyBytes() }
                                val size = config.sumOf { it.size }
                                val destination = requireNotNull(active.getInputBuffer(index)).apply { clear() }
                                check(destination.remaining() >= size) { "Decoder configuration buffer too small: $size" }
                                // AVC permits concatenated Annex B SPS/PPS in one codec-config buffer.
                                config.forEach { destination.put(it) }
                                active.queueInputBuffer(index, 0, size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                                codecConfigToQueue = emptyList()
                                log.write(TAG, "session=${id.value} codec configuration resubmitted bytes=$size generation=$codecGeneration", null)
                                progress = true
                            }
                        }
                        pending?.let { info ->
                            if (codecConfigToQueue.isNotEmpty()) return@let
                            if (target == null && Build.VERSION.SDK_INT < 26) { delay(5); return@let }
                            val active = codec ?: createOrFallback(requireNotNull(track), target)?.also { codec = it }
                                ?: return@let
                            val nowUs = System.nanoTime() / 1000
                            // Long waits happen before acquiring a decoder buffer; never retain
                            // scarce output indices for the full 200ms synchronization budget.
                            val predecodeWait = if (info.presentationTimeValid) (mirrorSync.videoWaitUs(info.presentationTimeUs, nowUs) - 40_000).coerceAtLeast(0) else 0L
                            if (predecodeWait > 0) return@let
                            val index = active.dequeueInputBuffer(0)
                            if (index >= 0) {
                                val destination = requireNotNull(active.getInputBuffer(index)).apply { clear() }
                                check(destination.remaining() >= info.size) { "Decoder input buffer too small: ${info.size}" }
                                destination.put(buffer)
                                val pts = if (info.presentationTimeValid) info.presentationTimeUs else info.receivedTimeUs
                                sourcePts[pts] = VideoSourceTiming(info.presentationTimeValid, info.receivedTimeUs, nowUs)
                                while (sourcePts.size > 64) sourcePts.remove(sourcePts.keys.first())
                                latency.submit(pts, info.receivedTimeUs, System.nanoTime() / 1000, info.keyFrame)
                                active.queueInputBuffer(index, 0, info.size, pts, 0)
                                codecHasSample = true
                                if (info.keyFrame) videoDiagnostics?.idr("submitted", info, codecGeneration)
                                startupLease?.videoSampleSubmitted(info)
                                submitted++; pending = null
                                progress = true
                            }
                        }
                        val now = System.nanoTime() / 1000
                        if (now >= syncReportAtUs) {
                            val state = mirrorSync.snapshot(now)
                            if (state != lastSyncState) {
                                lastSyncState = state
                                events.send(PlaybackEvent.MirrorPlaybackChanged(version, state))
                                log.write(TAG, "session=${id.value} mirrorMode=$state", null)
                            }
                            syncReportAtUs = now + 100_000
                        }
                        if (immediate && track != null && now >= playbackReportAt) {
                            activeLease.reportPlayback(SamplePlaybackFeedback(streamEpoch, requireNotNull(track).formatGeneration,
                                decodedStartupEpoch == streamEpoch, SamplePlaybackStatistics(now, latency.decodedFrames,
                                    latency.presentedFrames, maxOf(latency.decodeQueueAgeUs(now),
                                        pending?.let { (now - it.receivedTimeUs).coerceAtLeast(0) } ?: 0))))
                            playbackReportAt = now + 500_000
                        }
                        if (((diagnostics.enabled || latencyDiagnostics) && now >= debugReportAt) && codec != null) {
                            log.write(TAG, "session=${id.value} resource=${input.resource} track=${track?.id} streamEpoch=$streamEpoch window=rolling512 surface=${options.surface} renderObservation=codec_callback format=${track?.width}x${track?.height} submitted=$submitted output=$outputs dropped=$dropped firstOutput=${firstOutput.get()} generation=$codecGeneration maxInputAgeUs=$maxInputAge ${latency.summary()} " +
                                "boundedAv=${input.boundedAvSync} avScheduledFrames=$avScheduledFrames estimatedAvAbsUs[${avSkew.summary()}]", null)
                            maxInputAge = 0
                            debugReportAt = now + 2_000_000
                        }
                        if (!immediate) delay(3)
                        else if (!progress) { pumpSteps = 0; delay(options.codecIdlePollMs) }
                        else if (!options.videoLowLatency || ++pumpSteps >= 8) { pumpSteps = 0; yield() }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                log.record(LogSeverity.ERROR, TAG, "event=playback_failed stage=decode session=${id.value}", failure)
                if (!closed) events.send(PlaybackEvent.Failed(version, failure.message ?: "Realtime decoder failed",
                    if (failure is HardwareVideoUnavailable) CastError.UNSUPPORTED_MEDIA else CastError.PLAYBACK_FAILED))
            } finally {
                resetCodec(); lease?.close(); pool.close(); target?.release(); surfaceBinding.close()
                log.write(TAG, "session=${id.value} released submitted=$submitted output=$outputs dropped=$dropped", null)
            }
        }
    }
    companion object { const val TAG = "XCastRealtime" }
}

private fun visibleDimensions(format: MediaFormat): Pair<Int, Int> {
    fun extent(size: String, low: String, high: String): Int =
        if (format.containsKey(low) && format.containsKey(high)) format.getInteger(high) - format.getInteger(low) + 1
        else format.getInteger(size)
    return extent("width", "crop-left", "crop-right") to extent("height", "crop-top", "crop-bottom")
}
