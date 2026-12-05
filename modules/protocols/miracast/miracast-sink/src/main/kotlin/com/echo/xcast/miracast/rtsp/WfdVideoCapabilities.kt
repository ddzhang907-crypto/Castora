package com.echo.xcast.miracast.rtsp

import com.echo.xcast.miracast.rtsp.VideoQuality

/** CEA progressive modes; the native byte encodes (CEA index << 3) | CEA type (0). */
class WfdVideoCapabilities(quality: VideoQuality,
    supported: (Int, Int, Int) -> Boolean = { _, _, _ -> true },
    hevc: Boolean = false, uhd: Boolean = false,
    codecSupported: (String, Int, Int, Int, Int) -> Boolean = { _, _, _, _, _ -> false }) {
    constructor(quality: VideoQuality, supported: (Int, Int, Int) -> Boolean) :
        this(quality, supported, false, false, { _, _, _, _, _ -> false })
    private data class Mode(val index: Int, val width: Int, val height: Int, val fps: Int)
    private val modes = listOf(Mode(0, 640, 480, 60), Mode(5, 1280, 720, 30),
        Mode(6, 1280, 720, 60), Mode(7, 1920, 1080, 30), Mode(8, 1920, 1080, 60))
        .filter { quality.allows(it.width, it.height, it.fps) && supported(it.width, it.height, it.fps) }
    val ceaMask = modes.fold(0L) { mask, mode -> mask or (1L shl mode.index) }
    val extended = com.echo.xcast.miracast.wire.ExtendedVideoFormats(buildList {
        val sizes = listOf(640 to 480, 1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160)
        for (mime in listOf("video/avc", "video/hevc")) {
            if (mime == "video/hevc" && !hevc) continue
            for (profile in if (mime == "video/hevc") listOf(1) else listOf(1, 2))
                for ((w, h) in sizes) for (fps in listOf(30, 60)) {
                    if (w == 640 && fps != 60) continue
                    val allowed = if (w > 1920) uhd && quality == VideoQuality.CLEAR else quality.allows(w, h, fps)
                    // WFD VESA p60 support also requires the corresponding p30 mode.
                    if (w == 2560 && fps == 60 && none {
                        it.mime == mime && it.profile == profile && it.width == w && it.height == h && it.fps == 30
                    }) continue
                    if (allowed && codecSupported(mime, profile, w, h, fps))
                        add(com.echo.xcast.miracast.wire.WfdVideoMode(mime, profile, w, h, fps))
                }
        }
    })
    fun dimensions(mask: Long): Pair<Int, Int>? = modes.singleOrNull { mask == 1L shl it.index }?.let { it.width to it.height }
    fun native(prefer720: Boolean): String {
        val selected = (if (prefer720) modes.firstOrNull { it.index == 5 } else null)
            ?: requireNotNull(modes.lastOrNull()) { "No hardware WFD video mode" }
        return (selected.index shl 3).toString(16).padStart(2, '0')
    }
}
