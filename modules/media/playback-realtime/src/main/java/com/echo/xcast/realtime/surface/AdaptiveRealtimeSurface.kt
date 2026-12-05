package com.echo.xcast.realtime.surface

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.realtime.RealtimeOptions
import com.echo.xcast.realtime.session.RealtimeRenderSession

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import android.widget.FrameLayout
import com.echo.xcast.api.SessionId
import com.echo.xcast.ui.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** View routing only. Decoder/audio/session ownership never moves into the wall. */
internal class AdaptiveRealtimeSurface(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sessions: StateFlow<Map<SessionId, RealtimeRenderSession>>,
    private val session: RealtimeRenderSession,
) : SessionSurface {
    override val view = FrameLayout(context)
    override val geometry = MutableStateFlow(ContentGeometry(autoFitSupported = session.contentAdaptation))
    private var direct: SessionSurface? = null
    private var id: SessionId? = null
    private var options = SurfacePresentation()
    private var dimensionsJob: Job? = null
    private var texture: TextureView? = null
    private var gl: ContentGlRenderer? = null
    private var input: VideoTarget? = null
    private var generation = 0L
    private var disabled = false
    override fun bind(sessionId: SessionId) {
        if (id == sessionId) return
        unbind(); id = sessionId
        dimensionsJob = scope.launch { session.dimensions.collect { (w, h) ->
            geometry.value = geometry.value.copy(width = w, height = h,
                content = if (input == null) ContentRect.FULL else geometry.value.content)
        } }
        updateRoute()
    }
    override fun present(options: SurfacePresentation) {
        if (this.options == options) return
        this.options = options; updateRoute()
    }
    private fun updateRoute() {
        val sessionId = id ?: return
        val enable = session.contentAdaptation && !disabled
        if (!enable) {
            stopGl()
            if (direct == null) direct = (if (session.videoSurface == RealtimeOptions.VideoSurface.SURFACE)
                RealtimeSurfaceView(context, scope, sessions, session.secureSurface) else RealtimeSurface(context, scope, sessions)).also {
                view.addView(it.view, FrameLayout.LayoutParams(-1, -1)); it.bind(sessionId)
            }
            return
        }
        gl?.present(options)
        if (texture != null) return // Presentation changes never replace the decoder/output queues.
        val token = ++generation
        val output = TextureView(context).apply { alpha = 0f }
        texture = output
        output.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            private var releaseOutput: (() -> Unit)? = null
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (token != generation || id == null) return
                val owners = java.util.concurrent.atomic.AtomicInteger(2)
                releaseOutput = { if (owners.decrementAndGet() == 0) surface.release() }
                gl = ContentGlRenderer(surface, session,
                    outputReleased = requireNotNull(releaseOutput),
                    ready = { target -> view.post {
                        if (token == generation && id != null) {
                            input = target; session.attach(target)
                        }
                    } },
                    displayed = { next -> view.post {
                        if (token == generation && id != null) {
                            geometry.value = next; output.alpha = 1f
                        }
                    } },
                    failed = { error -> view.post {
                        if (token == generation) {
                            AndroidLogSink.w("XCastContentGL", "Automatic fit disabled for session=$sessionId", error)
                            disabled = true; session.disableContentAdaptation(); updateRoute()
                        }
                    } }).also { it.present(options); it.resize(width, height) }
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) { gl?.resize(width, height) }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                val release = releaseOutput
                releaseOutput = null
                release?.invoke()
                if (token == generation) {
                    stopGl()
                    // The view's native output was lost (e.g. activity recreation), not a
                    // portrait/landscape change. Recreate only this bound output instance.
                    if (id != null) view.post { updateRoute() }
                }
                return release == null // Otherwise GL owns the remaining output-queue reference.
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        view.addView(output, FrameLayout.LayoutParams(-1, -1))
    }
    private fun stopGl() {
        ++generation
        input?.let(session::detach); input = null
        gl?.close(); gl = null
        texture?.let { old ->
            // A never-created TextureView has no SurfaceTexture to transfer.
            view.removeView(old)
        }
        texture = null
        geometry.value = geometry.value.copy(content = ContentRect.FULL,
            autoFitSupported = session.contentAdaptation && !disabled)
    }
    override fun unbind() {
        id = null; dimensionsJob?.cancel(); dimensionsJob = null
        direct?.close(); direct?.let { view.removeView(it.view) }; direct = null
        stopGl()
    }
    override fun close() = unbind()
}
