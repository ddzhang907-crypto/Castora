package com.echo.xcast.sender.api

import kotlinx.coroutines.flow.StateFlow

enum class MediaKind { VIDEO, MUSIC, PHOTO }
data class MediaEntry(val uri: String, val title: String, val mime: String, val kind: MediaKind,
    val durationMs: Long = 0, val artist: String = "", val album: String = "",
    /** Capture or file modification time in epoch milliseconds; zero when unavailable. */
    val timestampMs: Long = 0)
data class SenderDevice(val id: String, val name: String, val address: String,
    val description: String = "", val mirrorPort: Int? = null)
enum class CastPhase { IDLE, PREPARING, PLAYING, PAUSED, ENDED, STOPPING, FAILED }
data class RemotePlayback(val phase: CastPhase, val uri: String = "", val positionMs: Long = 0,
    val durationMs: Long = 0, val volume: Int = 100, val muted: Boolean = false,
    val canPause: Boolean = false, val canSeek: Boolean = false,
    val canVolume: Boolean = false, val canMute: Boolean = false)
data class SenderSnapshot(val generation: Long = 0, val phase: CastPhase = CastPhase.IDLE,
    val device: SenderDevice? = null, val queue: List<MediaEntry> = emptyList(), val index: Int = 0,
    val remote: RemotePlayback? = null, val message: String = "", val slideshow: Boolean = false,
    val intervalSeconds: Int = 5, val loop: Boolean = false) {
    val item get() = queue.getOrNull(index)
    val active get() = phase in setOf(CastPhase.PREPARING, CastPhase.PLAYING, CastPhase.PAUSED, CastPhase.ENDED, CastPhase.STOPPING)
}
interface MediaCatalog {
    suspend fun list(kind: MediaKind, offset: Int = 0, limit: Int = 100): List<MediaEntry>
    suspend fun inspect(uri: String, kind: MediaKind): MediaEntry
    suspend fun thumbnail(item: MediaEntry): ByteArray?
}
interface MediaLease : AutoCloseable { val url: String; val item: MediaEntry; val artworkUrl: String? get() = null }
interface MediaPublisher { suspend fun publish(item: MediaEntry, device: SenderDevice): MediaLease }
interface RendererControl {
    suspend fun prepare(device: SenderDevice)
    suspend fun setMedia(device: SenderDevice, lease: MediaLease)
    suspend fun play(device: SenderDevice)
    suspend fun pause(device: SenderDevice)
    suspend fun stop(device: SenderDevice)
    suspend fun seek(device: SenderDevice, positionMs: Long)
    suspend fun volume(device: SenderDevice, value: Int)
    suspend fun mute(device: SenderDevice, value: Boolean)
    suspend fun query(device: SenderDevice): RemotePlayback
}
interface SenderController {
    val state: StateFlow<SenderSnapshot>
    suspend fun start(device: SenderDevice, queue: List<MediaEntry>, index: Int = 0, resume: Boolean = false)
    suspend fun stop(expected: Long)
    suspend fun playPause(expected: Long)
    suspend fun next(expected: Long, direction: Int)
    suspend fun seek(expected: Long, positionMs: Long)
    suspend fun volume(expected: Long, value: Int)
    suspend fun mute(expected: Long, value: Boolean)
    suspend fun slideshow(expected: Long, enabled: Boolean, seconds: Int = 5, loop: Boolean = false)
}
