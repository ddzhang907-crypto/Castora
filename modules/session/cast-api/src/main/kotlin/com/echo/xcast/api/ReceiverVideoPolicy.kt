package com.echo.xcast.api

/** User intent, captured once for each new mirror connection. Never a hardware capability. */
data class ReceiverVideoPolicy(
    val quality: ReceiverVideoQuality = ReceiverVideoQuality.NORMAL,
    val hevcEnabled: Boolean = false,
    val uhdEnabled: Boolean = false,
) {
    val width: Int get() = when {
        quality == ReceiverVideoQuality.SMOOTH -> 1280
        quality == ReceiverVideoQuality.CLEAR && uhdEnabled -> 3840
        else -> 1920
    }
    val height: Int get() = when {
        quality == ReceiverVideoQuality.SMOOTH -> 720
        quality == ReceiverVideoQuality.CLEAR && uhdEnabled -> 2160
        else -> 1080
    }
    fun allows(mime: String, width: Int, height: Int, fps: Int): Boolean =
        (mime == "video/avc" || hevcEnabled && mime == "video/hevc") &&
            width > 0 && height > 0 && maxOf(width, height) <= this.width &&
            minOf(width, height) <= this.height && fps in 1..60
}
