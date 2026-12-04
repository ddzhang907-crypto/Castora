package app.castora.receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.castora.dlna.Lan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.util.concurrent.atomic.AtomicReference

internal enum class NetworkLink(val label: Int) {
    Unknown(R.string.network_unknown),
    Offline(R.string.network_offline),
    Wifi(R.string.network_wifi),
    Hotspot(R.string.network_hotspot),
    Ethernet(R.string.network_ethernet),
    Cellular(R.string.network_cellular),
    Vpn(R.string.network_vpn),
    Other(R.string.network_other),
}

internal data class ReceiverNetwork(val link: NetworkLink, val lan: Lan? = null, val network: Network? = null)

// Personal hotspots generally have a local address but no ConnectivityManager Network handle.
internal data class InterfaceAddress(val name: String, val address: Inet4Address, val prefix: Int)

private val legacyApName = Regex("(wlan|swlan|ap)[0-9]+|(br_softap|softap)[0-9]*")

internal fun selectHotspot(
    addresses: List<InterfaceAddress>, managed: Set<String>, reported: Set<String>?,
): ReceiverNetwork? {
    val selected = addresses.asSequence().filter { (name, address, prefix) ->
        name !in managed && (reported?.contains(name) ?: legacyApName.matches(name)) &&
            address.isSiteLocalAddress && prefix in 1..30
    }.minWithOrNull(compareBy({ it.name }, { it.address.hostAddress })) ?: return null
    return ReceiverNetwork(NetworkLink.Hotspot, Lan(checkNotNull(selected.address.hostAddress), selected.prefix, true))
}

private fun interfaceAddresses(): List<InterfaceAddress> = try {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { iface ->
        if (!iface.isUp || iface.isLoopback) emptyList() else iface.interfaceAddresses.mapNotNull {
            val address = it.address as? Inet4Address ?: return@mapNotNull null
            InterfaceAddress(iface.name, address, it.networkPrefixLength.toInt())
        }
    }
} catch (_: SocketException) {
    emptyList() // Interface removed during enumeration. The next snapshot will recheck.
}

@RequiresApi(36)
private fun observeTethering(context: Context, changed: (Set<String>) -> Unit): (() -> Unit)? {
    val manager = context.getSystemService(TetheringManager::class.java) ?: return null
    val callback = object : TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
            changed(interfaces.filter { it.type == TetheringManager.TETHERING_WIFI }.map { it.getInterface() }.toSet())
        }
    }
    return try {
        manager.registerTetheringEventCallback(context.mainExecutor, callback)
        ({ manager.unregisterTetheringEventCallback(callback) })
    } catch (_: SecurityException) {
        null
    }
}

internal fun observeReceiverNetwork(context: Context): Flow<ReceiverNetwork> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    return callbackFlow<Set<String>?> {
        val hotspots = AtomicReference<Set<String>?>(if (Build.VERSION.SDK_INT >= 36) emptySet() else null)
        fun refresh() { trySend(hotspots.get()) }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
        }
        manager.registerDefaultNetworkCallback(callback)
        val stopTethering = if (Build.VERSION.SDK_INT >= 36) observeTethering(context) {
            hotspots.set(it)
            refresh()
        } else null
        if (stopTethering == null) hotspots.set(null)
        // Older Android versions can add/remove the hotspot without any default-network callback.
        val poll = launch {
            while (isActive) {
                refresh()
                delay(4_000)
            }
        }
        awaitClose {
            poll.cancel()
            stopTethering?.invoke()
            manager.unregisterNetworkCallback(callback)
        }
    }.conflate().map { reported ->
        readReceiverNetwork(manager, reported)
    }.catch { error ->
        if (error is SecurityException) emit(ReceiverNetwork(NetworkLink.Unknown)) else throw error
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}

@Suppress("DEPRECATION") // Include non-default system-managed interfaces when excluding hotspot candidates.
private fun readReceiverNetwork(manager: ConnectivityManager, reported: Set<String>?): ReceiverNetwork {
    val active = manager.activeNetwork
    val properties = active?.let(manager::getLinkProperties)
    if (reported == null || reported.isNotEmpty()) {
        val managed = manager.allNetworks.mapNotNullTo(mutableSetOf()) { manager.getLinkProperties(it)?.interfaceName }
        properties?.interfaceName?.let(managed::add)
        selectHotspot(interfaceAddresses(), managed, reported)?.let { return it }
    }
    if (active == null) return ReceiverNetwork(NetworkLink.Offline)
    val caps = manager.getNetworkCapabilities(active) ?: return ReceiverNetwork(NetworkLink.Unknown)
    val link = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkLink.Vpn
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkLink.Ethernet
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkLink.Wifi
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkLink.Cellular
        else -> NetworkLink.Other
    }
    if (link != NetworkLink.Wifi && link != NetworkLink.Ethernet) return ReceiverNetwork(link)
    val local = properties?.linkAddresses?.firstOrNull {
        it.address is Inet4Address && !it.address.isLoopbackAddress && it.prefixLength in 1..32
    } ?: return ReceiverNetwork(link)
    return ReceiverNetwork(link, Lan(checkNotNull(local.address.hostAddress), local.prefixLength, link == NetworkLink.Wifi), active)
}
