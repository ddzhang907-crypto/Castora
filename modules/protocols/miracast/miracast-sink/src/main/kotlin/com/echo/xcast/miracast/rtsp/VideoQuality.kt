package com.echo.xcast.miracast.rtsp

enum class VideoQuality {
    CLEAR, NORMAL, SMOOTH;
    fun allows(width: Int, height: Int, fps: Int): Boolean =
        maxOf(width, height) <= (if (this == SMOOTH) 1280 else 1920) &&
            minOf(width, height) <= (if (this == SMOOTH) 720 else 1080) && fps in 1..60
}
