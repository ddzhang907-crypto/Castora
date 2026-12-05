package app.castora.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class MediaAdmission { Open, Busy, Unavailable }

/** A serialized protocol endpoint owns its admitted session and sees only that session's renderer clock. */
class UrlSessions(private val input: ReceiverInput, private val player: UrlPlayback, private val key: String) {
    private var current: Admission.Accepted? = null
    val clock: MediaClock get() = if (player.activeId == current?.id) player.clock.value else MediaClock()
    suspend fun load(media: UrlMedia): MediaAdmission = load(media) {}
    suspend fun load(media: UrlMedia, beforeOpen: suspend () -> Unit): MediaAdmission {
        if (!(media.resources != null && SenderResources.handles(media.uri)) && !player.accepts(media.uri))
            return MediaAdmission.Unavailable
        end()
        val lease = Lease(player)
        val commands = if (media.kind == ContentKind.Image) setOf(SessionCommand.Resume) else SessionCommand.entries.toSet()
        val admission = input.admit(SessionOffer(key, media.kind, media.kind != ContentKind.Image, commands), lease)
        if (admission !is Admission.Accepted) return MediaAdmission.Busy
        lease.id.complete(admission.id)
        current = admission
        var connected = false
        try {
            beforeOpen()
            if (player.open(admission.id, media)) {
                lease.opened.complete(Unit)
                connected = lease.connected.await()
            }
            return if (connected) MediaAdmission.Open else MediaAdmission.Unavailable
        } finally {
            if (!connected) withContext(NonCancellable) { end() }
        }
    }
    suspend fun control(cmd: SessionCommand, position: Long? = null) =
        current?.control(cmd, position) ?: ControlResult.NoSession
    suspend fun level(volume: Int?, muted: Boolean?) =
        player.level(current?.id.takeIf { player.activeId != null }, volume, muted)
    suspend fun end() { current?.end(); current = null }
    private class Lease(val player: UrlPlayback) : ProtocolSession {
        val id = CompletableDeferred<SessionId>()
        val opened = CompletableDeferred<Unit>()
        val connected = CompletableDeferred<Boolean>()
        @OptIn(ExperimentalCoroutinesApi::class)
        override suspend fun run(events: SessionEvents) {
            opened.await()
            var seq = 1L
            connected.complete(events.report(seq, SessionEvent.Connected))
            player.clock.map { it.phase }.distinctUntilChanged().transformLatest { phase ->
                val state = when (phase) {
                    MediaPhase.Buffering -> PlaybackState.Buffering
                    MediaPhase.Playing -> PlaybackState.Playing
                    MediaPhase.Paused -> PlaybackState.Paused
                    MediaPhase.Stopped -> PlaybackState.Prepared
                    MediaPhase.Ended -> PlaybackState.Ended
                    MediaPhase.Error -> PlaybackState.Failed
                    MediaPhase.Empty -> return@transformLatest
                }
                events.report(++seq, SessionEvent.Playback(state))
                if (phase in setOf(MediaPhase.Ended, MediaPhase.Error, MediaPhase.Stopped)) {
                    delay(90_000)
                    emit(Unit)
                }
            }.first()
        }
        override suspend fun control(command: SessionCommand, positionMs: Long?) = player.control(id.await(), command, positionMs)
        override suspend fun close() {
            connected.complete(false)
            player.close(id.await())
        }
    }
}
