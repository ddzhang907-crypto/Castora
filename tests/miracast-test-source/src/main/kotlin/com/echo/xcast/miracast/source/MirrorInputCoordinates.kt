package com.echo.xcast.miracast.source

/** Inverse of Android's aspect-preserving display mirror. Black bars are not interactive. */
object MirrorInputCoordinates {
    fun map(x: Int, y: Int, encodedWidth: Int, encodedHeight: Int, displayWidth: Int, displayHeight: Int): Pair<Float, Float>? {
        require(encodedWidth > 0 && encodedHeight > 0 && displayWidth > 0 && displayHeight > 0)
        if (x !in 0 until encodedWidth || y !in 0 until encodedHeight) return null
        val scale = minOf(encodedWidth.toFloat() / displayWidth, encodedHeight.toFloat() / displayHeight)
        val left = (encodedWidth - displayWidth * scale) / 2f
        val top = (encodedHeight - displayHeight * scale) / 2f
        val px = (x - left) / scale
        val py = (y - top) / scale
        return if (px >= 0 && px < displayWidth && py >= 0 && py < displayHeight) px to py else null
    }
}
