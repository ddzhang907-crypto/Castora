package app.castora.receiver

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import app.castora.core.CastProtocol
import app.castora.core.ReceiverState
import com.echo.xcast.api.RenderCapacity
import com.echo.xcast.common.android.AndroidLogSink
import com.echo.xcast.common.android.LanEndpoint
import com.echo.xcast.receiver.UdpXCastAdvertiser
import com.echo.xcast.receiver.XCastProtocolAdapter
import com.echo.xcast.realtime.RealtimePlaybackFactory
import com.echo.xcast.realtime.RealtimeOptions
import com.echo.xcast.render.AndroidAudioFocusDriver
import com.echo.xcast.render.RenderAudioFocus
import com.echo.xcast.webcast.api.WebcastStreams
import com.echo.xcast.webcast.protocol.WebcastGuide
import com.echo.xcast.webcast.protocol.WebcastProtocolAdapter
import com.echo.xcast.webrtc.WebRtcPlaybackFactory
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal const val MIRROR_LIMIT = 2

internal class MirrorReceiving(app: Context, scope: CoroutineScope, identity: String, route: StateFlow<ReceiverNetwork>) {
    private val focus = RenderAudioFocus(AndroidAudioFocusDriver(app))
    private val links = route.map { r -> r.lan?.let { lan ->
        val iface = NetworkInterface.getByInetAddress(InetAddress.getByName(lan.address))
        iface?.let { LanEndpoint(it.name, lan.address, r.network?.networkHandle, lan.wifi) }
    } }.distinctUntilChanged().flowOn(Dispatchers.IO)
    private val bind: (LanEndpoint, DatagramSocket) -> Unit = { endpoint, socket ->
        endpoint.networkId?.let { handle ->
            val network = route.value.network
            if (network == null || network.networkHandle != handle) throw java.io.IOException("LAN changed during socket setup")
            network.bindSocket(socket)
        }
    }
    private val name = app.deviceIdentity().deviceName ?: "Castora"
    private val capacity = MutableStateFlow(RenderCapacity(MIRROR_LIMIT, MIRROR_LIMIT))
    val display = platformDisplay(app, name, scope, capacity, focus)
    private val wire = XCastProtocolAdapter(scope, links, identity, name, UdpXCastAdvertiser(scope, bind, AndroidLogSink),
        AndroidLogSink, bind, inputContext = app)
    val remoteInput get() = wire.remoteInput
    private val realTime = RealtimePlaybackFactory(wire.samples, AndroidLogSink, focus,
        RealtimeOptions(videoLowLatency = true, audio = RealtimeOptions.AudioOutput.OBOE, audioCatchUp = true))
    private val local = MirrorAdapter(CastProtocol.XCast, wire, realTime, realTime)
    private val streams = WebcastStreams(MIRROR_LIMIT)
    private val rtc = WebRtcPlaybackFactory(app, scope, streams, focus)
    val web = BuildConfig.WEB_ORIGIN.takeIf { it.isNotEmpty() && Build.SUPPORTED_ABIS.firstOrNull() in
        setOf("arm64-v8a", "armeabi-v7a", "x86_64") }?.let {
        WebcastProtocolAdapter(scope, it, name, streams, rtc::available, BuildConfig.DEBUG)
    }
    private val browser = web?.let { MirrorAdapter(CastProtocol.Webcast, it, rtc, rtc) }
    val guide = web?.guide ?: MutableStateFlow(WebcastGuide())
    private val wifi = app.applicationContext.getSystemService(WifiManager::class.java)
    private val localListener = object : app.castora.core.ProtocolAdapter {
        override val protocol = CastProtocol.XCast
        override suspend fun listen(input: app.castora.core.ReceiverInput) {
            val lock = wifi?.createMulticastLock("castora-discovery")?.apply { acquire() }
            try { local.listen(input) } finally { if (lock?.isHeld == true) lock.release() }
        }
    }
    val adapters = listOfNotNull(localListener, browser)
    val tiles = combine(local.tiles, browser?.tiles ?: flowOf(emptyList()), display?.adapter?.tiles ?: flowOf(emptyList())) { a, b, c -> a + b + c }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private var lastListeners = emptyMap<CastProtocol, app.castora.core.ListenerState>()
    fun update(state: ReceiverState) {
        val used = state.sessions.size.coerceAtMost(MIRROR_LIMIT)
        capacity.value = RenderCapacity(MIRROR_LIMIT, MIRROR_LIMIT, used, used)
        display?.adapter?.audioOwner(state.mainAudio)
        wire.allowSingleSessionInput(state.sessions.singleOrNull()?.protocol == CastProtocol.XCast)
        if (BuildConfig.DEBUG && state.protocols != lastListeners) {
            lastListeners = state.protocols
            android.util.Log.i("CastoraMirror", "Listeners ${state.protocols}")
        }
        local.audioOwner(state.mainAudio)
        browser?.audioOwner(state.mainAudio)
        web?.capacityChanged(state.sessions.size >= MIRROR_LIMIT)
    }
}
