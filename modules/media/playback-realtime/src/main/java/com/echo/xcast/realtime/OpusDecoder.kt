package com.echo.xcast.realtime

import com.echo.xcast.api.MediaTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Playback owns decoding and bounded PLC. Nothing runs on the Oboe callback. */
internal class OpusDecoder(track: MediaTrack) : AutoCloseable {
    private var handle = 0L
    private var preSkip = validate(track)
    private var previous: Long? = null
    private val output = ByteBuffer.allocateDirect(480 * 4 * 3)
    init { handle = create().also { check(it != 0L) { "Opus decoder unavailable" } } }
    fun decode(input: ByteBuffer, size: Int, durationUs: Long, sequence: Long): ByteBuffer? {
        require(input.isDirect && input.position() == 0 && input.remaining() >= size)
        require(durationUs == 5_000L || durationUs == 10_000L)
        val frames = (durationUs * 48 / 1000).toInt()
        val missing = previous?.let { (sequence - it - 1).coerceIn(0, 3).toInt() } ?: 0
        output.clear()
        if (missing > 2) reset() else repeat(missing) {
            val count = decode(handle, null, 0, frames, output.slice())
            if (count > 0) output.position(output.position() + count * 4)
        }
        val count = decode(handle, input, size, frames, output.slice())
        if (count <= 0) return null
        previous = sequence
        output.position(output.position() + count * 4); output.flip()
        val skip = minOf(preSkip, output.remaining() / 4)
        output.position(skip * 4); preSkip -= skip
        return output
    }
    fun reset() { if (handle != 0L) reset(handle); previous = null; preSkip = 0 }
    override fun close() { destroy(handle); handle = 0 }
    private external fun create(): Long
    private external fun decode(handle: Long, input: ByteBuffer?, size: Int, frames: Int, output: ByteBuffer): Int
    private external fun reset(handle: Long)
    private external fun destroy(handle: Long)
    companion object {
        init { System.loadLibrary("xcast_opus_jni") }
        fun validate(track: MediaTrack): Int {
            require(track.mimeType == "audio/opus" && track.sampleRate == 48000 && track.channels == 2 && track.bitDepth == 16)
            val bytes = track.codecSpecificData.single().copyBytes()
            require(bytes.size == 19 && bytes.copyOfRange(0, 8).contentEquals("OpusHead".toByteArray(Charsets.US_ASCII)))
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply { position(8) }
            require(data.get().toInt() == 1 && data.get().toInt() == 2)
            val skip = data.short.toInt() and 65535
            require(skip <= 960 && data.int == 48000 && data.short.toInt() == 0 && data.get().toInt() == 0)
            return skip
        }
    }
}
