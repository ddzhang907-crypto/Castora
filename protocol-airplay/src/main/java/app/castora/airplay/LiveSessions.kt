package app.castora.airplay

import app.castora.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong

internal class LiveSessions(private val input: ReceiverInput, private val playback: LivePlayback?) {
    private var admission: Admission.Accepted? = null
    @Volatile private var output: LiveOutput? = null
    @Volatile private var lease: Lease? = null
    private val commandIds = AtomicLong()
    private class Pending(val id: Long, val revision: Long, val position: Long, val command: SessionCommand) {
        val reply = CompletableDeferred<Boolean>()
        var sent = false
    }

    suspend fun open(mirror: Boolean): Int {
        val renderer = playback ?: return 501
        if (admission != null) return 453
        val kind = if (mirror) ContentKind.Mirroring else ContentKind.Audio
        val life = Lease()
        val offer = SessionOffer("AirPlay live", kind, true, emptySet())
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
        if (lease?.sourcePaused == true) return true
        return output?.offer(kind, bytes, pts, rate, channels) == true
    }
    fun flush() = output?.flush()
    fun metadata(title: String, artist: String, artwork: ByteArray?) = output?.metadata(title,artist,artwork)
    fun progress(position: Long, duration: Long, seekable: Boolean, revision: Long) {
        lease?.updateTrack(revision, if (seekable) duration else -1)
        output?.progress(position,duration,seekable)
    }
    fun remoteStatus(controls: Boolean, state: Int) {
        val active = lease ?: return
        if (state == 3 && !active.sourcePaused) output?.flush()
        active.sourcePaused = state == 3
        active.updateToggle(controls)
    }
    fun takeCommand(seek: Boolean) = lease?.take(seek)
    fun acknowledge(id: Long, ok: Boolean) { lease?.acknowledge(id,ok) }
    fun volume(gain: Float) = output?.volume(gain)
    fun active() = output != null
    suspend fun end() { admission?.end(); admission = null; output = null; lease = null }

    private inner class Lease : ProtocolSession {
        val opened = CompletableDeferred<LiveOutput?>()
        val started = CompletableDeferred<Boolean>()
        private val pending = AtomicReference<Pending?>()
        private val controls = MutableStateFlow(emptySet<SessionCommand>())
        @Volatile var sourcePaused = false
        @Volatile private var track = 0L
        @Volatile private var limit = -1L
        fun updateTrack(revision: Long, duration: Long) {
            val old = pending.get()
            if (old != null && (old.revision != revision || (old.command == SessionCommand.Seek && duration < 0)))
                old.reply.complete(false)
            track = revision; limit = duration
            controls.update { if (duration >= 0) it + SessionCommand.Seek else it - SessionCommand.Seek }
        }
        fun updateToggle(enabled: Boolean) {
            val toggles = setOf(SessionCommand.Pause, SessionCommand.Resume)
            controls.update { if (enabled) it + toggles else it - toggles }
            if (!enabled) pending.get()?.takeIf { it.command != SessionCommand.Seek }?.reply?.complete(false)
        }
        fun take(seek: Boolean): LongArray? {
            val p = pending.get() ?: return null
            if (p.sent || p.reply.isCompleted || seek != (p.command == SessionCommand.Seek)) return null
            p.sent = true
            val kind = when (p.command) { SessionCommand.Seek -> 0L; SessionCommand.Pause -> 1L; SessionCommand.Resume -> 2L }
            return longArrayOf(p.id, p.revision, p.position, kind)
        }
        fun acknowledge(id: Long, ok: Boolean) {
            pending.get()?.takeIf { it.id == id }?.reply?.complete(ok)
        }
        override suspend fun run(events: SessionEvents) {
            val stream = opened.await() ?: return
            var sequence = 1L
            val connected = events.report(sequence, SessionEvent.Connected)
            started.complete(connected)
            if (!connected) return
            val playbackEvents = stream.clock.map { it.phase }.distinctUntilChanged().map {
                val phase = when (it) {
                    MediaPhase.Playing -> PlaybackState.Playing
                    MediaPhase.Paused -> PlaybackState.Paused
                    MediaPhase.Error -> PlaybackState.Failed
                    else -> PlaybackState.Buffering
                }
                SessionEvent.Playback(phase)
            }
            merge(playbackEvents, controls.map { SessionEvent.Controls(it) }).collect { events.report(++sequence, it) }
        }
        override suspend fun control(command: SessionCommand, positionMs: Long?): Boolean {
            if (command !in controls.value) return false
            if (command == SessionCommand.Seek && (positionMs == null || positionMs !in 0..limit)) return false
            val p = Pending(commandIds.incrementAndGet(), track, positionMs ?: 0, command)
            if (!pending.compareAndSet(null,p)) return false
            return try { withTimeoutOrNull(2200) { p.reply.await() } == true }
            finally { pending.compareAndSet(p,null) }
        }
        override suspend fun close() {
            updateTrack(0,-1)
            updateToggle(false)
            started.complete(false)
            val stream = opened.await()
            if (output === stream) output = null
            stream?.close()
        }
    }
}
