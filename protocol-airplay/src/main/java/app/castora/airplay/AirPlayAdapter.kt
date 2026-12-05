package app.castora.airplay

import android.content.Context
import android.net.wifi.WifiManager
import app.castora.core.*
import kotlinx.coroutines.*
import java.util.UUID
import java.nio.ByteBuffer

internal class InstallationIdentity(val publicKey: String, val compute: (Int, ByteArray, ByteArray) -> ByteArray)

data class AirPlayBinding(val address: String, val prefix: Int, val wifi: Boolean, val name: String,
                          val uuid: UUID, val playback: UrlPlayback, val live: LivePlayback? = null,
                          val skipYoutubeAds: Boolean = false)

internal object NativeAirPlay {
    init { System.loadLibrary("castora_airplay_jni") }
    external fun open(address: String, prefix: Int, name: ByteArray, uuid: String, publicKey: String, skipYoutubeAds: Boolean): Long
    external fun pump(handle: Long, callback: AirPlayCallbacks): Boolean
    external fun close(handle: Long)
    external fun preparePlaylist(bytes: ByteArray): ByteArray?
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
                    config.uuid.toString(), identity.publicKey, config.skipYoutubeAds)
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
    private var reads: SenderReads? = null
    fun takeResource() = reads?.take()
    fun retryResources() { reads?.retry() }
    fun deliverResource(id: Long, url: ByteArray, status: Int, range: ByteArray, data: ByteArray) =
        reads?.deliver(id, url.decodeToString(), status, range.decodeToString(), data) ?: 410
    fun openLive(mirror: Boolean) = runBlocking {
        // A URL sender may disconnect after natural end without sending /stop.
        when (sessions.clock.phase) {
            MediaPhase.Ended, MediaPhase.Error -> end()
            MediaPhase.Empty -> Unit
            else -> return@runBlocking 453
        }
        live.open(mirror)
    }
    fun liveSample(format: Int, data: ByteBuffer, pts: Long, rate: Int, channels: Int) = live.sample(format,data,pts,rate,channels)
    fun liveActive() = live.active()
    fun stopLive() { runBlocking { live.end() } }
    fun flushLive() { live.flush() }
    fun liveMetadata(title: ByteArray, artist: ByteArray, artwork: ByteArray?) { live.metadata(title.decodeToString(), artist.decodeToString(), artwork) }
    fun liveProgress(position: Long, duration: Long, seekable: Boolean, revision: Long) { live.progress(position,duration,seekable,revision) }
    fun liveRemoteStatus(controls: Boolean, state: Int) = live.remoteStatus(controls, state)
    fun takeLiveCommand(seek: Boolean) = live.takeCommand(seek)
    fun ackLiveCommand(id: Long, ok: Boolean) { live.acknowledge(id,ok) }
    fun liveVolume(gain: Double) { live.volume(gain.toFloat()) }
    suspend fun shutdown() { live.end(); end() }
    fun crypto(op: Int, key: ByteArray, data: ByteArray) = identity.compute(op, key, data)
    suspend fun end() { reads?.close(); reads = null; sessions.end() }
    fun clock() = sessions.clock.nativeFields()
    fun replaceLiveAudio(address: ByteArray, format: ByteArray): Int = runBlocking {
        loadVideo(address, format, "", "", replaceAudio = true)
    }

    private suspend fun loadVideo(address: ByteArray, format: ByteArray, title: String, artist: String,
                                  replaceAudio: Boolean): Int {
        val url = address.decodeToString()
        val source = if (SenderResources.handles(url)) SenderReads() else null
        val media = UrlMedia(url, format.decodeToString(), title, artist, ContentKind.Video, source,
            NativeAirPlay::preparePlaylist)
        var yielded = false
        val result = sessions.load(media) {
            if (replaceAudio && live.active()) {
                live.end()
                yielded = true
            }
        }
        if (result == MediaAdmission.Open) {
            reads?.close()
            reads = source
            return 0
        }
        source?.close()
        if (yielded) live.open(false)
        return if (result == MediaAdmission.Busy) 409 else 422
    }

    fun command(action: Int, address: ByteArray, format: ByteArray, name: ByteArray, author: ByteArray, value: Long): Int = runBlocking {
        when (action) {
            0 -> loadVideo(address, format, name.decodeToString(), author.decodeToString(), replaceAudio = false)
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
