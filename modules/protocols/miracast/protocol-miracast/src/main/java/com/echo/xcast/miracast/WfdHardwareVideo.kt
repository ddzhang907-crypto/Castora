package com.echo.xcast.miracast

import android.media.MediaCodecList
import com.echo.xcast.common.android.HardwareVideoDecoders

internal fun supportsWfdCodec(mime: String, profile: Int, width: Int, height: Int, fps: Int): Boolean {
    val androidProfile = if (mime == "video/hevc") android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        else if (profile == 2) android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        else android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
    val level = if (mime == "video/hevc") when {
        width > 1920 -> if (fps == 60) android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51 else android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
        fps == 60 -> android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
        else -> android.media.MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel4
    } else when {
        width > 2560 -> if (fps == 60) android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52 else android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel51
        width > 1920 -> if (fps == 60) android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel52 else android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel5
        width > 1280 -> if (fps == 60) android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel42 else android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel4
        fps == 60 -> android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel32
        else -> android.media.MediaCodecInfo.CodecProfileLevel.AVCLevel31
    }
    return HardwareVideoDecoders.supportsMode(mime, width, height, fps, androidProfile, level)
}

internal fun supportsWfdVideo(width: Int, height: Int, fps: Int): Boolean = runCatching {
    MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
        HardwareVideoDecoders.isAllowed(codec) && runCatching {
            codec.getCapabilitiesForType("video/avc").videoCapabilities
                ?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
        }.getOrDefault(false)
    }
}.getOrDefault(false)
