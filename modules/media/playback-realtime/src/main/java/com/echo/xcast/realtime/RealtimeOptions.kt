package com.echo.xcast.realtime

/** TextureView is the portable multi-window default; explicit types remain for device comparisons. */
data class RealtimeOptions(
    val videoLowLatency: Boolean = false,
    val surface: VideoSurface = VideoSurface.TEXTURE,
    val audio: AudioOutput = AudioOutput.AUDIO_TRACK,
    /** Container sources can wait seconds for IDR; configure hardware while waiting for it. */
    val prepareVideoOnFormat: Boolean = false,
    /** Live containers prefer bounded PCM latency over retaining a recovered network burst. */
    val audioCatchUp: Boolean = false,
    /** Enabled by unprotected container playback; elementary AirPlay/XCast streams stay direct. */
    val contentAdaptation: Boolean = false,
    val contentDetection: Boolean = true,
    val secureSurface: Boolean = false,
    /** Back off only when neither codec nor sample/PCM processing made progress. */
    val codecIdlePollMs: Long = 1,
) {
    init {
        require(!secureSurface || surface == VideoSurface.SURFACE && !contentAdaptation)
        require(codecIdlePollMs in 1..3)
    }
    enum class VideoSurface { AUTO, TEXTURE, SURFACE }
    enum class AudioOutput { AUDIO_TRACK, OBOE }
}
