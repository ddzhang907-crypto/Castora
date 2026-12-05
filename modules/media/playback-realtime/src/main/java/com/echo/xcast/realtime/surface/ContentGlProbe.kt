package com.echo.xcast.realtime.surface

import com.echo.xcast.common.android.AndroidLogSink

import android.graphics.SurfaceTexture
import android.opengl.*
import android.view.Surface
import com.echo.xcast.ui.api.ContentRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** RGBA8 sampling and compute use exactly the same luminance, activity and variance rules. */
private class ContentColumns(count: Int) {
    val values = List(count) { PortraitBoundsDetector.Column(0, 0f, 0f, 0f) }
    fun rgba(bytes: ByteBuffer) {
        for (x in values.indices) {
            var mask = 0
            var sum = 0f
            var squares = 0f
            var peak = 0f
            for (y in 0 until 32) {
                val offset = (y * values.size + x) * 4
                val r = (bytes.get(offset).toInt() and 255) / 255f
                val g = (bytes.get(offset + 1).toInt() and 255) / 255f
                val b = (bytes.get(offset + 2).toInt() and 255) / 255f
                val light = .2126f * r + .7152f * g + .0722f * b
                val maximum = maxOf(r, g, b)
                sum += light; squares += light * light; peak = maxOf(peak, maximum)
                if (maximum > .08f) mask = mask or (1 shl y)
            }
            val mean = sum / 32f
            values[x].apply {
                activeRows = mask; this.mean = mean
                variance = maxOf(0f, squares / 32f - mean * mean); this.peak = peak
            }
        }
    }
    private var packedStats: IntArray? = null
    fun ssbo(bytes: ByteBuffer) {
        val stats = packedStats ?: IntArray(values.size * 4).also { packedStats = it }
        bytes.order(ByteOrder.nativeOrder()).asIntBuffer().get(stats)
        for (x in values.indices) values[x].apply {
            val offset = x * 4
            activeRows = stats[offset]
            mean = Float.fromBits(stats[offset + 1])
            variance = Float.fromBits(stats[offset + 2])
            peak = Float.fromBits(stats[offset + 3])
        }
    }
}

private class ContentProbeTarget(val columns: Int) {
    val texture = ContentGl.texture(GLES20.GL_TEXTURE_2D)
    private val framebuffer = IntArray(1)
    init {
        try {
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, columns, 32, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glGenFramebuffers(1, framebuffer, 0)
            bind()
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, texture, 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) {
                "Probe framebuffer incomplete"
            }
            ContentGl.checkError("Probe allocation")
        } catch (error: Exception) { close(); throw error }
    }
    fun bind() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
        GLES20.glViewport(0, 0, columns, 32)
    }
    fun close() {
        GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
        GLES20.glDeleteFramebuffers(1, framebuffer, 0)
    }
}

/** ES3.1 SSBO or ES3.0 pixel-pack buffer. Never map until a zero-timeout fence signals. */
internal class ContentGpuProbe(computeSupported: Boolean) {
    private var compute = if (computeSupported) runCatching {
        ContentGl.program(GLES31.GL_COMPUTE_SHADER to COMPUTE)
    }.getOrElse {
        AndroidLogSink.w("XCastContentGL", "Compute unavailable; using ES3 PBO", it)
        0
    } else 0
    val mode get() = if (compute != 0) "ES31_COMPUTE" else "ES30_PBO"
    private var target: ContentProbeTarget? = null
    private var columns: ContentColumns? = null
    private var readback: ByteBuffer? = null
    private val buffer = IntArray(1)
    private var fence = 0L
    private val bufferTarget get() = if (compute != 0) GLES31.GL_SHADER_STORAGE_BUFFER else GLES30.GL_PIXEL_PACK_BUFFER
    private val byteCount get() = checkNotNull(target).columns * if (compute != 0) 16 else 32 * 4

