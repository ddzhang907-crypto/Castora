package com.echo.xcast.sender.encode

import com.echo.xcast.sender.OpusEncoder

import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaNegotiation
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.adaptive.VideoTiers

internal object SenderCodecCapabilities {
    // Platform AAC implementations avoid vendor DSP buffering; retain validated vendor candidates.
    fun audioEncoders(): List<String> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && runCatching {
            it.getCapabilitiesForType("audio/mp4a-latm").isFormatSupported(AudioCaptureEncoder.format())
        }.getOrDefault(false) }
        .sortedBy { if (it.name == "c2.android.aac.encoder" || it.name == "OMX.google.aac.encoder") 0 else 1 }
        .map { it.name }
    fun query(display: Pair<Int, Int>? = null): MediaCapabilities {
        val codecs = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }
            .getOrDefault(emptyList()).filter { it.isEncoder }
        val video = listOf("video/avc", "video/hevc").flatMap { mime ->
            codecs.filter { it.isHardwareAccelerated && !it.isSoftwareOnly }.flatMap { codec -> runCatching {
                val caps = codec.getCapabilitiesForType(mime)
                if (CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) return@runCatching emptyList()
                val limits = requireNotNull(caps.videoCapabilities)
                val low = maxOf(500_000, limits.bitrateRange.lower)
                val high = minOf(if (mime == "video/hevc") 40_000_000 else 64_000_000, limits.bitrateRange.upper)
                if (low > high) return@runCatching emptyList()
                val sizes = display?.let { (width, height) -> VideoTiers.captureSizes(width, height, limits.widthAlignment, limits.heightAlignment) }
                    .orEmpty() + MediaNegotiation.candidateSizes + listOf(1920 to 1080, 1080 to 1920,
                        2560 to 1440, 1440 to 2560, 3840 to 2160, 2160 to 3840)
                sizes.distinct().flatMap { (width, height) -> listOf(60, 30, 15).mapNotNull { fps ->
                    val mode = VideoMode(codec.name, width, height, fps, low, high,
                        profile = if (mime == "video/hevc") 1 else 66, level = VideoTiers.level(width, height, fps, mime), mime = mime)
                    val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                        setInteger(MediaFormat.KEY_PROFILE, mode.androidProfile()); setInteger(MediaFormat.KEY_LEVEL, mode.androidLevel())
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps); setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
                    }
                    if (caps.isFormatSupported(format) && limits.areSizeAndRateSupported(width, height, fps.toDouble())) mode else null
                } }
            }.getOrDefault(emptyList()) }.distinctBy { listOf(it.width, it.height, it.fps, it.level) }.take(64)
        }
        val aac = codecs.any { codec ->
            runCatching {
                codec.getCapabilitiesForType("audio/mp4a-latm").isFormatSupported(
                    MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    })
            }.getOrDefault(false)
        }
        return MediaCapabilities(video, aac, runCatching { OpusEncoder.available }.getOrDefault(false))
    }
}
