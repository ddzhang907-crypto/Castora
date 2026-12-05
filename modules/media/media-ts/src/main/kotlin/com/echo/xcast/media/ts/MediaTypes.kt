package com.echo.xcast.media.ts

enum class AudioMode { AAC, LPCM, NONE }
enum class Track { VIDEO, AUDIO }
data class EncodedAccessUnit(val track: Track, val bytes: ByteArray, val ptsUs: Long, val keyFrame: Boolean = false)
