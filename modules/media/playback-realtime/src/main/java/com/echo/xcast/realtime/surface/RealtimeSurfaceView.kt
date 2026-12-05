package com.echo.xcast.realtime.surface

import com.echo.xcast.realtime.session.RealtimeRenderSession

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import com.echo.xcast.api.SessionId
import com.echo.xcast.ui.api.SessionSurface
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Holder owns its Surface; destruction must synchronously park the decoder before returning. */
internal class RealtimeSurfaceView(
    context: Context, private val scope: CoroutineScope,
    private val sessions: StateFlow<Map<SessionId, RealtimeRenderSession>>,
    secure: Boolean = false,
) : SessionSurface, SurfaceHolder.Callback {
    override val view = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
    private val surface = SurfaceView(context).apply { setSecure(secure) }
    private var target: VideoTarget? = null
    private var session: RealtimeRenderSession? = null
    private var binding: Job? = null
    private var active = false
    private var dimensions = 0 to 0
    init {
        if (Build.VERSION.SDK_INT >= 34) surface.setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
        view.addView(surface, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        surface.holder.addCallback(this)
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fit() }
    }
    override fun bind(sessionId: SessionId) {
        unbind()
        active = true
        binding = scope.launch {
            sessions.map { it[sessionId] }.distinctUntilChanged().collectLatest { next ->
                detach()
                session = next
                if (surface.holder.surface.isValid) attach(surface.holder)
                next?.dimensions?.collect { dimensions = it; fit() }
            }
        }
    }
    private fun attach(holder: SurfaceHolder) {
        if (target == null && active) target = VideoTarget(holder.surface).also { session?.attach(it) }
    }
    private fun detach() {
        target?.let { old ->
            old.destroy() // Revoke before any worker can configure the borrowed Surface.
            session?.detach(old)
            session?.revokeSurface(old)
        }
        target = null
    }
    override fun unbind() { active = false; binding?.cancel(); binding = null; detach(); session = null }
    override fun close() = unbind()
    override fun surfaceCreated(holder: SurfaceHolder) { attach(holder); fit() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) = detach()
    private fun fit() {
        val (width, height) = dimensions
        if (width <= 0 || height <= 0 || view.width == 0 || view.height == 0) return
        val scale = minOf(view.width.toFloat() / width, view.height.toFloat() / height)
        val w = (width * scale).toInt().coerceAtLeast(1)
        val h = (height * scale).toInt().coerceAtLeast(1)
        if (surface.layoutParams.width != w || surface.layoutParams.height != h)
            surface.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }
}
