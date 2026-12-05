package com.echo.xcast.sender

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager

/** Debug-only moving pattern and visible monotonic timer for same-camera latency measurements. */
class MirrorPatternActivity : Activity() {
    private var tone: AudioTrack? = null
    private val withAudio get() = intent.getBooleanExtra("audio", false)
    private val capturable get() = intent.getBooleanExtra("allow_capture", true)
    override fun onStart() {
        super.onStart()
        if (withAudio) {
            val samples = ShortArray(48_000 * 2) { index ->
                val frame = index / 2
                if (frame < 4800) (kotlin.math.sin(frame * 2 * Math.PI * 880 / 48_000) * 6000).toInt().toShort() else 0
            }
            tone = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setAllowedCapturePolicy(
                    if (capturable) AudioAttributes.ALLOW_CAPTURE_BY_ALL else AudioAttributes.ALLOW_CAPTURE_BY_NONE).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 2).build().apply {
                    check(write(samples, 0, samples.size) == samples.size)
                    check(setLoopPoints(0, 48_000, -1) == AudioTrack.SUCCESS); play()
                }
        }
    }
    override fun onStop() { tone?.let { it.stop(); it.release() }; tone = null; super.onStop() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                val now = SystemClock.elapsedRealtime()
                val flash = withAudio && ((tone?.playbackHeadPosition ?: 4800).toLong() and 0xffff_ffffL) % 48_000 < 4800
                canvas.drawColor(if (flash) Color.rgb(100, 60, 20) else Color.rgb(12, 22, 40))
                if (intent.getBooleanExtra("stress", false)) {
                    // Deterministic high-motion source for bandwidth step comparisons only.
                    val step = (now / 33).toInt()
                    val cellW = width / 32f; val cellH = height / 48f
                    for (row in 0 until 48) for (col in 0 until 32) {
                        val value = (row * 131 + col * 977 + step * 7919) * 1103515245
                        paint.color = Color.rgb(value ushr 16 and 255, value ushr 8 and 255, value and 255)
                        canvas.drawRect(col * cellW, row * cellH, (col + 1) * cellW, (row + 1) * cellH, paint)
                    }
                }
                paint.color = Color.WHITE; paint.textSize = width / 13f
                canvas.drawText(if (withAudio) "P4 · ${if (capturable) "capture allowed" else "capture blocked"}" else "XCast · P3", width * .06f, height * .20f, paint)
                canvas.drawText("${now / 1000}.${(now % 1000).toString().padStart(3, '0')}", width * .06f, height * .35f, paint)
                paint.color = Color.CYAN
                val x = (now % 2000).toFloat() / 2000 * width
                canvas.drawRect(x, height * .5f, minOf(x + width / 8, width.toFloat()), height * .8f, paint)
                postInvalidateOnAnimation()
            }
        })
    }
}
