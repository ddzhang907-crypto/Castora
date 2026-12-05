package com.echo.xcast.ui.api

import android.graphics.drawable.Drawable
import com.echo.xcast.api.*
import kotlinx.coroutines.flow.StateFlow

/** Shared decoding service. Implementations own caching; views never own source resources. */
fun interface ImageContentLoader {
    suspend fun load(input: MediaInput, cacheKey: String, width: Int, height: Int): Drawable
}

data class MusicPresentationState(
    val version: Long = 0,
    val metadata: MediaMetadata = MediaMetadata(),
    val playback: PlaybackState = PlaybackState.PREPARING,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
)

/** Read on the host's main dispatcher. A native audio backend can implement the same port. */
interface MusicPresentation {
    val state: StateFlow<MusicPresentationState>
    fun positionMs(): Long
}
