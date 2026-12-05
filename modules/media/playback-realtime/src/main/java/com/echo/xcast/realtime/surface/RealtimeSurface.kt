package com.echo.xcast.realtime.surface

import com.echo.xcast.realtime.session.RealtimeRenderSession

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import com.echo.xcast.api.SessionId
import com.echo.xcast.ui.api.SessionSurface
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** View owns one reference, desired binding and decoder each own another. Destruction transfers
 * SurfaceTexture ownership from TextureView until the codec has actually released its Surface.
 */
internal class VideoTarget private constructor(val surface: Surface, private val texture: SurfaceTexture?,
    val gl: Boolean, private val released: (() -> Unit)?) {
    constructor(texture: SurfaceTexture) : this(Surface(texture), texture, false, null)
    constructor(surface: Surface) : this(surface, null, false, null)
    constructor(surface: Surface, released: () -> Unit) : this(surface, null, true, released)
    val borrowed get() = texture == null && !gl
    private var references = 1
    var switchFailed: ((Throwable) -> Unit)? = null
    @Volatile var destroyed = false
        private set
    @Synchronized fun retain(): VideoTarget { check(references > 0); references++; return this }
    @Synchronized fun release() {
        check(references > 0)
        if (--references == 0) {
            released?.invoke()
            if (texture != null) {
                surface.release()
                if (destroyed) texture.release()
            }
        }
    }
    @Synchronized fun destroy() { destroyed = true; release() }
}

internal class RealtimeSurface(
    context: Context, private val scope: CoroutineScope,
    private val sessions: StateFlow<Map<SessionId, RealtimeRenderSession>>,
) : SessionSurface, TextureView.SurfaceTextureListener {
    override val view = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
    private val texture = TextureView(context)
    private var target: VideoTarget? = null
    private var session: RealtimeRenderSession? = null
    private var binding: Job? = null
    private var active = false
    private var dimensions: Pair<Int, Int> = 0 to 0
    init {
        view.addView(texture, FrameLayout.LayoutParams(-1, -1))
        texture.surfaceTextureListener = this
    }
    override fun bind(sessionId: SessionId) {
        unbind()
        active = true
        binding = scope.launch {
            sessions.map { it[sessionId] }.distinctUntilChanged().collectLatest { next ->
                target?.let { session?.detach(it) }
                session = next
                target?.let { next?.attach(it) }
                next?.dimensions?.collect { dimensions = it; fit() }
            }
        }
    }
    override fun unbind() {
        active = false
        binding?.cancel(); binding = null
        target?.let { session?.detach(it) }; session = null
    }
    override fun close() = unbind()
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        target = VideoTarget(surface).also { if (active) session?.attach(it) }; fit()
    }
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        target?.let { session?.detach(it); it.destroy() }; target = null
        return false
    }
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = fit()
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) { target?.let { session?.textureUpdated(it) } }
    private fun fit() {
        val (width, height) = dimensions
        if (width <= 0 || height <= 0 || texture.width == 0 || texture.height == 0) return
        val scale = minOf(texture.width.toFloat() / width, texture.height.toFloat() / height)
        texture.setTransform(Matrix().apply {
            setScale(width * scale / texture.width, height * scale / texture.height,
                texture.width / 2f, texture.height / 2f)
        })
    }
}
