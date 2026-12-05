package com.echo.xcast.realtime.surface

import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import com.echo.xcast.ui.api.ContentRect
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue

/** Posting before startup never calls HandlerThread.getLooper(), which can wait on the caller. */
internal class ContentGlThread(name: String) {
    private val commands = ConcurrentLinkedQueue<() -> Unit>()
    @Volatile private var stopped = false
    @Volatile private var prepared: Handler? = null
    val handler: Handler get() = checkNotNull(prepared) // Only read from this GL thread.
    private val drain = Runnable { while (true) (commands.poll() ?: break).invoke() }
    private val thread = object : HandlerThread(name) {
        override fun onLooperPrepared() {
            prepared = Handler(checkNotNull(Looper.myLooper()))
            handler.post(drain)
        }
    }.apply { start() }
    fun post(work: () -> Unit) {
        if (stopped) return
        commands.add(work)
        prepared?.post(drain)
    }
    fun quit() {
        stopped = true
        commands.clear()
        thread.quitSafely()
    }
}

/** Each instance owns a context and a small parking pbuffer; no contexts share GL objects. */
internal class ContentEgl(private val version: Int) {
    val display = ContentEglDisplay.acquire()
    private var context = EGL14.EGL_NO_CONTEXT
    private var parking = EGL14.EGL_NO_SURFACE
    private var config: EGLConfig? = null
    init {
        try {
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, if (version >= 3) 0x40 else EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE),
                0, configs, 0, 1, count, 0) && count[0] > 0) { "No ES$version EGL config" }
            config = configs[0]
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, version, EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "No ES$version context" }
            parking = EGL14.eglCreatePbufferSurface(display, config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(parking != EGL14.EGL_NO_SURFACE) { "EGL parking surface" }
            makeCurrent()
            GLES20.glDisable(GLES20.GL_DITHER)
        } catch (error: Exception) {
            close()
            throw error
        }
    }
    fun window(surface: Surface): EGLSurface = EGL14.eglCreateWindowSurface(display, config,
        surface, intArrayOf(EGL14.EGL_NONE), 0).also { check(it != EGL14.EGL_NO_SURFACE) { "EGL output" } }
    fun makeCurrent(surface: EGLSurface = parking) {
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }
    }
    fun destroy(surface: EGLSurface) {
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
    }
    fun swap(surface: EGLSurface) { check(EGL14.eglSwapBuffers(display, surface)) { "eglSwapBuffers" } }
    fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        destroy(parking)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        ContentEglDisplay.release(display)
    }
}

/** EGLDisplay is process-shared, including the independent ES2 readback context. */
private object ContentEglDisplay {
    private var clients = 0
    private var display = EGL14.EGL_NO_DISPLAY
    @Synchronized fun acquire(): EGLDisplay {
        if (clients == 0) {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        }
        clients++
        return display
    }
    @Synchronized fun release(value: EGLDisplay) {
        check(value == display && clients > 0)
        if (--clients == 0) { EGL14.eglTerminate(display); display = EGL14.EGL_NO_DISPLAY }
    }
}

internal object ContentGl {
    fun texture(kind: Int): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0); GLES20.glBindTexture(kind, ids[0])
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(kind, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return ids[0]
    }
    fun checkError(operation: String) {
        val error = GLES20.glGetError()
        check(error == GLES20.GL_NO_ERROR) { "$operation GL error=0x${error.toString(16)}" }
    }
    fun program(vararg sources: Pair<Int, String>): Int {
        val shaders = mutableListOf<Int>()
        val program = GLES20.glCreateProgram()
        try {
            for ((kind, source) in sources) {
                val shader = GLES20.glCreateShader(kind)
                shaders.add(shader)
                GLES20.glShaderSource(shader, source); GLES20.glCompileShader(shader)
                val result = IntArray(1)
                GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, result, 0)
                check(result[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
                GLES20.glAttachShader(program, shader)
            }
            GLES20.glBindAttribLocation(program, 0, "position")
            GLES20.glLinkProgram(program)
            val result = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, result, 0)
            check(result[0] != 0) { GLES20.glGetProgramInfoLog(program) }
            return program
        } catch (error: Exception) {
            GLES20.glDeleteProgram(program)
            throw error
        } finally { shaders.forEach(GLES20::glDeleteShader) }
    }
}

/** Same external-texture transform on ESSL 1.00 and 3.00; ES2 never uses gl_VertexID. */
internal class ContentGlDraw(es3: Boolean) {
    private val program = ContentGl.program(GLES20.GL_VERTEX_SHADER to vertex(es3),
        GLES20.GL_FRAGMENT_SHADER to fragment(es3))
    private val sampler = GLES20.glGetUniformLocation(program, "source")
    private val matrix = GLES20.glGetUniformLocation(program, "transform")
    private val rectangle = GLES20.glGetUniformLocation(program, "crop")
    private val vertices = IntArray(1)
    init {
        val data = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)).position(0)
        GLES20.glGenBuffers(1, vertices, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertices[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 8 * 4, data, GLES20.GL_STATIC_DRAW)
    }
    fun draw(external: Int, transform: FloatArray, crop: ContentRect) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external)
        GLES20.glUniform1i(sampler, 0)
        GLES20.glUniformMatrix4fv(matrix, 1, false, transform, 0)
        GLES20.glUniform4f(rectangle, crop.left, crop.top, crop.right, crop.bottom)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vertices[0])
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
    fun close() { GLES20.glDeleteProgram(program); GLES20.glDeleteBuffers(1, vertices, 0) }
    companion object {
        private fun vertex(es3: Boolean) = """${if (es3) "#version 300 es" else "#version 100"}
            ${if (es3) "in" else "attribute"} vec2 position;
            ${if (es3) "out highp" else "varying mediump"} vec2 uv;
            void main() { uv = position; gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0); }
        """.trimIndent()
        private fun fragment(es3: Boolean) = """${if (es3) "#version 300 es" else "#version 100"}
            #extension ${if (es3) "GL_OES_EGL_image_external_essl3" else "GL_OES_EGL_image_external"} : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform samplerExternalOES source;
            uniform mat4 transform;
            uniform vec4 crop;
            ${if (es3) "in highp" else "varying mediump"} vec2 uv;
            ${if (es3) "out vec4 color;" else ""}
            void main() {
                ${if (es3) "color = texture" else "gl_FragColor = texture2D"}(source,
                    (transform * vec4(mix(crop.xy, crop.zw, uv), 0.0, 1.0)).xy);
            }
        """.trimIndent()
    }
}
