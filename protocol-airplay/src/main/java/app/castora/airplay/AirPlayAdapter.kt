package app.castora.airplay

import android.content.Context
import android.net.wifi.WifiManager
import app.castora.core.*
import kotlinx.coroutines.*
import java.util.UUID
import java.nio.ByteBuffer

internal class InstallationIdentity(val publicKey: String, val compute: (Int, ByteArray, ByteArray) -> ByteArray)

data class AirPlayBinding(val address: String, val prefix: Int, val wifi: Boolean, val name: String,
                          val uuid: UUID, val playback: UrlPlayback, val live: LivePlayback? = null)

internal object NativeAirPlay {
    init { System.loadLibrary("castora_airplay_jni") }
    external fun open(address: String, prefix: Int, name: ByteArray, uuid: String, publicKey: String): Long
    external fun pump(handle: Long, callback: AirPlayCallbacks): Boolean
    external fun close(handle: Long)
}

class AirPlayAdapter(context: Context, private val binding: () -> AirPlayBinding?) : ProtocolAdapter {
    override val protocol = CastProtocol.AirPlay
    private val app = context.applicationContext
    private val wifi = app.getSystemService(WifiManager::class.java)
    private val identity by lazy { loadIdentity(app) }
    override suspend fun listen(input: ReceiverInput) = withContext(Dispatchers.IO) {
        input.recoverNetworkListener {
            val config = checkNotNull(binding())
            val lock = if (config.wifi) wifi?.createMulticastLock("Castora AirPlay discovery") else null
            lock?.acquire()
            try {
                val native = NativeAirPlay.open(config.address, config.prefix, config.name.encodeToByteArray(),
                    config.uuid.toString(), identity.publicKey)
                val callbacks = AirPlayCallbacks(UrlSessions(input, config.playback, "AirPlay URL"), identity,
                    LiveSessions(input, config.live))
                try {
                    var ready = false
                    while (isActive) {
                        val listening = NativeAirPlay.pump(native, callbacks)
                        if (listening && !ready) input.ready()
                        if (!listening && ready) input.interrupted()
                        ready = listening
                    }
                } finally {
                    NativeAirPlay.close(native)
                    withContext(NonCancellable) { callbacks.shutdown() }
                }
            } finally { if (lock?.isHeld == true) lock.release() }
        }
    }
}

internal class AirPlayCallbacks(private val sessions: UrlSessions, private val identity: InstallationIdentity, private val live: LiveSessions) {
    fun openLive(mirror: Boolean) = runBlocking { live.open(mirror) }
    fun liveSample(format: Int, data: ByteBuffer, pts: Long, rate: Int, channels: Int) = live.sample(format,data,pts,rate,channels)
    fun liveActive() = live.active()
    fun stopLive() { runBlocking { live.end() } }
    fun flushLive() { live.flush() }
    suspend fun shutdown() { live.end(); end() }
    fun crypto(op: Int, key: ByteArray, data: ByteArray) = identity.compute(op, key, data)
    suspend fun end() = sessions.end()
    fun clock() = sessions.clock.nativeFields()
    fun command(action: Int, address: ByteArray, format: ByteArray, name: ByteArray, author: ByteArray, value: Long): Int = runBlocking {
        when (action) {
            0 -> when (sessions.load(UrlMedia(address.decodeToString(), format.decodeToString(), name.decodeToString(),
                author.decodeToString(), ContentKind.Video))) {
                MediaAdmission.Open -> 0
                MediaAdmission.Busy -> 409
                MediaAdmission.Unavailable -> 422
            }
            1, 2, 4 -> {
                val cmd = when (action) { 1 -> SessionCommand.Resume; 2 -> SessionCommand.Pause; else -> SessionCommand.Seek }
                when (sessions.control(cmd, value.takeIf { action == 4 })) {
                    ControlResult.Accepted -> 0
                    ControlResult.NoSession -> 410
                    else -> 409
                }
            }
            3 -> { end(); 0 }
            else -> 501
        }
    }
}
