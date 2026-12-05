package com.echo.xcast.webrtc

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.echo.xcast.api.*
import com.echo.xcast.common.android.HardwareVideoDecoders
import com.echo.xcast.ui.api.*
import com.echo.xcast.webcast.api.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class WebRtcPlaybackFactory(private val context: Context, private val scope: CoroutineScope,
    private val streams: WebcastResolver, private val focus: AudioFocusPort) : RenderFactory, SessionSurfaceFactory {
    private val sessions = MutableStateFlow<Map<SessionId, WebRtcSession>>(emptyMap())
    fun available() = HardwareVideoDecoders.supportsMode("video/avc", 1280, 720, 30)
    override fun supportsPreparation(hint: RenderPreparationHint) = hint.input == RenderInputKind.MANAGED && hint.backendKey == WEBCAST_BACKEND
    override fun prepare(sessionId: SessionId, hint: RenderPreparationHint) = object : RenderPreparation { override fun close() = Unit }
    override fun capabilities(media: MediaItem): RenderCapabilities? = RenderCapabilities.LIVE.copy(mirrorSync = true).takeIf {
        media.kind == MediaKind.MIRROR && (media.input as? MediaInput.ManagedStream)?.backendKey == WEBCAST_BACKEND
    }
    override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession {
        check(sessionId !in sessions.value)
        val input = media.input as MediaInput.ManagedStream
        val lease = requireNotNull(streams.acquire(input.resource)) { "Webcast resource unavailable" }
        val session = try { WebRtcSession(context, scope, lease, focus, events) }
        catch (failure: Throwable) { lease.close(); throw failure }
        sessions.value += sessionId to session
        session.retired = { scope.launch { if (sessions.value[sessionId] === session) sessions.value -= sessionId } }
        return session
    }
    override fun create(context: Context, scope: CoroutineScope): SessionSurface = object : SessionSurface {
        private var renderer: WebRtcSession? = null
        private var observer: Job? = null
        private var geometryJob: Job? = null
        private val dimensions = MutableStateFlow(ContentGeometry())
        override val geometry = dimensions
        private var texture: TextureView? = null
        private val root = object : FrameLayout(context) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                val width = right - left; val height = bottom - top; val aspect = dimensions.value.aspect
                val fittedWidth = minOf(width, (height * aspect).toInt()).coerceAtLeast(1)
                val fittedHeight = minOf(height, (width / aspect).toInt()).coerceAtLeast(1)
                texture?.layout((width - fittedWidth) / 2, (height - fittedHeight) / 2,
                    (width + fittedWidth) / 2, (height + fittedHeight) / 2)
            }
        }.apply { setBackgroundColor(android.graphics.Color.BLACK) }
        override val view: View = root
        private fun display(session: WebRtcSession?) {
            // Never transfer one SurfaceTexture between two native peers. The old view's listener
            // retains its actual owner until asynchronous EGL release, even after unbind/rebind.
            texture?.let { previous ->
                previous.surfaceTexture?.let { renderer?.detach(it) }
                root.removeView(previous)
            }
            texture = null; renderer = session
            if (session == null) return
            val next = TextureView(context)
            next.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) { session.attach(surface) }
                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    session.detach(surface, releaseTexture = true)
                    return false
                }
            }
            texture = next
            root.addView(next, FrameLayout.LayoutParams(-1, -1))
        }
        override fun bind(sessionId: SessionId) {
            unbind()
            observer = scope.launch { sessions.collect { current ->
                val next = current[sessionId]
                if (renderer === next) return@collect
                geometryJob?.cancel(); display(next)
                next?.let { session ->
                    geometryJob = launch { session.geometry.collect { dimensions.value = it; root.requestLayout() } }
                }
            } }
        }
        override fun unbind() {
            observer?.cancel(); observer = null; geometryJob?.cancel(); geometryJob = null
            display(null); dimensions.value = ContentGeometry()
        }
        override fun close() { unbind() }
    }
}
