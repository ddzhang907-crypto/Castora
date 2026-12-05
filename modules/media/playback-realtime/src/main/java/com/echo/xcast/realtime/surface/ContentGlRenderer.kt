package com.echo.xcast.realtime.surface

import com.echo.xcast.common.android.AndroidLogSink

import android.graphics.SurfaceTexture
import android.opengl.*
import android.util.Log
import android.view.Surface
import com.echo.xcast.realtime.diagnostics.LatencyWindow
import com.echo.xcast.realtime.session.RealtimeRenderSession
import com.echo.xcast.ui.api.ContentGeometry
import com.echo.xcast.ui.api.ContentRect
import com.echo.xcast.ui.api.SurfacePresentation
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor

/** Display GL ownership stays on this worker; at most one optional probe is in flight. */
internal class ContentGlRenderer(
    private val outputTexture: SurfaceTexture,
    private val session: RealtimeRenderSession,
    private val outputReleased: () -> Unit,
    private val ready: (VideoTarget) -> Unit,
    private val displayed: (ContentGeometry) -> Unit,
    private val failed: (Throwable) -> Unit,
) {
    private val thread = ContentGlThread("XCastContentGL")
    private val closing = AtomicBoolean()
    private var detector = PortraitBoundsDetector()
    private var crop = ContentRect.FULL
    private var reason = "reset"
    private var analysis: CompletableFuture<Pair<ContentRect, String>>? = null
    private var egl: ContentEgl? = null
    private var window = EGL14.EGL_NO_SURFACE
    private var probeWindow = EGL14.EGL_NO_SURFACE
    private var output: Surface? = null
    private var input: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private var target: VideoTarget? = null
    private var draw: ContentGlDraw? = null
    private var gpu: ContentGpuProbe? = null
    private var legacy: ContentLegacyProbe? = null
    private var external = 0
    private var mode = "UNAVAILABLE"
    private var detectionEnabled = true
    private var pending: Probe? = null
    private var evidenceEpoch = 0L
    private var generation = -1L
    private var nextProbe = 0L
    private var probeInterval = 200L
    private var legacyStartedAt = 0L
    private var slowProbes = 0
    private var overBudgetWork = 0
    private var pollQueued = false
    private var released = false
    private var outputWidth = 1
    private var outputHeight = 1
    private val transform = FloatArray(16)
    private var frames = 0L
    private var probes = 0L
    private var skipped = 0L
    private val verboseSamples = Log.isLoggable("XCastContentGL", Log.DEBUG)
    private var reportAt = 0L
    private var lastGeometry = ContentGeometry()
    private var presentation = SurfacePresentation()
    private val drawLatency = LatencyWindow()
    private val probeLatency = LatencyWindow()
    private val readbackLatency = LatencyWindow()
    private val releaseToSwap = LatencyWindow()
    private data class Probe(val epoch: Long, val generation: Long, val width: Int, val height: Int, val at: Long)

    init { thread.post { guarded { initialize() } } }
    fun resize(width: Int, height: Int) { thread.post {
        outputWidth = width.coerceAtLeast(1); outputHeight = height.coerceAtLeast(1)
        if (frames > 0) guarded { frame(updateTexture = false) }
    } }
    fun present(options: SurfacePresentation) { thread.post {
        if (presentation != options) {
            if (presentation.detectContent != options.detectContent || presentation.autoFit != options.autoFit) {
                resetEvidence()
            }
            presentation = options
            if (frames > 0) guarded { frame(updateTexture = false) }
        }
    } }
    private fun guarded(work: () -> Unit) {
        if (closing.get()) return
        try { work() } catch (error: Exception) { failed(error); close() }
    }
    private fun initialize() {
        var es3 = false
        var computeSupported = false
        // Validate the actual context and external shader, not the advertised device version.
        for (version in intArrayOf(3, 2)) {
            try {
                egl = ContentEgl(version)
                draw = ContentGlDraw(version == 3)
                if (version == 3) {
                    val major = IntArray(1); val minor = IntArray(1)
                    GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION, major, 0)
                    GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION, minor, 0)
                    check(major[0] >= 3) { "ES3 context required" }
                    computeSupported = major[0] > 3 || minor[0] >= 1
                }
                ContentGl.checkError("ES$version display initialization")
                es3 = version == 3
                break
            } catch (error: Exception) {
                draw?.close(); draw = null
                egl?.close(); egl = null
                if (version == 2) throw error
                AndroidLogSink.w("XCastContentGL", "ES3 display unavailable; trying ESSL 1.00", error)
            }
        }
        val owner = checkNotNull(egl)
        output = Surface(outputTexture)
        window = owner.window(checkNotNull(output)); owner.makeCurrent(window)
        EGL14.eglSwapInterval(owner.display, 0)
        if (es3) {
            gpu = ContentGpuProbe(computeSupported)
            mode = checkNotNull(gpu).mode
        } else {
            legacy = ContentLegacyProbe()
            legacyStartedAt = nowMs()
            mode = "ES20_READBACK_WORKER"
        }
        AndroidLogSink.i("XCastContentGL", "mode=$mode GL=${GLES20.glGetString(GLES20.GL_VERSION)} " +
            "GLSL=${GLES20.glGetString(GLES20.GL_SHADING_LANGUAGE_VERSION)} renderer=${GLES20.glGetString(GLES20.GL_RENDERER)}")
        external = ContentGl.texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        input = SurfaceTexture(external).also { texture ->
            texture.setOnFrameAvailableListener({ guarded { frame() } }, thread.handler)
        }
        inputSurface = Surface(input)
        target = VideoTarget(checkNotNull(inputSurface)) { thread.post { release() } }
        target?.switchFailed = { error -> failed(error); close() }
        ready(checkNotNull(target))
    }
    private fun detecting() = detectionEnabled && session.contentDetection &&
        presentation.detectContent && presentation.autoFit
    private fun resetEvidence() {
        // An in-flight classification keeps its old detector and cannot affect the new generation.
        detector = PortraitBoundsDetector()
        crop = ContentRect.FULL
        reason = "reset"
        evidenceEpoch++
    }
    private fun updateGeneration() {
        val next = session.contentGeneration.get()
        if (generation != next) { resetEvidence(); generation = next }
    }
    private fun frame(updateTexture: Boolean = true) {
        val source = checkNotNull(input)
        if (updateTexture) { source.updateTexImage(); source.getTransformMatrix(transform) }
        val size = session.dimensions.value
        if (size.first <= 0 || size.second <= 0) return
        updateGeneration()
        val begin = System.nanoTime()
        val detecting = detecting()
        val crop = if (detecting) this.crop else ContentRect.FULL
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val aspect = size.first * (crop.right - crop.left) / (size.second * (crop.bottom - crop.top))
        val w = minOf(outputWidth, (outputHeight * aspect).toInt()).coerceAtLeast(1)
        val h = minOf(outputHeight, (outputWidth / aspect).toInt()).coerceAtLeast(1)
        GLES20.glViewport((outputWidth - w) / 2, (outputHeight - h) / 2, w, h)
        checkNotNull(draw).draw(external, transform, crop)
        checkNotNull(egl).swap(window)
        if (updateTexture) session.glSubmitted(checkNotNull(target), source.timestamp)
        val geometry = ContentGeometry(size.first, size.second, crop, detectionEnabled)
        if (frames == 0L || lastGeometry != geometry) {
            AndroidLogSink.i("XCastContentGL", "geometry=$geometry mode=$mode reason=$reason generation=$generation")
            lastGeometry = geometry; displayed(geometry)
        }
        frames++
        drawLatency.add((System.nanoTime() - begin) / 1000)
        val stamped = source.timestamp
        val swapTime = System.nanoTime()
        if (updateTexture && stamped in (swapTime - 5_000_000_000L)..swapTime)
            releaseToSwap.add((swapTime - stamped) / 1000)
        probe(updateTexture)
        val now = nowMs()
        if (verboseSamples && now >= reportAt) {
            Log.i("XCastContentGL", "mode=$mode frames=$frames probes=$probes skipped=$skipped " +
                "detecting=${detecting()} intervalMs=$probeInterval crop=$crop reason=$reason " +
                "drawSwapUs=[${drawLatency.summary()}] probeWorkUs=[${probeLatency.summary()}] " +
                "readbackWorkerUs=[${readbackLatency.summary()}] releaseToSwapUs=[${releaseToSwap.summary()}] generation=$generation")
            reportAt = now + 30_000
        }
    }
    private fun current(sample: Probe) = detecting() && sample.epoch == evidenceEpoch &&
        sample.generation == session.contentGeneration.get() && session.dimensions.value == (sample.width to sample.height) &&
        nowMs() - sample.at <= 500

    private fun collectProbe(sample: Probe): Boolean {
        val job = analysis
        if (job != null) {
            val result = job.getNow(null) ?: return false
            if (current(sample)) {
                crop = result.first
                reason = result.second
            } else {
                // Late evidence must not become the starting point of the next classification.
                if (sample.epoch == evidenceEpoch) detector = PortraitBoundsDetector(crop)
                skipped++
            }
            analysis = null
            pending = null
            return false
        }
        val readback = legacy?.takeResult()
        val decode = if (readback == null) gpu?.collect() else {
            readbackLatency.add(readback.workUs)
            if (readback.workUs > 20_000) probeInterval = 400
            slowProbes = if (readback.workUs > 100_000) slowProbes + 1 else 0
            check(slowProbes < 3) { "ES2 readback repeatedly exceeds 100ms" }
            readback::columns
        }
        if (decode == null) return false
        if (current(sample)) {
            val classifier = detector
            analysis = CompletableFuture.supplyAsync({
                classifier.observe(decode(), sample.width, sample.height, sample.at) to classifier.reason
            }, Dispatchers.Default.asExecutor())
        } else { skipped++; pending = null }
        return true
    }

    private fun probe(allowSubmit: Boolean) {
        if (!detectionEnabled) return
        val begin = System.nanoTime()
        var didWork = false
        try {
            legacy?.error?.let { throw IllegalStateException("ES2 readback worker failed", it) }
            val now = nowMs()
            val previous = pending
            if (previous != null) {
                didWork = collectProbe(previous)
                if (pending != null) check(now - previous.at <= 1000) { "Probe exceeded 1000ms; display continues without detection" }
            }
            if (allowSubmit && detecting() && now >= nextProbe) {
                if (pending != null) skipped++
                else {
                    val size = session.dimensions.value
                    val submitted = if (gpu != null) {
                        checkNotNull(gpu).submit(size.first) { checkNotNull(draw).draw(external, transform, ContentRect.FULL) }
                        true
                    } else submitLegacy(now)
                    if (submitted) {
                        didWork = true; probes++
                        pending = Probe(evidenceEpoch, generation, size.first, size.second, now)
                        nextProbe = now + probeInterval
                    }
                }
            }
        } catch (error: Exception) { disableDetection(error) }
        if (didWork) {
            val workUs = (System.nanoTime() - begin) / 1000
            probeLatency.add(workUs)
            if (workUs > 8_000) probeInterval = 400
            if (workUs > 20_000) {
                overBudgetWork++
                if (verboseSamples) Log.d("XCastContentGL", "Slow sample workUs=$workUs count=$overBudgetWork")
            }
            if (overBudgetWork >= 3) disableDetection(IllegalStateException("Probe display work exceeded 20ms three times"))
        }
        // Poll without waiting even if no subsequent video frame arrives. One scheduled callback.
        if ((pending != null || lastGeometry.content != crop || lastGeometry.autoFitSupported != detectionEnabled) && !pollQueued) {
            pollQueued = true
            thread.handler.postDelayed({
                pollQueued = false
                guarded {
                    updateGeneration(); probe(allowSubmit = false)
                    val crop = if (detecting()) this.crop else ContentRect.FULL
                    if (lastGeometry.content != crop || lastGeometry.autoFitSupported != detectionEnabled)
                        frame(updateTexture = false)
                }
            }, 16)
        }
    }
    private fun submitLegacy(now: Long): Boolean {
        val worker = checkNotNull(legacy)
        val surface = worker.surface
        if (surface == null) {
            check(now - legacyStartedAt <= 1000) { "ES2 readback worker startup timeout" }
            return false
        }
        val owner = checkNotNull(egl)
        if (probeWindow == EGL14.EGL_NO_SURFACE) probeWindow = owner.window(surface)
        if (!worker.begin()) return false
        try {
            owner.makeCurrent(probeWindow)
            EGL14.eglSwapInterval(owner.display, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, ContentLegacyProbe.COLUMNS, 32)
            checkNotNull(draw).draw(external, transform, ContentRect.FULL)
            owner.swap(probeWindow)
            ContentGl.checkError("ES2 probe transfer")
        } finally { owner.makeCurrent(window) }
        return true
    }
    private fun disableDetection(error: Throwable) {
        if (!detectionEnabled) return
        detectionEnabled = false; resetEvidence(); pending = null; analysis = null
        AndroidLogSink.w("XCastContentGL", "Detection disabled mode=$mode; keeping full-frame GL playback", error)
        closeProbes()
    }
    private fun closeProbes() {
        gpu?.close(); gpu = null
        egl?.destroy(probeWindow); probeWindow = EGL14.EGL_NO_SURFACE
        legacy?.close(); legacy = null
    }
    fun close() {
        if (!closing.compareAndSet(false, true)) return
        thread.post {
            input?.setOnFrameAvailableListener(null)
            val owned = target
            if (owned == null) release() else owned.destroy() // Decoder's final reference schedules release.
        }
    }
    private fun release() {
        if (released) return
        released = true
        try {
            inputSurface?.release(); inputSurface = null
            input?.release(); input = null
            closeProbes()
            draw?.close(); draw = null
            GLES20.glDeleteTextures(1, intArrayOf(external), 0)
            egl?.let { it.destroy(window); it.close() }; egl = null
        } finally {
            output?.release(); outputReleased(); thread.quit()
        }
    }
    private fun nowMs() = System.nanoTime() / 1_000_000
}
