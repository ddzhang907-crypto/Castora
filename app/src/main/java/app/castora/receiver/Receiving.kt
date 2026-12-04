package app.castora.receiver

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import app.castora.core.DeviceIdentity
import app.castora.core.CastProtocol
import app.castora.airplay.AirPlayAdapter
import app.castora.airplay.AirPlayBinding
import app.castora.core.Receiver
import app.castora.dlna.*
import app.castora.media.PlaybackController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.net.Inet4Address
import java.util.UUID

internal fun Context.deviceIdentity(): DeviceIdentity {
    val name = if (Build.VERSION.SDK_INT >= 25) Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) else null
    return DeviceIdentity.from(Build.MANUFACTURER, Build.MODEL, name)
}

internal const val LAN_PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
@OptIn(ExperimentalCoroutinesApi::class)
internal class Receiving(private val app: Context) {
    private val prefs = app.getSharedPreferences("receiver", Context.MODE_PRIVATE)
    private val identity = UUID.fromString(prefs.getString("uuid", null) ?: UUID.randomUUID().toString().also {
        prefs.edit { putString("uuid", it) }
    })
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val route = observeReceiverNetwork(app).stateIn(
        scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), ReceiverNetwork(NetworkLink.Unknown)
    )
    val network = route.map { it.link }.distinctUntilChanged()
    private val visible = MutableStateFlow(false)
    private val permitted = MutableStateFlow(hasPermission())
    private val preference = MutableStateFlow(prefs.getBoolean("dlna", false))
    val enabled = preference.asStateFlow()
    private val airPreference = MutableStateFlow(prefs.getBoolean("airplay_video", false))
    val airEnabled = airPreference.asStateFlow()
    val playback = PlaybackController(app)
    @Volatile private var binding: DlnaBinding? = null
    @Volatile private var airBinding: AirPlayBinding? = null
    val receiver = Receiver(listOf(DlnaAdapter(app) { binding }, AirPlayAdapter(app) { airBinding }))
    private var windows = 0
    private var background: Job? = null

    init {
        scope.launch {
            combine(visible, permitted, preference, airPreference) { v, p, dlna, air ->
                buildSet {
                    if (v && p && dlna) add(CastProtocol.Dlna)
                    if (v && p && air) add(CastProtocol.AirPlay)
                }
            }.distinctUntilChanged().flatMapLatest { protocols ->
                if (protocols.isEmpty()) flowOf(null) else route.map { route ->
                    if (route.lan == null) null else route to protocols
                }
            }.distinctUntilChanged().collectLatest { config ->
                    if (config == null) return@collectLatest
                    val (route, protocols) = config
                    val lan = checkNotNull(route.lan)
                    val local = Inet4Address.getByName(lan.address) as Inet4Address
                    val name = app.deviceIdentity().deviceName ?: "Castora"
                    val output = playback.bind(route.network, local, lan.prefix)
                    binding = DlnaBinding(lan, name, identity, output)
                    airBinding = AirPlayBinding(lan.address, lan.prefix, lan.wifi, name, identity, output)
                    try {
                        receiver.start(protocols)
                        awaitCancellation()
                    } finally { withContext(NonCancellable) { receiver.stop(); binding = null; airBinding = null } }
                }
        }
    }
    fun hasPermission() = Build.VERSION.SDK_INT < 37 || app.checkSelfPermission(LAN_PERMISSION) == PackageManager.PERMISSION_GRANTED
    fun refreshPermission() { permitted.value = hasPermission() }
    fun enable(value: Boolean) {
        preference.value = value
        prefs.edit { putBoolean("dlna", value) }
        refreshPermission()
    }
    fun enter() { windows++; background?.cancel(); refreshPermission(); visible.value = true }
    fun enableAir(value: Boolean) {
        airPreference.value = value
        prefs.edit { putBoolean("airplay_video", value) }
        refreshPermission()
    }
    fun leave() {
        windows = (windows - 1).coerceAtLeast(0)
        if (windows == 0) background = scope.launch { delay(900); visible.value = false }
    }
}
