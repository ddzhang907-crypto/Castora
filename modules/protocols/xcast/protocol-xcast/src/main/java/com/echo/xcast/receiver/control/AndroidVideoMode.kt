package com.echo.xcast.receiver.control

import android.media.MediaCodecInfo.CodecProfileLevel
import com.echo.xcast.wire.VideoMode

internal fun VideoMode.androidProfile() = if (mime == "video/hevc") CodecProfileLevel.HEVCProfileMain else CodecProfileLevel.AVCProfileBaseline
internal fun VideoMode.androidLevel(): Int = if (mime == "video/hevc") when (level) {
    120 -> CodecProfileLevel.HEVCMainTierLevel4
    123 -> CodecProfileLevel.HEVCMainTierLevel41
    150 -> CodecProfileLevel.HEVCMainTierLevel5
    153 -> CodecProfileLevel.HEVCMainTierLevel51
    else -> error("Unsupported HEVC level")
} else when (level) {
    31 -> CodecProfileLevel.AVCLevel31
    32 -> CodecProfileLevel.AVCLevel32
    40 -> CodecProfileLevel.AVCLevel4
    42 -> CodecProfileLevel.AVCLevel42
    51 -> CodecProfileLevel.AVCLevel51
    52 -> CodecProfileLevel.AVCLevel52
    else -> error("Unsupported AVC level")
}
