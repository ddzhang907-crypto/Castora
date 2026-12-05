package com.echo.xcast.audio

import android.media.*
import android.os.Build
import java.nio.ByteBuffer

/** Audio worker only. Output congestion never owns or resets the decoder. */
interface PcmAudioSink : AutoCloseable {
    fun clock(): AudioOutputClock? = null
    val immediateCopy: Boolean
    val head: Long
    /** Fresh estimate including the device buffer; null when the sink cannot observe it cheaply. */
    fun queuedDurationUs(): Long? = null
    fun volume(value: Float)
    fun write(bytes: ByteBuffer, decodedUs: Long, receivedUs: Long): Int
    fun flush()
    /** Health polling is independent of diagnostic formatting/report frequency. */
    fun checkHealth() {}
    fun diagnostics(): String
}

class AudioTrackSink(private val sampleRate: Int = 44100) : PcmAudioSink {
    override val immediateCopy = false
    private val track: AudioTrack
    private var writtenFrames = 0L
    private var clockEpochNs = System.nanoTime()
    init {
        require(sampleRate in listOf(44100, 48000))
        val requested = sampleRate * 20 / 1000
        val minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val builder = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minimum, requested * 4))
        if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        track = builder.build()
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED)
            check(track.setBufferSizeInFrames(requested) > 0)
            if (Build.VERSION.SDK_INT >= 31) track.setStartThresholdInFrames(1)
            track.setVolume(0f); track.play()
        } catch (failure: Exception) { track.release(); throw failure }
    }
    override val head: Long get() = track.playbackHeadPosition.toLong() and 0xffffffffL
    override fun volume(value: Float) { track.setVolume(value) }
    override fun write(bytes: ByteBuffer, decodedUs: Long, receivedUs: Long): Int =
        track.write(bytes, bytes.remaining(), AudioTrack.WRITE_NON_BLOCKING).also {
            check(it >= 0) { "AudioTrack write failed: $it" }; writtenFrames += it / 4
        }
    override fun clock(): AudioOutputClock {
        val stamp = AudioTimestamp()
        val now = System.nanoTime()
        val valid = track.getTimestamp(stamp) && stamp.nanoTime >= clockEpochNs &&
            now - stamp.nanoTime in 0..250_000_000 && stamp.framePosition in 0..writtenFrames
        val played = if (valid) stamp.framePosition + (now - stamp.nanoTime) * sampleRate / 1_000_000_000 else head
        return AudioOutputClock(now / 1000, ((writtenFrames - played).coerceAtLeast(0) * 1_000_000 / sampleRate), valid, played)
    }
    override fun queuedDurationUs(): Long = clock().queuedDurationUs
    override fun flush() { track.pause(); track.flush(); writtenFrames = 0; clockEpochNs = System.nanoTime(); track.play() }
    override fun diagnostics(): String {
        val stamp = AudioTimestamp()
        val valid = track.getTimestamp(stamp)
        return "backend=AudioTrack actualFrames=${track.bufferSizeInFrames} capacity=${track.bufferCapacityInFrames} " +
            "performance=${if (Build.VERSION.SDK_INT >= 26) track.performanceMode else -1} " +
            "underruns=${track.underrunCount} timestamp=$valid playedFrame=${if (valid) stamp.framePosition else -1}"
    }
    override fun close() { try { track.pause(); track.flush() } finally { track.release() } }
}

/** JNI copies accepted PCM. Interactive/external-clock profiles retain unwritten bytes for bounded
 * retry; the continuity profile releases the remainder even when its ring is full. */
