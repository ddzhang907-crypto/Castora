package com.echo.xcast.receiver.control

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import com.echo.xcast.common.android.HardwareVideoDecoders
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaNegotiation
import com.echo.xcast.wire.VideoMode

/** Queries driver support only; does not instantiate codecs or reserve playback capacity. */
internal object ReceiverCodecCapabilities {
    fun query(modes: List<VideoMode> = MediaNegotiation.candidateSizes.map {
        VideoMode("candidate", it.first, it.second, 30, 500_000, 6_000_000)
    }): MediaCapabilities {
        val codecs = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }
            .getOrDefault(emptyList())
        val video = modes.distinctBy { listOf(it.mime, it.width, it.height, it.fps, it.profile, it.level) }.take(128).mapNotNull { offered ->
            codecs.firstNotNullOfOrNull { codec -> runCatching {
                if (!HardwareVideoDecoders.isAllowed(codec)) return@runCatching null
                val caps = codec.getCapabilitiesForType(offered.mime)
                val limits = requireNotNull(caps.videoCapabilities)
                val low = maxOf(500_000, limits.bitrateRange.lower, offered.minBitrate)
                val high = minOf(64_000_000, limits.bitrateRange.upper, offered.maxBitrate)
                if (low > high) return@runCatching null
                val format = MediaFormat.createVideoFormat(offered.mime, offered.width, offered.height).apply {
                    setInteger(MediaFormat.KEY_PROFILE, offered.androidProfile())
                    setInteger(MediaFormat.KEY_LEVEL, offered.androidLevel())
                    setInteger(MediaFormat.KEY_FRAME_RATE, offered.fps)
                }
                if (caps.isFormatSupported(format) && limits.areSizeAndRateSupported(offered.width, offered.height, offered.fps.toDouble()))
                    offered.copy(codec = codec.name, minBitrate = low, maxBitrate = high) else null
            }.getOrNull() }
        }
        val aac = codecs.filter { !it.isEncoder }.any { codec ->
            runCatching {
                codec.getCapabilitiesForType("audio/mp4a-latm").isFormatSupported(
                    MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    })
            }.getOrDefault(false)
        }
        return MediaCapabilities(video, aac, opus = true) // Bundled decoder; independent of platform MediaCodec inventory.
    }
}
