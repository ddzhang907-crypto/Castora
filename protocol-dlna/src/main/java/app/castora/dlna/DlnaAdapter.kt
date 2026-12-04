package app.castora.dlna

import android.content.Context
import android.net.wifi.WifiManager
import app.castora.core.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class Lan(val address: String, val prefix: Int, val wifi: Boolean)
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
        input.recoverNetworkListener { runListener(input) }
    }
    private suspend fun runListener(input: ReceiverInput) = coroutineScope {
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

// Only the serialized native pump invokes these callbacks.
internal class DlnaCallbacks(input: ReceiverInput, player: UrlPlayback) {
    private val sessions = UrlSessions(input, player, "AVTransport:0")
    fun clock() = sessions.clock.nativeFields()
    suspend fun end() = sessions.end()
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
                when (sessions.load(UrlMedia(address.decodeToString(), mime, name.decodeToString(), author.decodeToString(), kind))) {
                    MediaAdmission.Open -> 0
                    MediaAdmission.Busy -> 705
                    MediaAdmission.Unavailable -> 716
                }
            }
            1, 2, 4 -> {
                val cmd = when (action) { 1 -> SessionCommand.Resume; 2 -> SessionCommand.Pause; else -> SessionCommand.Seek }
                when (sessions.control(cmd, value.takeIf { action == 4 })) {
                    ControlResult.Accepted -> 0
                    ControlResult.Unsupported -> if (action == 4) 710 else 701
                    else -> 701
                }
            }
            3 -> { end(); 0 }
            5, 6 -> if (sessions.level(value.toInt().takeIf { action == 5 }, (value != 0L).takeIf { action == 6 })) 0 else 705
            else -> 401
        }
    }
}
