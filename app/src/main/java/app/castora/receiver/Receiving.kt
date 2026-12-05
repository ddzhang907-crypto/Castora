package app.castora.receiver

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import app.castora.airplay.AirPlayAdapter
import app.castora.airplay.AirPlayBinding
import app.castora.core.CastProtocol
import app.castora.core.DeviceIdentity
import app.castora.core.Receiver
import app.castora.dlna.*
import app.castora.media.PlaybackController
import java.net.Inet4Address
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun Context.deviceIdentity(): DeviceIdentity {
    val name =
        if (Build.VERSION.SDK_INT >= 25)
            Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
        else null
    return DeviceIdentity.from(Build.MANUFACTURER, Build.MODEL, name)
}

internal const val LAN_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

internal data class ReceiveChoice(val protocols: Set<CastProtocol>, val attempt: Int = 0)

@OptIn(ExperimentalCoroutinesApi::class)
internal class Receiving(private val app: Context) {
    private val prefs = app.getSharedPreferences("receiver", Context.MODE_PRIVATE)
    private val identity =
        UUID.fromString(
            prefs.getString("uuid", null)
                ?: UUID.randomUUID().toString().also { prefs.edit { putString("uuid", it) } }
        )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val networkRefresh = MutableStateFlow(0)
    private val route =
        networkRefresh
            .flatMapLatest { observeReceiverNetwork(app) }
            .stateIn(
                scope,
                SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
                ReceiverNetwork(NetworkLink.Unknown),
            )
    val network = route.map { it.link }.distinctUntilChanged()
    val hasLan = route.map { it.lan != null }.distinctUntilChanged()
    private val visible = MutableStateFlow(false)
    private val permitted = MutableStateFlow(hasPermission())
    val permission = permitted.asStateFlow()
    val mirrors = MirrorReceiving(app, scope, identity.toString(), route)
    private val nearby = MutableStateFlow(hasNearbyPermission())
    private val selection =
        MutableStateFlow(
            ReceiveChoice(
                buildSet {
                    if (prefs.getBoolean("dlna", false)) add(CastProtocol.Dlna)
                    if (prefs.getBoolean("airplay_video", false)) add(CastProtocol.AirPlay)
                    val enabled = isNotEmpty()
                    if (prefs.getBoolean("mirror", enabled)) add(CastProtocol.XCast)
                    if (mirrors.web != null && prefs.getBoolean("webcast", enabled)) add(CastProtocol.Webcast)
                    if (mirrors.display != null && prefs.getBoolean("miracast", enabled)) add(CastProtocol.Miracast)
                }
            )
        )
    val choice = selection.asStateFlow()
    val playback = PlaybackController(app)
    val airPlayback = PlaybackController(app)
    val supported = buildSet {
        add(CastProtocol.Dlna); add(CastProtocol.AirPlay); add(CastProtocol.XCast)
        if (mirrors.web != null) add(CastProtocol.Webcast)
        if (mirrors.display != null) add(CastProtocol.Miracast)
    }
    private fun lanListener(protocol: CastProtocol, create: (ReceiverNetwork) -> app.castora.core.ProtocolAdapter) =
        object : app.castora.core.ProtocolAdapter {
            override val protocol = protocol
            override suspend fun listen(input: app.castora.core.ReceiverInput) {
                combine(route, permitted) { network, allowed -> network.takeIf { allowed && it.lan != null } }
                    .distinctUntilChanged().collectLatest { network ->
                        input.interrupted()
                        if (network != null) create(network).listen(input)
                    }
            }
        }
    val receiver = Receiver(buildList {
        add(lanListener(CastProtocol.Dlna) { route ->
            val lan = checkNotNull(route.lan)
            val output = playback.bind(route.network, Inet4Address.getByName(lan.address) as Inet4Address, lan.prefix)
            val binding = DlnaBinding(lan, app.deviceIdentity().deviceName ?: "Castora", identity, output)
            DlnaAdapter(app) { binding }
        })
        add(lanListener(CastProtocol.AirPlay) { route ->
            val lan = checkNotNull(route.lan)
            val output = airPlayback.bind(route.network, Inet4Address.getByName(lan.address) as Inet4Address, lan.prefix)
            val binding = AirPlayBinding(lan.address, lan.prefix, lan.wifi, app.deviceIdentity().deviceName ?: "Castora",
                identity, output, airPlayback.live, skipYoutubeAds = prefs.getBoolean("youtube_ad_skip", false))
            AirPlayAdapter(app) { binding }
        })
        mirrors.adapters.forEach { adapter -> add(lanListener(adapter.protocol) { adapter }) }
        mirrors.display?.let { display -> add(object : app.castora.core.ProtocolAdapter {
            override val protocol = CastProtocol.Miracast
            override suspend fun listen(input: app.castora.core.ReceiverInput) {
                nearby.collectLatest { allowed ->
                    input.interrupted()
                    if (allowed) display.adapter.listen(input)
                }
            }
        }) }
    }, sessionLimit = MIRROR_LIMIT)
    private var windows = 0
    private var background: Job? = null

    init {
        scope.launch {
            receiver.state.collect { state ->
                mirrors.update(state)
                playback.selectAudio(state.mainAudio)
                airPlayback.selectAudio(state.mainAudio)
            }
        }
        scope.launch {
            combine(visible, selection) { shown, choice -> choice.takeIf { shown && it.protocols.isNotEmpty() } }
                .distinctUntilChanged()
                .collectLatest { choice ->
                    if (choice == null) return@collectLatest
                    try {
                        receiver.start(choice.protocols)
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            receiver.stop()
                        }
                    }
                }
        }
    }

    fun hasPermission() =
        Build.VERSION.SDK_INT < 37 ||
            app.checkSelfPermission(LAN_PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun refreshPermission() {
        permitted.value = hasPermission()
        nearby.value = hasNearbyPermission()
    }
    fun hasNearbyPermission() = mirrors.display?.permission?.let { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } ?: true

    fun refreshNetwork() {
        refreshPermission()
        networkRefresh.update { it + 1 }
    }

    fun select(protocols: Set<CastProtocol>) {
        prefs.edit {
            putBoolean("dlna", CastProtocol.Dlna in protocols)
            putBoolean("airplay_video", CastProtocol.AirPlay in protocols)
            putBoolean("mirror", CastProtocol.XCast in protocols)
            putBoolean("webcast", CastProtocol.Webcast in protocols)
            putBoolean("miracast", CastProtocol.Miracast in protocols)
        }
        selection.update { ReceiveChoice(protocols.toSet(), it.attempt + 1) }
        refreshPermission()
    }

    fun enter() {
        windows++
        background?.cancel()
        refreshPermission()
        visible.value = true
    }

    fun leave() {
        windows = (windows - 1).coerceAtLeast(0)
        if (windows == 0)
            background =
                scope.launch {
                    delay(900)
                    visible.value = false
                }
    }
}
