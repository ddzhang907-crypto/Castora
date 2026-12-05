package com.echo.xcast.realtime.surface

import com.echo.xcast.realtime.session.RealtimeRenderSession

import android.content.Context
import android.widget.FrameLayout
import com.echo.xcast.api.SessionId
import com.echo.xcast.ui.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class RealtimeContentSurface(
    private val context: Context, private val scope: CoroutineScope,
    private val videos: StateFlow<Map<SessionId, RealtimeRenderSession>>,
) : SessionSurface {
    override val view = FrameLayout(context)
    override val geometry = MutableStateFlow(ContentGeometry())
    private var geometryJob: Job? = null
    private var id: SessionId? = null
    private var presentation = SurfacePresentation()
    override fun present(options: SurfacePresentation) { presentation = options; video?.present(options) }
    private var binding: Job? = null
    private var video: SessionSurface? = null
    override fun bind(sessionId: SessionId) {
        if (id == sessionId && binding?.isActive == true) return
        unbind()
        id = sessionId
        binding = scope.launch {
            videos.map { it[sessionId] }.distinctUntilChanged().collect { v ->
                clear()
                if (v != null) {
                    video = AdaptiveRealtimeSurface(context, scope, videos, v).also {
                        view.addView(it.view); it.bind(sessionId); it.present(presentation)
                        geometryJob = scope.launch { it.geometry.collect { next -> geometry.value = next } }
                    }
                }
            }
        }
    }
    private fun clear() { geometryJob?.cancel(); geometryJob = null; geometry.value = ContentGeometry(); video?.close(); video = null; view.removeAllViews() }
    override fun unbind() { binding?.cancel(); binding = null; id = null; clear() }
    override fun close() = unbind()
}
