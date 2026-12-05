package app.castora.core

import kotlinx.coroutines.flow.StateFlow

/** Supplies sender-owned HLS resources on the player's loader thread. close() cancels outstanding reads. */
interface SenderResources : AutoCloseable {
    fun read(uri: String, position: Long, length: Long): ByteArray
    companion object {
        fun handles(uri: String) = uri.startsWith("mlhls://") || uri.startsWith("nfhls://")
    }
}

data class UrlMedia(val uri: String, val mime: String, val title: String, val artist: String, val kind: ContentKind,
                    val resources: SenderResources? = null, val preparePlaylist: ((ByteArray) -> ByteArray?)? = null)
enum class MediaPhase { Empty, Stopped, Buffering, Playing, Paused, Error, Ended }
data class MediaClock(
    val phase: MediaPhase = MediaPhase.Empty, val durationMs: Long = -1, val positionMs: Long = 0,
    val volume: Int = 100, val muted: Boolean = false, val seekable: Boolean = false,
)

/** One lease per admitted URL transport. Media bytes and platform surfaces stay with the renderer. */
interface UrlPlayback {
    val activeId: SessionId?
    val clock: StateFlow<MediaClock>
    fun accepts(uri: String): Boolean
    suspend fun open(id: SessionId, media: UrlMedia): Boolean
    suspend fun control(id: SessionId, command: SessionCommand, positionMs: Long?): Boolean
    suspend fun level(id: SessionId?, volume: Int?, muted: Boolean?): Boolean
    suspend fun close(id: SessionId)
}

/** Low-rate scalar clock shared by the native media control bridges. */
fun MediaClock.nativeFields() = longArrayOf(phase.ordinal.toLong(), durationMs, positionMs, volume.toLong(),
    if (muted) 1 else 0, if (seekable) 1 else 0)
