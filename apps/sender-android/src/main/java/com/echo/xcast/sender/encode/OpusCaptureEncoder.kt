package com.echo.xcast.sender.encode

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.OpusEncoder
import com.echo.xcast.sender.capture.CaptureClock
import com.echo.xcast.sender.capture.CaptureFreshness
import com.echo.xcast.sender.diagnostics.SenderLatencyWindow

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import com.echo.xcast.wire.OpusFormat
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlinx.coroutines.*

/** Media playback capture, short fixed frames, no intermediate PCM queue or microphone path. */
internal class OpusCaptureEncoder(private val projection: MediaProjection, private val frameUs: Int = 10_000) : AudioCapture {
    override val parameters = CompletableDeferred(OpusFormat.header())
    @Volatile override var output: ((EncodedAudio) -> Unit)? = null
    override suspend fun run() {
        require(frameUs == 5_000 || frameUs == 10_000)
        val worker = Executors.newSingleThreadExecutor { task ->
            Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); task.run() }, "XCastOpusCapture")
        }.asCoroutineDispatcher()
        try { withContext(worker) { capture() } }
        catch (failure: Throwable) { parameters.completeExceptionally(failure); throw failure }
        finally { output = null; worker.close() }
    }
    @SuppressLint("MissingPermission")
    private suspend fun capture() {
        var record: AudioRecord? = null
        var encoded = 0L; var dropped = 0L; var nonzero = 0L
        try {
            OpusEncoder().use { encoder ->
                check(encoder.header.contentEquals(OpusFormat.header())) { "Unexpected Opus lookahead" }
                val frames = frameUs * 48 / 1000
                val pcmBytes = frames * 4
                val minimum = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                check(minimum in 1..19200)
                val source = AudioRecord.Builder().setAudioPlaybackCaptureConfig(AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minimum, pcmBytes * 2)).build().also { record = it }
                check(source.state == AudioRecord.STATE_INITIALIZED)
                source.startRecording(); check(source.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                val pcm = ByteBuffer.allocateDirect(pcmBytes)
                val clock = CaptureClock(48_000)
                val freshness = CaptureFreshness()
                val stamp = AudioTimestamp()
                val captureAge = SenderLatencyWindow(); val encodeAge = SenderLatencyWindow()
                var filled = 0; var readFrames = 0L; var stampAt = 0L
                val verboseSamples = Log.isLoggable("XCastSenderAudio", Log.DEBUG)
                var reportAt = System.nanoTime() / 1000 + 30_000_000
                var lastProgress = System.nanoTime() / 1000
                AndroidLogSink.i("XCastSenderAudio", "Playback capture codec=libopus frameUs=$frameUs rate=48000 channels=2 bufferFrames=${source.bufferSizeInFrames}")
                while (currentCoroutineContext().isActive) {
                    val now = System.nanoTime() / 1000
                    if (now >= stampAt) {
                        if (source.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                            clock.update(stamp.framePosition, stamp.nanoTime / 1000, now)
                        stampAt = now + 100_000
                    }
                    pcm.position(filled); pcm.limit(pcmBytes)
                    val count = source.read(pcm.slice(), pcmBytes - filled, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0 && count % 4 == 0) { "Capture failed: $count" }
                    if (count > 0) {
                        filled += count; readFrames += count / 4; lastProgress = now
                        clock.fallback(readFrames, now)
                    } else if (readFrames > 0 && clock.precise) {
                        freshness.drained(clock.estimateUs(readFrames), now)
                    }
                    if (filled == pcmBytes) {
                        val pts = clock.timeUs(readFrames - frames)
                        if (clock.precise) captureAge.add(now - pts)
                        if ((0 until pcmBytes step 128).any { pcm.get(it) != 0.toByte() || pcm.get(it + 1) != 0.toByte() }) nonzero++
                        if (freshness.stale(pts, now, frameUs)) dropped++ else {
                            pcm.clear()
                            val start = System.nanoTime() / 1000
                            val bytes = encoder.encode(pcm, frames)
                            val end = System.nanoTime() / 1000
                            encodeAge.add(end - start); encoded++
                            output?.invoke(EncodedAudio(bytes, pts, end))
                        }
                        filled = 0
                    }
                    check(now - lastProgress < 1_000_000) { "Playback capture stalled" }
                    if (verboseSamples && now >= reportAt) {
                        Log.i("XCastSenderAudio", "opus encoded=$encoded dropped=$dropped nonzeroBlocks=$nonzero timestamp=${clock.precise} upstreamUs=${freshness.upstreamUs} captureAgeUs[${captureAge.summary()}] encoderUs[${encodeAge.summary()}]")
                        reportAt = now + 30_000_000
                    }
                    if (count == 0) delay(1) else yield()
                }
            }
        } finally {
            record?.let { runCatching { it.stop() }; it.release() }; output = null
            AndroidLogSink.i("XCastSenderAudio", "Opus released encoded=$encoded dropped=$dropped nonzeroBlocks=$nonzero")
        }
    }
}
