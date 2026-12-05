package com.echo.xcast.ui.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Coordinates in the decoder's visible image, before the SurfaceTexture transform. */
data class ContentRect(val left: Float = 0f, val top: Float = 0f, val right: Float = 1f, val bottom: Float = 1f) {
    init { require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
        left >= 0f && top >= 0f && right <= 1f && bottom <= 1f && left < right && top < bottom) }
    companion object { val FULL = ContentRect() }
}

data class ContentGeometry(val width: Int = 0, val height: Int = 0,
    val content: ContentRect = ContentRect.FULL, val autoFitSupported: Boolean = false) {
    val aspect: Float get() = if (width > 0 && height > 0)
        width * (content.right - content.left) / (height * (content.bottom - content.top)) else 16f / 9f
    companion object { val UNKNOWN: StateFlow<ContentGeometry> = MutableStateFlow(ContentGeometry()) }
}

/** Multi-window is a presentation fact, independent of protocol and decoder ownership. */
data class SurfacePresentation(val multiWindow: Boolean = false, val autoFit: Boolean = true,
    val detectContent: Boolean = false)