class OboeAudioSink @JvmOverloads constructor(private val sampleRate: Int = 44100, private val catchUp: Boolean = false,
    private val interactive: Boolean = false, private val ultra: Boolean = false,
    private val tolerateBursts: Boolean = false, private val externallyClocked: Boolean = false) : PcmAudioSink {
    private var handle = nativeOpen(sampleRate, catchUp, interactive, ultra, tolerateBursts, externallyClocked).also { check(it != 0L) { "Oboe output unavailable" } }
    override val immediateCopy = true
    private var snapshot = requireNotNull(nativeStats(handle))
    override val head: Long get() = snapshot[12] // Consumed real PCM; hardware timestamp is reported separately.
    override fun clock(): AudioOutputClock? = nativeClock(handle)?.let {
        AudioOutputClock(it[0], it[1], it[2] == 1L, it[3])
    }
    override fun queuedDurationUs(): Long? = clock()?.queuedDurationUs
    override fun volume(value: Float) = nativeControl(handle, (value.coerceIn(0f, 1f) * 10000).toInt(), false)
    override fun write(bytes: ByteBuffer, decodedUs: Long, receivedUs: Long): Int {
        val accepted = nativeWrite(handle, bytes, bytes.position(), bytes.remaining(), decodedUs, receivedUs)
        check(accepted >= 0) { "Oboe output disconnected/error=$accepted" }
        bytes.position(if (catchUp || interactive || externallyClocked) bytes.position() + accepted else bytes.limit())
        return accepted
    }
    override fun flush() = nativeControl(handle, 0, true)
    override fun checkHealth() {
        val consumed = nativeHealth(handle)
        check(consumed >= 0) { "Oboe stream error=$consumed" }
        snapshot[12] = consumed
    }
    override fun diagnostics(): String {
        snapshot = requireNotNull(nativeStats(handle))
        val s = snapshot
        check(s[19] == 0L) { "Oboe stream error=${s[19]}" }
        return "backend=Oboe api=${s[0]} performance=${s[1]} sharing=${s[2]} mmap=${s[3] == 1L} " +
            "rate=${s[4]} hardwareRate=${s[5]} burst=${s[6]} buffer=${s[7]} capacity=${s[8]} queued=${s[9]} peak=${s[10]} " +
            "callbacks=${s[11]} consumed=${s[12]} silence=${s[13]} callbackDrop=${s[14]} rejected=${s[15]} " +
            "underruns=${s[16]} playedFrame=${s[17]} deviceLatencyUs=${s[18]} " +
            "pcmQueueUs[p50=${s[20]},p95=${s[21]},p99=${s[22]}] receiverToCallbackUs[p50=${s[23]},p95=${s[24]},p99=${s[25]}] " +
            "pcmCapacity=${s[26]} targetFrames=${s[27]} starvations=${s[28]} catchUp=${catchUp || interactive} interactive=$interactive catchUpDrop=${s[29]} catchUps=${s[30]} " +
            "emergencyCatchUps=${s[31]} writeBackpressure=${s[32]} tolerateBursts=$tolerateBursts"
    }
    override fun close() { val old = handle; handle = 0; if (old != 0L) nativeClose(old) }
    private external fun nativeOpen(sampleRate: Int, catchUp: Boolean, interactive: Boolean, ultra: Boolean, tolerateBursts: Boolean, externallyClocked: Boolean): Long
    private external fun nativeWrite(handle: Long, bytes: ByteBuffer, offset: Int, length: Int, decodedUs: Long, receivedUs: Long): Int
    private external fun nativeControl(handle: Long, gain: Int, flush: Boolean)
    private external fun nativeStats(handle: Long): LongArray?
    private external fun nativeHealth(handle: Long): Long
    private external fun nativeQueuedDurationUs(handle: Long): Long
    private external fun nativeClock(handle: Long): LongArray?
    private external fun nativeClose(handle: Long)
    companion object { init { System.loadLibrary("xcast_audio_output_jni") } }
}

/** Queue estimate includes software and device output, never the network jitter buffer.
 * timestampValid distinguishes a hardware observation from a conservative fallback. */
data class AudioOutputClock(val sampledAtUs: Long, val queuedDurationUs: Long,
    val timestampValid: Boolean, val playedFrames: Long)
