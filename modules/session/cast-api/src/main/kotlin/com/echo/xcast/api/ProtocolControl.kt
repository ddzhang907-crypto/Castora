package com.echo.xcast.api

/** Sender observations, distinct from decoder capabilities and command acceptance. */
data class ProtocolPlayback(
    val revision: Long,
    val trackVersion: Long,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val playback: PlaybackState? = null,
    val canPause: Boolean = false,
    val canSeek: Boolean = false,
)

/** Optional source-side controls. Implementation must bound IO and preserve captured identity. */
fun interface ProtocolControlPort {
    suspend fun execute(session: CastSession, command: CastCommand): CommandResult
}
