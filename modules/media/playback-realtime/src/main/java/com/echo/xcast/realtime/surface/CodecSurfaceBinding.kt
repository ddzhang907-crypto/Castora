package com.echo.xcast.realtime.surface

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface

/** Serializes Surface mutation/release with SurfaceHolder destruction. No Main dispatch/wait cycle.
 * The parked decoder continues consuming reference pictures but never renders to the parking queue.
 */
internal class CodecSurfaceBinding(private val immediate: Boolean) {
    private var codec: MediaCodec? = null
    private var target: VideoTarget? = null
    private var texture: SurfaceTexture? = null
    private var parking: Surface? = null
    private fun parked(): Surface {
        // The detached constructor is available on API 26, including the verified V810.
        if (Build.VERSION.SDK_INT >= 26) {
            return parking ?: SurfaceTexture(false).let {
                texture = it; Surface(it).also { surface -> parking = surface }
            }
        } else error("Parking Surface requires API 26")
    }
    @Synchronized fun configure(next: MediaCodec, format: MediaFormat, view: VideoTarget?) {
        if (view?.borrowed == true) parked()
        next.configure(format, if (view == null || view.destroyed) parked() else view.surface, null, 0)
        codec = next; target = view?.takeUnless { it.destroyed }
    }
    @Synchronized fun switch(next: MediaCodec, view: VideoTarget) {
        if (view.borrowed) parked()
        next.setOutputSurface(if (view.destroyed) parked() else view.surface)
        codec = next; target = view.takeUnless { it.destroyed }
    }
    @Synchronized fun revoke(view: VideoTarget) {
        if (target === view) {
            // SurfaceHolder cannot retain a destroyed Surface. Complete this switch before its
            // callback returns. If the vendor rejects it, release the codec instead of using it.
            try { codec?.setOutputSurface(parked()) }
            catch (_: Exception) { runCatching { codec?.release() }; codec = null }
            target = null
        }
    }
    @Synchronized fun render(next: MediaCodec, index: Int, view: VideoTarget?, requested: Boolean): Boolean {
        if (codec !== next) return false // A failed borrowed-Surface revoke already released this codec.
        val visible = requested && view != null && target === view && !view.destroyed
        // The boolean true overload inherits the input PTS (API 23+). SurfaceView schedules
        // near-future PTS, even when our worker never waits. Override the Surface timestamp
        // without changing the codec PTS used for frame identity. Scheduled delivery keeps PTS.
        if (visible && immediate) next.releaseOutputBuffer(index, System.nanoTime())
        else next.releaseOutputBuffer(index, visible)
        return visible
    }
    @Synchronized fun release(next: MediaCodec?) {
        if (next != null) runCatching { next.release() }
        if (codec === next) { codec = null; target = null }
    }
    @Synchronized fun close() { parking?.release(); parking = null; texture?.release(); texture = null }
}
