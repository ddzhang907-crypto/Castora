package com.echo.xcast.sender

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import java.io.File
import kotlin.math.sin

/** DUMP-protected, debug-only scene changes. Uses fixtures in filesDir/scene-tests. */
class MirrorScenarioActivity : Activity() {
    private lateinit var root: FrameLayout
    private var player: MediaPlayer? = null
    private var videoSurface: Surface? = null
    private var textures = emptyList<Bitmap>()
    private var scene = "static"
    private var began = 0L
    private var currentSource: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this)
        setContentView(root)
        val directory = File(filesDir, "scene-tests")
        textures = (0..5).mapNotNull { index ->
            BitmapFactory.decodeFile(File(directory, "scene-$index.jpg").path)
        }
        check(textures.size == 6) { "Prepare all six scene fixtures before starting the debug activity" }
        applyIntent()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent()
    }

    private fun applyIntent() {
        stopVideo()
        root.removeAllViews()
        scene = intent.getStringExtra("scene") ?: "static"
        began = SystemClock.elapsedRealtime()
        requestedOrientation = if (intent.getStringExtra("orientation") == "landscape") {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        Log.i("XCastScenario", "scene=$scene startedUs=${began * 1000} orientation=${intent.getStringExtra("orientation")} textures=${textures.size}")
        if (scene == "video") addVideo()
        root.addView(SceneView(), FrameLayout.LayoutParams(-1, -1))
    }

    private fun addVideo() {
        val texture = TextureView(this)
        root.addView(texture, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                val fixture = File(filesDir, "scene-tests/sintel_trailer-1080p.mp4")
                if (!fixture.isFile) {
                    Log.e("XCastScenario", "video_missing path=${fixture.path}")
                    return
                }
                videoSurface = Surface(surface)
                currentSource = fixture.name
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL).build())
                    setSurface(videoSurface)
                    setDataSource(fixture.path)
                    isLooping = true
                    setVolume(.25f, .25f)
                    setOnPreparedListener {
                        Log.i("XCastScenario", "video_prepared width=$videoWidth height=$videoHeight durationMs=$duration")
                        val seek = intent.getIntExtra("seek_ms", 0).coerceIn(0, duration.coerceAtLeast(1) - 1)
                        if (seek > 0) seekTo(seek.toLong(), MediaPlayer.SEEK_CLOSEST_SYNC)
                        start()
                    }
                    setOnVideoSizeChangedListener { _, w, h ->
                        if (w > 0 && h > 0) {
                            val scale = minOf(root.width.toFloat() / w, root.height.toFloat() / h)
                            texture.layoutParams = FrameLayout.LayoutParams((w * scale).toInt(), (h * scale).toInt(), Gravity.CENTER)
                        }
                    }
                    setOnInfoListener { _, what, extra ->
                        Log.i("XCastScenario", "video_info what=$what extra=$extra elapsedMs=${SystemClock.elapsedRealtime() - began}")
                        false
                    }
                    setOnErrorListener { _, what, extra ->
                        Log.e("XCastScenario", "video_error what=$what extra=$extra")
                        true
                    }
                    prepareAsync()
                }
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stopVideo()
                return true
            }
        }
    }

    private fun stopVideo() {
        player?.release()
        player = null
        videoSurface?.release()
        videoSurface = null
        currentSource = null
    }

    override fun onStop() {
        stopVideo()
        super.onStop()
    }

    override fun onDestroy() {
        textures.forEach(Bitmap::recycle)
        textures = emptyList()
        super.onDestroy()
    }

    private inner class SceneView : View(this@MirrorScenarioActivity) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private var drag = 0f
        private var previousY = 0f
        private var lastCut = -1L

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> previousY = event.y
                MotionEvent.ACTION_MOVE -> {
                    drag += previousY - event.y
                    previousY = event.y
                    invalidate()
                }
                MotionEvent.ACTION_UP -> performClick()
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun picture(canvas: Canvas, index: Int, destination: RectF) {
            if (textures.isEmpty()) {
                paint.color = Color.rgb((index * 79) and 255, (index * 137) and 255, (index * 31) and 255)
                canvas.drawRect(destination, paint)
            } else {
                val bitmap = textures[Math.floorMod(index, textures.size)]
                canvas.drawBitmap(bitmap, null as Rect?, destination, paint)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val elapsed = SystemClock.elapsedRealtime() - began
            val effective = if (scene == "burst") {
                if (elapsed % 12_000 < 8_000) "static" else "motion"
            } else scene
            if (effective != "video") canvas.drawColor(Color.rgb(12, 22, 40))
            when (effective) {
                "static" -> {
                    paint.color = Color.WHITE
                    paint.textSize = width / 19f
                    canvas.drawText("XCast · 静态阅读 → 突然切换", width * .04f, height * .25f, paint)
                    paint.textSize = width / 35f
                    repeat(14) { row ->
                        canvas.drawText("${row + 1}. 清晰度测试 ABCDEFG 0123456789", width * .06f, height * .3f + row * height / 28f, paint)
                    }
                }
                "cuts" -> {
                    val cut = elapsed / 1000
                    if (cut != lastCut) {
                        lastCut = cut
                        Log.i("XCastScenario", "scene=cuts cut=$cut atUs=${SystemClock.elapsedRealtimeNanos() / 1000}")
                    }
                    picture(canvas, cut.toInt(), RectF(0f, 0f, width.toFloat(), height.toFloat()))
                }
                "feed" -> {
                    val card = height * .52f
                    val scroll = elapsed * .8f + drag
                    val first = kotlin.math.floor(scroll / card).toInt()
                    repeat(4) { offset ->
                        val y = (first + offset) * card - scroll
                        picture(canvas, first + offset, RectF(width * .03f, y, width * .97f, y + card * .72f))
                        paint.color = Color.WHITE
                        paint.textSize = width / 29f
                        canvas.drawText("图文列表 ${first + offset} · 快速滚动与图片刷新", width * .04f, y + card * .8f, paint)
                        canvas.drawText("Fine detail 0123456789 / 1080P", width * .04f, y + card * .9f, paint)
                    }
                }
                "motion" -> {
                    val pan = sin(elapsed / 350.0).toFloat() * width * .2f
                    picture(canvas, (elapsed / 1600).toInt(), RectF(-width * .25f + pan, -height * .2f, width * 1.25f + pan, height * 1.2f))
                    paint.textSize = width / 28f
                    repeat(24) { row ->
                        paint.color = if (row % 2 == 0) Color.WHITE else Color.CYAN
                        canvas.drawText("动态场景 $row ABC 0123456789", (elapsed * (row % 3 + 1) % width).toFloat() - width / 2, row * height / 24f, paint)
                    }
                }
            }
            // A small timestamp overlay establishes source liveness without animating static content.
            paint.color = Color.argb(210, 0, 0, 0)
            canvas.drawRect(0f, 0f, width.toFloat(), height * .10f, paint)
            paint.color = Color.WHITE
            paint.textSize = minOf(width / 29f, height / 30f)
            val position = if (scene == "video") runCatching { player?.currentPosition }.getOrNull() else null
            canvas.drawText("$scene / $effective · ${elapsed / 1000}s · video=${position ?: "-"}ms", width * .03f, height * .045f, paint)
            canvas.drawText(currentSource ?: "XCast scene transition fixture", width * .03f, height * .085f, paint)
            postInvalidateDelayed(if (effective == "static" || effective == "video") 100L else 33L)
        }
    }
}
