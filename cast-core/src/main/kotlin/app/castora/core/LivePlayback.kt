package app.castora.core

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.StateFlow

/** Encoded samples stay outside receiver state. The borrowed buffer is valid only during offer(). */
enum class LiveFormat { AvcConfig, Avc, Pcm16, AacLc, AacEld }
interface LiveOutput {
    val clock: StateFlow<MediaClock>
    fun offer(format: LiveFormat, bytes: ByteBuffer, timestampUs: Long, sampleRate: Int, channels: Int): Boolean
    fun flush()
    fun metadata(title: String?, artist: String?, artwork: ByteArray?)
    fun progress(positionMs: Long, durationMs: Long, seekable: Boolean)
    fun volume(gain: Float)
    suspend fun close()
}
fun interface LivePlayback {
    suspend fun open(id: SessionId, kind: ContentKind): LiveOutput?
}
