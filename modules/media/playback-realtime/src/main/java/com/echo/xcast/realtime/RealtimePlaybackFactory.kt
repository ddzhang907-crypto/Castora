package com.echo.xcast.realtime

import com.echo.xcast.realtime.session.RealtimeRenderSession
import com.echo.xcast.realtime.surface.RealtimeContentSurface
import com.echo.xcast.realtime.video.VideoContinuity

import android.content.Context
import android.os.Build
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.ui.api.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/** Main-thread composition/surface registry. Each decoder owns a separate bounded worker. */
class RealtimePlaybackFactory(
    private val samples: SampleStreamResolver,
    private val log: LogSink = LogSink.NONE,
    private val audioFocus: AudioFocusPort? = null,
    private val options: RealtimeOptions = RealtimeOptions(),
    private val trace: StartupTraceSink = StartupTraceSink.NONE,
    private val mirrorSurfaces: MirrorSurfaceAllocator = MirrorSurfaceAllocator(),
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
) : RenderFactory, SessionSurfaceFactory {
    internal val sessions = MutableStateFlow<Map<SessionId, RealtimeRenderSession>>(emptyMap())
    internal fun invalidateContent(id: SessionId) { sessions.value[id]?.contentGeneration?.incrementAndGet() }
    private val workers = AtomicInteger()
    private class Relay : PlaybackEventSink {
        var sink: PlaybackEventSink? = null
        override suspend fun send(event: PlaybackEvent) { sink?.send(event) }
    }
    private data class Prepared(val session: RealtimeRenderSession, val relay: Relay, val immediate: Boolean)
    private val prepared = mutableMapOf<SessionId, Prepared>()
    override fun supportsPreparation(hint: RenderPreparationHint) = hint.input == RenderInputKind.SAMPLES
    override fun prepare(sessionId: SessionId, hint: RenderPreparationHint): RenderPreparation {
        check(sessionId !in sessions.value)
        // An unclassified AirPlay source may become audio-only; video workers are optional until then.
        if (hint.kind == MediaKind.AUDIO || hint.kind == MediaKind.UNKNOWN && workers.get() >= 4)
            return object : RenderPreparation { override fun close() = Unit }
        val relay = Relay()
        val immediate = hint.delivery == SampleDelivery.IMMEDIATE
        val output = createVideo(sessionId, relay, immediate)
        try { output.prepareWorker() } catch (failure: Throwable) { output.close(); throw failure }
        val value = Prepared(output, relay, immediate)
        prepared[sessionId] = value
        return object : RenderPreparation {
            override val state = output.preparationState
            private var closed = false
            override fun close() {
                if (prepared.remove(sessionId, value)) { closed = true; output.close() }
            }
            override fun closeWhenReleased(released: () -> Unit) {
                close()
                if (closed) output.closeWhenReleased(released) else released()
            }
        }
    }
    override fun capabilities(media: MediaItem): RenderCapabilities? {
        val stream = media.input as? MediaInput.SampleStream ?: return null
        val video = stream.tracks.filter { it.mimeType.startsWith("video/") }.singleOrNull() ?: return null
        return RenderCapabilities(audio = stream.delivery == SampleDelivery.IMMEDIATE, mirrorSync = stream.delivery == SampleDelivery.IMMEDIATE).takeIf {
            media.kind == MediaKind.MIRROR && VideoContinuity.isSupported(video) &&
                (stream.delivery == SampleDelivery.IMMEDIATE || stream.tracks.size == 1) }
    }
    override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession {
        require(capabilities(media) != null)
        val warm = prepared.remove(sessionId)
        if (warm != null) {
            if (media.kind != MediaKind.AUDIO && warm.immediate == ((media.input as MediaInput.SampleStream).delivery == SampleDelivery.IMMEDIATE)) {
                warm.relay.sink = events
                return warm.session
            }
            warm.session.close()
        }
        return createVideo(sessionId, events, (media.input as MediaInput.SampleStream).delivery == SampleDelivery.IMMEDIATE)
    }
    private fun createVideo(sessionId: SessionId, events: PlaybackEventSink, immediate: Boolean): RealtimeRenderSession {
        check(sessionId !in sessions.value)
        if (workers.incrementAndGet() > 4) {
            workers.decrementAndGet()
            throw RenderCapacityExceeded()
        }
        // Borrowed Holder surfaces require the API 26 detached parking Surface on destruction.
        val requested = if (options.contentAdaptation) RealtimeOptions.VideoSurface.TEXTURE else options.surface
        val surface = mirrorSurfaces.acquire(requested, surfaceSupported = Build.VERSION.SDK_INT >= 26)
        log.write("XCastRealtime", "session=${sessionId.value} requestedSurface=${options.surface} " +
            "surface=${surface.surface} sdk=${Build.VERSION.SDK_INT}", null)
        val session = try { RealtimeRenderSession(sessionId, samples, events, log,
            immediate = immediate,
            audioFocus = audioFocus,
            options = options.copy(surface = surface.surface),
            trace = trace,
            diagnostics = diagnostics,
            retired = { surface.close(); workers.decrementAndGet() },
            removed = { sessions.value = sessions.value - sessionId })
        } catch (failure: Throwable) {
            surface.close(); workers.decrementAndGet(); throw failure
        }
        sessions.value = sessions.value + (sessionId to session)
        return session
    }
    override fun create(context: Context, scope: CoroutineScope): SessionSurface =
        RealtimeContentSurface(context, scope, sessions)
}
