package com.echo.xcast.realtime

import com.echo.xcast.realtime.container.ExtractedSamples
import com.echo.xcast.realtime.container.TsDemuxSession

import android.content.Context
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.ui.api.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Container backend composes the same independent hardware video and audio workers as AirPlay. */
class ContainerPlaybackFactory(
    private val containers: ContainerStreamResolver,
    private val scope: CoroutineScope,
    private val log: LogSink = LogSink.NONE,
    audioFocus: AudioFocusPort? = null,
    trace: StartupTraceSink = StartupTraceSink.NONE,
    mirrorSurfaces: MirrorSurfaceAllocator = MirrorSurfaceAllocator(),
    videoSurface: RealtimeOptions.VideoSurface = RealtimeOptions.VideoSurface.TEXTURE,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
    // Miracast uses a stable GL output; the wall enables detection only for 2–3 windows.
    contentAdaptation: Boolean = true,
    contentDetection: Boolean = true,
    private val processing: ContainerProcessing? = null,
    secureSurface: Boolean = false,
) : RenderFactory, SessionSurfaceFactory {
    private val streams = ConcurrentHashMap<MediaResourceId, ExtractedSamples>()
    private val resolver = object : SampleStreamResolver {
        override fun open(resource: MediaResourceId, trackId: Long) = (streams[resource] ?: error("Expired extracted stream")).open(trackId)
        override fun tracks(resource: MediaResourceId) = (streams[resource] ?: error("Expired extracted stream")).tracks
        override fun receivedVideoBytes(resource: MediaResourceId) = streams[resource]?.receivedVideoBytes
    }
    private val realtime = RealtimePlaybackFactory(resolver, log, audioFocus, options =
        RealtimeOptions(videoLowLatency = true, surface = videoSurface,
            audio = RealtimeOptions.AudioOutput.OBOE, prepareVideoOnFormat = true, audioCatchUp = true,
            // Protected surfaces cannot be sampled or routed through the GL content detector.
            contentAdaptation = contentAdaptation && !secureSurface,
            contentDetection = contentDetection, secureSurface = secureSurface,
            codecIdlePollMs = 3), trace = trace,
        mirrorSurfaces = mirrorSurfaces, diagnostics = diagnostics)
    private val preparations = mutableMapOf<SessionId, RenderPreparation>()
    override fun supportsPreparation(hint: RenderPreparationHint) = hint.input == RenderInputKind.CONTAINER
    override fun prepare(sessionId: SessionId, hint: RenderPreparationHint): RenderPreparation {
        val warm = realtime.prepare(sessionId, hint.copy(input = RenderInputKind.SAMPLES))
        preparations[sessionId] = warm
        return object : RenderPreparation {
            override val state = warm.state
            override fun close() { preparations.remove(sessionId, warm); warm.close() }
            override fun closeWhenReleased(released: () -> Unit) { preparations.remove(sessionId, warm); warm.closeWhenReleased(released) }
        }
    }
    override fun capabilities(media: MediaItem): RenderCapabilities? = RenderCapabilities.LIVE.copy(mirrorSync = true).takeIf {
        media.kind == MediaKind.MIRROR && (media.input as? MediaInput.ContainerStream)?.let {
            it.containerMime == "video/mp2t" && (processing?.accepts(it) ?: !it.protectedContent)
        } == true
    }
    override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession {
        require(capabilities(media) != null)
        return Session(sessionId, events, preparations.remove(sessionId))
    }
    override fun create(context: Context, scope: CoroutineScope) = realtime.create(context, scope)

    private inner class Session(private val id: SessionId, private val events: PlaybackEventSink,
        private val preparation: RenderPreparation?) : RenderSession, AudioControl {
        private var videoAdmission = VideoAdmission.NONE
        override fun setVideoAdmission(admission: VideoAdmission) { videoAdmission = admission; delegate?.setVideoAdmission(admission) }
        override val capabilities = RenderCapabilities.LIVE.copy(mirrorSync = true)
        override val timeline: TimelineControl? = null
        override val audio: AudioControl = this
        private var mode = MirrorPlaybackMode.FAST
        private var modeRevision = 0L
        override val mirrorPlayback = MirrorPlaybackControl { next, revision ->
            if (!closed && revision >= modeRevision) {
                mode = next; modeRevision = revision
                delegate?.mirrorPlayback?.setMode(next, revision)
            }
        }
        private var delegate: RenderSession? = null
        private var demux: TsDemuxSession? = null
        private var job: Job? = null
        private var closed = false // Main only, worker close is in demux
        private var resource: MediaResourceId? = null
        private var level = 100
        private var muted = true
        override fun setVolume(level: Int, muted: Boolean) {
            this.level = level; this.muted = muted; delegate?.audio?.setVolume(level, muted)
        }
        override fun load(media: MediaItem, version: Long) {
            check(!closed && job == null)
            val input = media.input as MediaInput.ContainerStream
            resource = input.resource
            val processor = processing?.open(input)
            val lease = try { containers.open(input.resource) } catch (failure: Exception) { processor?.close(); throw failure }
            val source = TsDemuxSession(lease, sourceReset = { realtime.invalidateContent(id) }, processor = processor, videoLimit = input.videoLimit) {
                log.write("XCastTsPlayback", "session=${id.value} $it", null)
            }.also { demux = it }
            check(streams.putIfAbsent(input.resource, source.samples) == null)
            job = scope.launch {
                try {
                    coroutineScope {
                        val extraction = launch(Dispatchers.IO) { source.run() }
                        try {
                            // A slow source may still be negotiating PLAY. The shared startup
                            // deadline owns silence; the format guard starts on actual TS data.
                            source.firstDataAtMs.await()
                            val tracks = withTimeout(15_000) {
                                source.samples.tracks.first { values -> values.any { it.mimeType in listOf("video/avc", "video/hevc") } }
                            }
                            ensureActive()
                            val elementary = media.copy(input = MediaInput.SampleStream(input.resource, tracks, SampleDelivery.IMMEDIATE,
                                timebase = SampleTimebase.COMMON_SOURCE, audioBuffering = AudioBuffering.BURST_TOLERANT))
                            val renderer = realtime.create(id, elementary, events).also { delegate = it }
                            renderer.setVideoAdmission(videoAdmission)
                            renderer.audio?.setVolume(level, muted)
                            renderer.load(elementary, version)
                            renderer.mirrorPlayback?.setMode(mode, modeRevision)
                            extraction.join()
                            if (!closed) error("Miracast container stream closed")
                        } finally { source.close() }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    log.write("XCastTsPlayback", "session=${id.value} container failed", failure)
                    if (!closed) events.send(PlaybackEvent.Failed(version, failure.message ?: "TS demux failed"))
                } finally { source.close() }
            }
        }
        override fun stop(version: Long) = close()
        override fun close() {
            if (closed) return
            closed = true
            resource?.let { streams.remove(it) }
            demux?.close(); job?.cancel(); delegate?.close(); preparation?.close()
        }
        override fun closeWhenReleased(released: () -> Unit) {
            close()
            val remaining = AtomicInteger(2)
            val done = { if (remaining.decrementAndGet() == 0) released() }
            delegate?.closeWhenReleased(done) ?: preparation?.closeWhenReleased(done) ?: done()
            job?.invokeOnCompletion { done() } ?: done()
        }
    }
}
