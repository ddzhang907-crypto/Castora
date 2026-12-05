package com.echo.xcast.sender.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import androidx.appcompat.widget.AppCompatImageButton
import kotlin.math.sin

/** Casting indicator, not a microphone meter. Only the visible overlay redraws, at 20 fps. */
internal class ProjectionWaveButton(context: Context) : AppCompatImageButton(context) {
    private val wave = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(18, 22, 29)
        strokeCap = Paint.Cap.ROUND
    }
    private val animate = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow || windowVisibility != View.VISIBLE) return
            invalidate()
            postDelayed(this, 50)
        }
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); resume() }
    override fun onDetachedFromWindow() { removeCallbacks(animate); super.onDetachedFromWindow() }
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) resume() else removeCallbacks(animate)
    }
    private fun resume() {
        removeCallbacks(animate)
        if (isAttachedToWindow && windowVisibility == View.VISIBLE) post(animate)
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = minOf(width, height) / 48f
        wave.strokeWidth = 2.5f * unit
        val phase = SystemClock.uptimeMillis() % 1_200 * (2.0 * Math.PI / 1_200)
        for (index in 0..4) {
            val amplitude = (4.0 + (sin(phase + index * .9) + 1.0) * 6.0).toFloat() * unit
            val x = width / 2f + (index - 2) * 4.5f * unit
            canvas.drawLine(x, height / 2f - amplitude / 2, x, height / 2f + amplitude / 2, wave)
        }
    }
}
