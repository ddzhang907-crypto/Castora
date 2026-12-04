package app.castora.dlna

import android.content.Context
import android.net.Network
import android.net.wifi.WifiManager
import app.castora.core.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class Lan(val network: Network, val address: String, val prefix: Int, val wifi: Boolean)
data class DlnaBinding(val lan: Lan, val name: String, val uuid: UUID, val playback: UrlPlayback)

internal object NativeDlna {
    init { System.loadLibrary("castora_dlna_jni") }
    external fun open(address: String, prefix: Int, name: ByteArray, uuid: String): Long
    external fun pump(handle: Long, callbacks: DlnaCallbacks)
    external fun close(handle: Long)
}

class DlnaAdapter(context: Context, private val binding: () -> DlnaBinding?) : ProtocolAdapter {
    override val protocol = CastProtocol.Dlna
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    override suspend fun listen(input: ReceiverInput) = withContext(Dispatchers.IO) {
        val bound = checkNotNull(binding())
        val lock = if (bound.lan.wifi) wifi?.createMulticastLock("Castora discovery") else null
        lock?.acquire()
        try {
            val handle = NativeDlna.open(bound.lan.address, bound.lan.prefix, bound.name.encodeToByteArray(), bound.uuid.toString())
            val callbacks = DlnaCallbacks(input, bound.playback)
            try {
                input.ready()
                while (isActive) NativeDlna.pump(handle, callbacks)
            } finally {
                NativeDlna.close(handle)
                withContext(NonCancellable) { callbacks.end() }
            }
        } finally { if (lock?.isHeld == true) lock.release() }
    }
}

// The native control pump is the sole caller. Commands return after admission or player acknowledgement.
internal class DlnaCallbacks(private val input: ReceiverInput, private val player: UrlPlayback) {
    private var current: Admission.Accepted? = null
    fun clock(): LongArray = player.clock.value.run {
        longArrayOf(phase.ordinal.toLong(), durationMs, positionMs, volume.toLong(), if (muted) 1 else 0, if (seekable) 1 else 0)
    }
    suspend fun end() { current?.end(); current = null }
    fun command(action: Int, address: ByteArray, format: ByteArray, name: ByteArray, author: ByteArray, value: Long): Int = runBlocking {
        when (action) {
            0 -> {
                val mime = format.decodeToString()
                val kind = when (mime) {
                    "image/jpeg", "image/png" -> ContentKind.Image
                    "audio/mpeg", "audio/wav", "audio/x-wav", "audio/mp4", "audio/aac" -> ContentKind.Audio
                    "", "video/mp4", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> ContentKind.Video
                    else -> return@runBlocking 714
                }
                val item = UrlMedia(address.decodeToString(), mime, name.decodeToString(), author.decodeToString(), kind)
                if (!player.accepts(item.uri)) return@runBlocking 716
                val capabilities = if (kind == ContentKind.Image) setOf(SessionCommand.Resume) else SessionCommand.entries.toSet()
                end()
                val owner = Lease(player)
                val a = input.admit(SessionOffer("AVTransport:0", kind, kind != ContentKind.Image, capabilities), owner)
                if (a !is Admission.Accepted) return@runBlocking 705
                owner.id.complete(a.id)
                current = a
                if (!player.open(a.id, item)) { end(); return@runBlocking 716 }
                owner.opened.complete(Unit)
                if (owner.connected.await()) 0 else 701
            }
            1, 2, 4 -> {
                val a = current ?: return@runBlocking 701
                val command = when (action) { 1 -> SessionCommand.Resume; 2 -> SessionCommand.Pause; else -> SessionCommand.Seek }
                when (a.control(command, value.takeIf { action == 4 })) {
                    ControlResult.Accepted -> 0
                    ControlResult.Unsupported -> if (action == 4) 710 else 701
                    else -> 701
                }
            }
            3 -> { end(); 0 }
            5, 6 -> { player.level(value.toInt().takeIf { action == 5 }, (value != 0L).takeIf { action == 6 }); 0 }
            else -> 401
        }
    }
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
