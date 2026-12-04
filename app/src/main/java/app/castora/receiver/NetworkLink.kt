package app.castora.receiver

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal enum class NetworkLink(val label: Int) {
    Unknown(R.string.network_unknown),
    Offline(R.string.network_offline),
    Wifi(R.string.network_wifi),
    Ethernet(R.string.network_ethernet),
    Cellular(R.string.network_cellular),
    Vpn(R.string.network_vpn),
    Other(R.string.network_other),
}

// Observe the system default route. A local Wi-Fi does not need validated Internet access.
internal fun observeNetwork(context: Context): Flow<NetworkLink> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    return callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { trySend(Unit) }
            override fun onLost(network: Network) { trySend(Unit) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(Unit) }
        }
        manager.registerDefaultNetworkCallback(callback)
        trySend(Unit)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.conflate().map {
        val route = manager.activeNetwork ?: return@map NetworkLink.Offline
        val caps = manager.getNetworkCapabilities(route) ?: return@map NetworkLink.Unknown
        when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> NetworkLink.Vpn
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkLink.Ethernet
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkLink.Wifi
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkLink.Cellular
            else -> NetworkLink.Other
        }
    }.catch { error ->
        if (error is SecurityException) emit(NetworkLink.Unknown) else throw error
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}
