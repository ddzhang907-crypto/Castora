package com.echo.xcast.sender

import com.echo.xcast.wire.OpusFormat
import java.nio.ByteBuffer

internal class OpusEncoder : AutoCloseable {
    private var handle = create().also { check(it != 0L) { "Opus encoder unavailable" } }
    val header: ByteArray = try { OpusFormat.header(lookahead(handle)) } catch (failure: Exception) { close(); throw failure }
    private val output = ByteBuffer.allocateDirect(1184)
    fun encode(pcm: ByteBuffer, frames: Int): ByteArray {
        check(handle != 0L && pcm.isDirect && pcm.position() == 0 && pcm.remaining() >= frames * 4)
        val size = encode(handle, pcm, frames, output)
        check(size in 1..1184) { "Invalid Opus output: $size" }
        return ByteArray(size).also { output.clear(); output.get(it) }
    }
    override fun close() { destroy(handle); handle = 0 }
    private external fun create(): Long
    private external fun lookahead(handle: Long): Int
    private external fun encode(handle: Long, pcm: ByteBuffer, frames: Int, output: ByteBuffer): Int
    private external fun destroy(handle: Long)
    companion object {
        val available: Boolean by lazy { runCatching { System.loadLibrary("xcast_opus_jni"); true }.getOrDefault(false) }
        init { check(available) { "Opus library unavailable" } }
    }
}
