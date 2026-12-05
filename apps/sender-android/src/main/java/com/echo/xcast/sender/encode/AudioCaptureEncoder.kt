package com.echo.xcast.sender.encode

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.capture.CaptureClock
import com.echo.xcast.sender.diagnostics.SenderLatencyWindow

import android.annotation.SuppressLint
import android.media.*
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import com.echo.xcast.wire.transport.AudioRtp
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlinx.coroutines.*

internal data class EncodedAudio(val bytes: ByteArray, val ptsUs: Long, val enqueuedUs: Long)
internal interface AudioCapture {
    val parameters: CompletableDeferred<ByteArray>
    var output: ((EncodedAudio) -> Unit)?
    suspend fun run()
}

/** Playback capture only. One audio worker, one codec input, no intermediate PCM array/queue. */
internal class AudioCaptureEncoder(private val projection: MediaProjection) : AudioCapture {
    override val parameters = CompletableDeferred(byteArrayOf(0x11, 0x90.toByte())) // Fixed negotiated LC/48kHz/stereo, validated against codec output.
    @Volatile override var output: ((EncodedAudio) -> Unit)? = null

    override suspend fun run() {
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); task.run() }, "XCastCaptureAudio")
        }.asCoroutineDispatcher()
        try { withContext(executor) { capture() } }
        catch (failure: Throwable) { parameters.completeExceptionally(failure); throw failure }
        finally { output = null; executor.close() }
    }

    @SuppressLint("MissingPermission") // Activity asks separately; a revoked permission is a silent-video fallback.
    private suspend fun capture() {
        var record: AudioRecord? = null
        var codec: MediaCodec? = null
        var readFrames = 0L
        var encoded = 0L
        var nonzeroBlocks = 0L
        var skipped = 0L
        try {
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).build()
            val minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            check(minimum > 0 && minimum <= RATE * 4 / 10) { "Capture buffer exceeds 100ms" }
            val source = AudioRecord.Builder().setAudioPlaybackCaptureConfig(capture)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(maxOf(minimum, PCM_BYTES * 2)).build().also { record = it }
            check(source.state == AudioRecord.STATE_INITIALIZED)
            val format = format()
            val encoder = SenderCodecCapabilities.audioEncoders().firstNotNullOfOrNull { name ->
                var candidate: MediaCodec? = null
                try {
                    candidate = MediaCodec.createByCodecName(name)
                    candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    candidate.start(); candidate
                } catch (failure: Exception) {
                    candidate?.release(); AndroidLogSink.w(TAG, "AAC encoder unavailable: $name", failure); null
                }
            } ?: error("AAC encoder unavailable")
            codec = encoder
            source.startRecording()
            check(source.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            AndroidLogSink.i(TAG, "Playback capture codec=${encoder.name} rate=$RATE channels=2 directPcm=true bufferFrames=${source.bufferSizeInFrames}")
            val info = MediaCodec.BufferInfo()
            val stamp = AudioTimestamp()
            val clock = CaptureClock(RATE)
            var input = -1
            var pcm: ByteBuffer? = null
            var filled = 0
            var stampAt = 0L
            val verboseSamples = Log.isLoggable("XCastSenderAudio", Log.DEBUG)
            var reportAt = System.nanoTime() / 1000 + 30_000_000
            var lastProgressUs = System.nanoTime() / 1000
            val captureAge = SenderLatencyWindow()
            val codecPtsAge = SenderLatencyWindow()
            val encodeTime = SenderLatencyWindow()
            val submittedAt = ArrayDeque<Pair<Long, Long>>() // first source frame, local codec submission time
            while (currentCoroutineContext().isActive) {
                var progress = false
                var index = encoder.dequeueOutputBuffer(info, 0)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val csd = requireNotNull(encoder.outputFormat.getByteBuffer("csd-0"))
                    val bytes = ByteArray(csd.remaining()).also { csd.duplicate().get(it) }
                    check(bytes.size >= 2 && bytes[0] == 0x11.toByte() && bytes[1] == 0x90.toByte()) { "AAC format is not LC/48kHz/stereo" }
                    parameters.complete(bytes.copyOf(2)) // canonical LC ASC; no ADTS or LATM framing
                    index = encoder.dequeueOutputBuffer(info, 0)
                }
                while (index >= 0) {
                    var packet: EncodedAudio? = null
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            check(info.size <= AudioRtp.MAX_AU && info.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0) { "AAC AU exceeds single datagram" }
                            val data = requireNotNull(encoder.getOutputBuffer(index)).duplicate()
                            data.position(info.offset); data.limit(info.offset + info.size)
                            val submitted = checkNotNull(submittedAt.removeFirstOrNull()) { "AAC output without a source frame" }
                            // This LC encoder receives exactly 1024 PCM frames per AU. Some codecs
                            // synthesize output PTS from the early fallback anchor and ignore later
                            // AudioRecord timestamp corrections; transport uses the source frame clock.
                            packet = EncodedAudio(ByteArray(info.size).also { data.get(it) }, clock.estimateUs(submitted.first), System.nanoTime() / 1000)
                            encodeTime.add(packet.enqueuedUs - submitted.second)
                            // Some AAC encoders synthesize PTS from their initial anchor, even
                            // after AudioRecord's hardware timestamp becomes available. This
                            // age is explicitly codec-PTS age, not capture-to-encoded latency.
                            if (clock.precise) codecPtsAge.add(packet.enqueuedUs - info.presentationTimeUs)
                            encoded++
                        }
                    } finally { encoder.releaseOutputBuffer(index, false) }
                    packet?.let { output?.invoke(it) } // network sees a bounded compressed copy after codec release
                    progress = true
                    index = encoder.dequeueOutputBuffer(info, 0)
                }
                val nowUs = System.nanoTime() / 1000
                if (nowUs >= stampAt) {
                    if (source.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                        clock.update(stamp.framePosition, stamp.nanoTime / 1000, nowUs)
                    stampAt = nowUs + 100_000
                }
                if (input < 0) {
                    input = encoder.dequeueInputBuffer(0)
                    if (input >= 0) {
                        pcm = requireNotNull(encoder.getInputBuffer(input)).apply { clear() }
                        check(requireNotNull(pcm).isDirect && requireNotNull(pcm).capacity() >= PCM_BYTES)
                        filled = 0
                    }
                }
                if (input >= 0) {
                    val target = requireNotNull(pcm)
                    target.position(filled); target.limit(PCM_BYTES)
                    // AudioRecord ignores position/limit. The slice makes partial reads start at filled.
                    val count = source.read(target.slice(), PCM_BYTES - filled, AudioRecord.READ_NON_BLOCKING)
                    check(count >= 0 && count % 4 == 0) { "Playback capture read failed: $count" }
                    if (count > 0) {
                        readFrames += count / 4; filled += count; progress = true
                        clock.fallback(readFrames, System.nanoTime() / 1000)
                    }
                    if (filled == PCM_BYTES) {
                        val pts = clock.timeUs(readFrames - 1024)
                        if (clock.precise) captureAge.add(System.nanoTime() / 1000 - pts)
                        // Sample sparsely for diagnostics; zero PCM cannot identify a protected app.
                        if ((0 until PCM_BYTES step 256).any { target.get(it) != 0.toByte() || target.get(it + 1) != 0.toByte() }) nonzeroBlocks++
                        if (nowUs - pts > 100_000) { filled = 0; skipped++ }
                        else {
                            // One 1024-frame input per raw AAC-LC output. Metadata only; never
                            // retain PCM or grow diagnostics when a vendor stops returning AUs.
                            check(submittedAt.size < 16) { "AAC encoder metadata queue exceeded bound" }
                            submittedAt.addLast((readFrames - 1024) to System.nanoTime() / 1000)
                            encoder.queueInputBuffer(input, 0, PCM_BYTES, pts, 0); input = -1; pcm = null
                        }
                    }
                }
                if (progress) lastProgressUs = nowUs
                check(nowUs - lastProgressUs < 1_000_000) { "Playback capture stalled" }
                if (verboseSamples && nowUs >= reportAt) {
                    Log.i(TAG, "audio capturedFrames=$readFrames encoded=$encoded nonzeroBlocks=$nonzeroBlocks skipped=$skipped timestamp=${clock.precise} " +
                        "captureAgeUs[${captureAge.summary()}] encoderUs[${encodeTime.summary()}] codecPtsAgeUs[${codecPtsAge.summary()}]")
                    reportAt = nowUs + 30_000_000
                }
                if (!progress) delay(2) else yield()
            }
        } finally {
            output = null
            record?.let { runCatching { it.stop() }; it.release() }
            codec?.let { runCatching { it.stop() }; it.release() }
            AndroidLogSink.i(TAG, "AAC released capturedFrames=$readFrames encoded=$encoded skipped=$skipped nonzeroBlocks=$nonzeroBlocks")
        }
    }
    companion object {
        private const val TAG = "XCastSenderAudio"
        private const val RATE = 48_000
        private const val PCM_BYTES = 1024 * 2 * 2
        fun format() = MediaFormat.createAudioFormat("audio/mp4a-latm", RATE, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_BYTES)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
    }
}
