package app.castora.receiver

import android.content.Context
import android.content.pm.PackageManager
import android.net.*
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import app.castora.core.DeviceIdentity
import app.castora.core.ListenerState
import app.castora.core.Receiver
import app.castora.dlna.*
import app.castora.media.PlaybackController
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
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
    private val visible = MutableStateFlow(false)
    private val permitted = MutableStateFlow(hasPermission())
    private val preference = MutableStateFlow(prefs.getBoolean("dlna", false))
    val enabled = preference.asStateFlow()
    val playback = PlaybackController(app)
    @Volatile private var binding: DlnaBinding? = null
    val receiver = Receiver(listOf(DlnaAdapter(app) { binding }))
    private var windows = 0
    private var background: Job? = null

    init {
        scope.launch {
            combine(visible, permitted, preference) { v, p, e -> v && p && e }
                .distinctUntilChanged().flatMapLatest { if (it) lans() else flowOf(null) }
                .distinctUntilChanged().collectLatest { lan ->
                    if (lan == null) return@collectLatest
                    val local = Inet4Address.getByName(lan.address) as Inet4Address
                    binding = DlnaBinding(lan, app.deviceIdentity().deviceName ?: "Castora", identity,
                        playback.bind(lan.network, local, lan.prefix))
                    try {
                        var retry = 1000L
                        while (isActive) {
                            receiver.start()
                            receiver.state.first { ListenerState.Failed in it.protocols.values }
                            receiver.stop()
                            delay(retry)
                            retry = (retry * 2).coerceAtMost(15000)
                        }
                    } finally { withContext(NonCancellable) { receiver.stop(); binding = null } }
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
    fun leave() {
        windows = (windows - 1).coerceAtLeast(0)
        if (windows == 0) background = scope.launch { delay(900); visible.value = false }
    }
    private fun lans(): Flow<Lan?> = callbackFlow {
        val cm = checkNotNull(app.getSystemService(ConnectivityManager::class.java))
        fun update() {
            val n = cm.activeNetwork
            val caps = n?.let(cm::getNetworkCapabilities)
            val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val eligible = wifi || caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            val addr = n?.let(cm::getLinkProperties)?.linkAddresses?.firstOrNull {
                it.address is Inet4Address && !it.address.isLoopbackAddress && it.prefixLength in 1..32
            }
            trySend(if (eligible && addr != null) Lan(n, checkNotNull(addr.address.hostAddress), addr.prefixLength, wifi) else null)
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = update()
            override fun onLost(network: Network) = update()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = update()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = update()
        }
        cm.registerDefaultNetworkCallback(callback)
        update()
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }.conflate()
}
