package app.castora.airplay

import app.castora.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.ByteBuffer

internal class LiveSessions(private val input: ReceiverInput, private val playback: LivePlayback?) {
    private var admission: Admission.Accepted? = null
    @Volatile private var output: LiveOutput? = null
    @Volatile private var lease: Lease? = null

    suspend fun open(mirror: Boolean): Int {
        val renderer = playback ?: return 501
        if (admission != null) return 453
        val kind = if (mirror) ContentKind.Mirroring else ContentKind.Audio
        val life = Lease()
        val offer = SessionOffer("AirPlay live", kind, true, if (mirror) emptySet() else setOf(SessionCommand.Seek))
        val granted = input.admit(offer, life)
        if (granted !is Admission.Accepted) return 453
        admission = granted
        lease = life
        try {
            val opened = renderer.open(granted.id, kind)
            output = opened
            life.opened.complete(opened)
            if (opened != null && life.started.await()) return 200
        } finally {
            if (!life.opened.isCompleted) life.opened.complete(null)
        }
        end()
        return 503
    }
    fun sample(format: Int, bytes: ByteBuffer, pts: Long, rate: Int, channels: Int): Boolean {
        val kind = LiveFormat.entries.getOrNull(format) ?: return false
        return output?.offer(kind, bytes, pts, rate, channels) == true
    }
    fun flush() = output?.flush()
    fun metadata(title: String, artist: String, artwork: ByteArray?) = output?.metadata(title,artist,artwork)
    fun progress(position: Long, duration: Long, seekable: Boolean) = output?.progress(position,duration,seekable)
    fun volume(gain: Float) = output?.volume(gain)
    fun active() = output != null
    suspend fun end() { admission?.end(); admission = null; output = null; lease = null }

    private inner class Lease : ProtocolSession {
        val opened = CompletableDeferred<LiveOutput?>()
        val started = CompletableDeferred<Boolean>()
        override suspend fun run(events: SessionEvents) {
            val stream = opened.await() ?: return
            var sequence = 1L
            val connected = events.report(sequence, SessionEvent.Connected)
            started.complete(connected)
            if (!connected) return
            stream.clock.map { it.phase }.distinctUntilChanged().collect {
                val phase = when (it) {
                    MediaPhase.Playing -> PlaybackState.Playing
                    MediaPhase.Paused -> PlaybackState.Paused
                    MediaPhase.Error -> PlaybackState.Failed
                    else -> PlaybackState.Buffering
                }
                events.report(++sequence, SessionEvent.Playback(phase))
            }
        }
        override suspend fun control(command: SessionCommand, positionMs: Long?): Boolean = false
        override suspend fun close() {
            started.complete(false)
            val stream = opened.await()
            if (output === stream) output = null
            stream?.close()
        }
    }
}