    fun submit(width: Int, draw: () -> Unit) {
        check(fence == 0L)
        val count = ((width + 1) / 2).coerceIn(64, 2048)
        if (target?.columns != count) {
            target?.close(); target = null
            target = ContentProbeTarget(count)
            columns = null
            readback = ByteBuffer.allocate(byteCount).order(ByteOrder.nativeOrder())
            if (buffer[0] == 0) GLES30.glGenBuffers(1, buffer, 0)
            GLES30.glBindBuffer(bufferTarget, buffer[0])
            GLES30.glBufferData(bufferTarget, byteCount, null, GLES30.GL_STREAM_READ)
        }
        val sample = checkNotNull(target)
        try {
            sample.bind(); draw()
            GLES30.glBindBuffer(bufferTarget, buffer[0])
            if (compute != 0) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glUseProgram(compute)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sample.texture)
                GLES30.glUniform1i(GLES30.glGetUniformLocation(compute, "probe"), 0)
                GLES31.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, buffer[0])
                GLES31.glDispatchCompute((count + 31) / 32, 1, 1)
                GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
            } else {
                // The final argument is a PBO byte offset, never a client ByteBuffer.
                GLES30.glReadPixels(0, 0, count, 32, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            }
            fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
            check(fence != 0L) { "Probe fence allocation" }
            ContentGl.checkError("Probe submit")
            GLES30.glFlush() // Submit even when the phone stops sending frames after this one.
        } finally {
            GLES30.glBindBuffer(bufferTarget, 0)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        }
    }
    /** Copy the finished GPU buffer once. Decode its columns off the display thread before the next submission. */
    fun collect(): (() -> List<PortraitBoundsDetector.Column>)? {
        if (fence == 0L) return null
        when (GLES30.glClientWaitSync(fence, 0, 0)) {
            GLES30.GL_TIMEOUT_EXPIRED -> return null
            GLES30.GL_WAIT_FAILED -> error("Probe fence failed")
        }
        GLES30.glDeleteSync(fence); fence = 0L
        GLES30.glBindBuffer(bufferTarget, buffer[0])
        try {
            val bytes = GLES30.glMapBufferRange(bufferTarget, 0, byteCount, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
                ?: error("Probe buffer map failed")
            val copy = checkNotNull(readback)
            try {
                bytes.get(copy.array(), 0, byteCount)
            } finally { check(GLES30.glUnmapBuffer(bufferTarget)) { "Probe buffer invalidated" } }
            ContentGl.checkError("Probe collect")
            val count = checkNotNull(target).columns
            val packed = compute != 0
            return {
                val output = columns ?: ContentColumns(count).also { columns = it }
                if (packed) output.ssbo(copy) else output.rgba(copy)
                output.values
            }
        } finally { GLES30.glBindBuffer(bufferTarget, 0) }
    }
    fun close() {
        if (fence != 0L) GLES30.glDeleteSync(fence)
        fence = 0L
        target?.close(); target = null
        GLES30.glDeleteBuffers(1, buffer, 0); buffer[0] = 0
        GLES30.glDeleteProgram(compute); compute = 0
    }
    companion object {
        private val COMPUTE = """#version 310 es
            precision highp float;
            precision highp int;
            layout(local_size_x=32) in;
            uniform highp sampler2D probe;
            layout(std430, binding=0) buffer Stats { vec4 columns[]; };
            void main() {
                int x = int(gl_GlobalInvocationID.x);
                if (x >= textureSize(probe, 0).x) return;
                float sum = 0.0, squares = 0.0, peak = 0.0; uint mask = 0u;
                for (int y=0; y<32; y++) {
                    vec3 c = texelFetch(probe, ivec2(x,y), 0).rgb;
                    float l = dot(c, vec3(0.2126,0.7152,0.0722));
                    sum += l; squares += l*l; peak = max(peak, max(c.r,max(c.g,c.b)));
                    if (max(c.r,max(c.g,c.b)) > 0.08) mask |= 1u << uint(y);
                }
                float mean = sum / 32.0;
                columns[x] = vec4(uintBitsToFloat(mask), mean, max(0.0,squares/32.0-mean*mean), peak);
            }
        """.trimIndent()
    }
}

/**
 * ES2 has no core PBO/fence. A separate BufferQueue transfers a 512x32 image to this
 * context, with Android handling producer/consumer GPU fences. No shared mutable OES
 * texture, glFinish, full-frame readback, or display-thread glReadPixels is needed.
 * The producer submits again only after takeResult(), so slow consumers cannot queue work.
 */
internal class ContentLegacyProbe {
    data class Result(val columns: List<PortraitBoundsDetector.Column>, val workUs: Long)
    private val thread = ContentGlThread("XCastContentReadback")
    private val closing = AtomicBoolean()
    private val busy = AtomicBoolean()
    private val result = AtomicReference<Result?>()
    private val failure = AtomicReference<Throwable?>()
    @Volatile var surface: Surface? = null
        private set
    val error get() = failure.get()
    private var egl: ContentEgl? = null
    private var draw: ContentGlDraw? = null
    private var input: SurfaceTexture? = null
    private var external = 0
    private var target: ContentProbeTarget? = null
    private val transform = FloatArray(16)
    private val bytes = ByteBuffer.allocateDirect(COLUMNS * 32 * 4)
    private val columns = ContentColumns(COLUMNS)
    init { thread.post {
        if (!closing.get()) try {
            egl = ContentEgl(2)
            draw = ContentGlDraw(false)
            external = ContentGl.texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            target = ContentProbeTarget(COLUMNS)
            input = SurfaceTexture(external).also {
                it.setDefaultBufferSize(COLUMNS, 32)
                it.setOnFrameAvailableListener({ collect() }, thread.handler)
            }
            surface = Surface(input)
        } catch (error: Exception) { failure.set(error) }
    } }
    fun begin(): Boolean = !closing.get() && error == null && surface != null && busy.compareAndSet(false, true)
    fun takeResult(): Result? = result.getAndSet(null)?.also { busy.set(false) }
    private fun collect() {
        if (closing.get() || !busy.get() || result.get() != null || error != null) return
        try {
            val begin = System.nanoTime()
            checkNotNull(input).updateTexImage()
            checkNotNull(input).getTransformMatrix(transform)
            checkNotNull(target).bind()
            checkNotNull(draw).draw(external, transform, ContentRect.FULL)
            bytes.clear()
            // This synchronous call may wait for the driver, exclusively on XCastContentReadback.
            GLES20.glReadPixels(0, 0, COLUMNS, 32, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes)
            ContentGl.checkError("ES2 readback")
            columns.rgba(bytes)
            result.set(Result(columns.values, (System.nanoTime() - begin) / 1000))
        } catch (error: Exception) { failure.set(error) }
    }
    /** Caller must destroy its producer EGLSurface first. Never join this worker. */
    fun close() {
        if (!closing.compareAndSet(false, true)) return
        thread.post {
            try {
                input?.setOnFrameAvailableListener(null)
                surface?.release(); surface = null
                input?.release(); input = null
                target?.close(); draw?.close()
                GLES20.glDeleteTextures(1, intArrayOf(external), 0)
                egl?.close()
            } finally { thread.quit() }
        }
    }
    companion object { const val COLUMNS = 512 }
}
