package com.echo.xcast.sender.capture

/** Display callbacks can precede the updated app DisplayInfo on Android 12/13. */
internal object CaptureDisplaySize {
    fun oriented(width: Int, height: Int, landscape: Boolean?): Pair<Int, Int> {
        require(width > 0 && height > 0)
        if (landscape == null) return width to height
        val longEdge = maxOf(width, height)
        val shortEdge = minOf(width, height)
        return if (landscape) longEdge to shortEdge else shortEdge to longEdge
    }
}
