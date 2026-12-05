package com.echo.xcast.sender.encode

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.diagnostics.VideoFrameAgeDiagnostics
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.VideoNals
import com.echo.xcast.wire.transport.VideoRtp

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import com.echo.xcast.wire.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*

internal data class EncodedVideo(val nals: List<ByteArray>, val ptsUs: Long, val keyFrame: Boolean, val enqueuedUs: Long,
    val encoderId: Long = 0, val encoderFrame: Long = 0,
    val outputAvailableUs: Long = enqueuedUs, val outputReleasedUs: Long = enqueuedUs) {
    val size = nals.sumOf { it.size }
    // Diagnostic timestamp only. Written once by offer() under the sender lock before publication.
    var offeredUs = 0L
}

/** A single worker owns every codec operation. Output is copied and returned before any network IO. */
internal class VideoEncoder(private val mode: VideoMode, private val bitrate: Int,
    private val rateRejected: (Int) -> Unit = {}, private val strictRate: Boolean = false) : AutoCloseable {
    private val encoderId = System.nanoTime() / 1000
    private val codec = MediaCodec.createByCodecName(mode.codec)
    val surface: android.view.Surface
    val parameters = CompletableDeferred<Pair<ByteArray, ByteArray>>()
    var vps: ByteArray? = null; private set
    private val idr = AtomicBoolean()
    private val pendingRate = AtomicInteger()
    @Volatile var output: ((EncodedVideo) -> Unit)? = null
    init {
        try {
            val format = MediaFormat.createVideoFormat(mode.mime, mode.width, mode.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_PROFILE, mode.androidProfile())
                setInteger(MediaFormat.KEY_LEVEL, mode.androidLevel())
                setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps)
                setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, mode.fps.toFloat())
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                val rates = codec.codecInfo.getCapabilitiesForType(mode.mime).encoderCapabilities
                // Prefer sparse VBR until sustained excess triggers the controlled rebuild.
                // Android 12+ VBR's quality floor can override a low requested bitrate;
                // CBR is exempt and lets that rebuild enforce the network budget.
                val bitrateMode = if (strictRate && rates?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true)
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                else if (rates?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true)
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                if (rates?.isBitrateModeSupported(bitrateMode) == true) setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
                AndroidLogSink.i("XCastRate", "encoder bitrateMode=$bitrateMode strictRate=$strictRate initial=$bitrate")
                // Each projection/track starts with an IDR; loss recovery explicitly requests
                // another. Sparse desktop content does not need a large full refresh every 2s.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            try { codec.start() } catch (failure: Throwable) { surface.release(); throw failure }
        } catch (failure: Throwable) { codec.release(); throw failure }
    }
    fun requestIdr() { idr.set(true) }
    fun setBitrate(value: Int) { pendingRate.set(value.coerceIn(mode.minBitrate, mode.maxBitrate)) }

    suspend fun drain() {
        val info = MediaCodec.BufferInfo()
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var gotKey = false
        var lastKeyUs = System.nanoTime() / 1000
        var lastRequestUs = 0L
        var frameNumber = 0L
        var acceptedBitrate = bitrate
        var rateApplyCount = 0L
        var rateRejectCount = 0L
        var lastRateCallUs = 0L
        val ages = VideoFrameAgeDiagnostics(true,
            { "encoderId=$encoderId codec=${mode.codec} format=${mode.width}x${mode.height}@${mode.fps} " +
                "apiAcceptedRateBps=$acceptedBitrate strictRate=$strictRate rateApplyCount=$rateApplyCount " +
                "rateRejectCount=$rateRejectCount lastRateCallUs=$lastRateCallUs" },
            { Log.isLoggable("XCastLatency", Log.DEBUG) }, { Log.i("XCastLatency", it) })
        fun format(nals: List<ByteArray>) {
            nals.forEach { nal ->
                when (VideoNals.type(nal, mode.mime)) {
                    if (mode.mime == "video/hevc") 33 else 7 -> sps = nal
                    if (mode.mime == "video/hevc") 34 else 8 -> pps = nal
                    32 -> if (mode.mime == "video/hevc") vps = nal
                }
            }
            if (gotKey && sps != null && pps != null && (mode.mime != "video/hevc" || vps != null)) parameters.complete(requireNotNull(sps) to requireNotNull(pps))
        }
        try {
            while (currentCoroutineContext().isActive) {
                val nowUs = System.nanoTime() / 1000
                val rate = pendingRate.getAndSet(0)
                if (rate > 0) {
                    val rateAtUs = System.nanoTime() / 1000
                    try {
                        codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, rate) })
                        lastRateCallUs = System.nanoTime() / 1000 - rateAtUs
                        acceptedBitrate = rate; rateApplyCount++
                    } catch (failure: IllegalArgumentException) {
                        lastRateCallUs = System.nanoTime() / 1000 - rateAtUs
                        rateRejectCount++; rateRejected(rate)
                    }
                }
                if ((idr.get() || nowUs - lastKeyUs >= 9_800_000) && nowUs - lastRequestUs >= 500_000) {
                    idr.set(false); lastRequestUs = nowUs
                    codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                }
                val dequeueStartedUs = System.nanoTime() / 1000
                val index = codec.dequeueOutputBuffer(info, 10_000)
                val outputAvailableUs = System.nanoTime() / 1000
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val changed = codec.outputFormat
                    format(listOfNotNull(changed.getByteBuffer("csd-0"), changed.getByteBuffer("csd-1"))
                        .flatMap { buffer -> VideoNals.split(ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }, mode.mime) })
                    AndroidLogSink.i("XCastSender", "Encoder format ${mode.width}x${mode.height} codec=${mode.codec}")
                } else if (index >= 0) {
                    var payload: List<ByteArray>? = null
                    var key = false
                    var enqueuedUs = 0L
                    try {
                        check(info.size <= VideoRtp.MAX_AU)
                        if (info.size > 0) {
                            val buffer = checkNotNull(codec.getOutputBuffer(index)).duplicate()
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            val nals = VideoNals.split(ByteArray(info.size).also { buffer.get(it) }, mode.mime)
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) format(nals)
                            else {
                                key = nals.any { VideoNals.key(it, mode.mime) }
                                gotKey = gotKey || key
                                format(nals)
                                // Keep the existing transport deadline origin; new timestamps are observations only.
                                enqueuedUs = System.nanoTime() / 1000
                                payload = nals
                            }
                        }
                    } finally { codec.releaseOutputBuffer(index, false) }
                    payload?.let {
                        val releasedUs = System.nanoTime() / 1000
                        val frame = EncodedVideo(it, info.presentationTimeUs, key, enqueuedUs,
                            encoderId, ++frameNumber, outputAvailableUs, releasedUs)
                        ages.output(frame, dequeueStartedUs)
                        if (frame.keyFrame) lastKeyUs = System.nanoTime() / 1000
                        output?.invoke(frame)
                    }
                }
                ages.report(System.nanoTime() / 1000)
                yield()
            }
        } catch (failure: Throwable) { parameters.completeExceptionally(failure); throw failure }
        finally { ages.report(System.nanoTime() / 1000, "encoder_stop", force = true) }
    }
    override fun close() {
        output = null
        try { runCatching { codec.stop() }; codec.release() } finally { surface.release() }
    }
}
