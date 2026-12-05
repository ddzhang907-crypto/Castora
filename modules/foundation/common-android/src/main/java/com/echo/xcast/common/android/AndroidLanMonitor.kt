package com.echo.xcast.common.android

import android.content.Context
import android.net.*
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local LAN is useful even without VALIDATED / Internet. Never selects cellular or VPN. */
class AndroidLanMonitor(context: Context) {
    companion object {
        /** One-shot query for transports whose sockets cannot bind to an Android Network. */
        fun currentHotspotEndpoints(context: Context): List<LanEndpoint> {
            val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            val managedNames = manager.allNetworks.mapNotNull { manager.getLinkProperties(it)?.interfaceName }.toSet()
            return HotspotInterfaces.current().filter { it.interfaceName !in managedNames }
        }
    }

    private val manager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val mutableEndpoint = MutableStateFlow<LanEndpoint?>(null)
    val endpoint = mutableEndpoint.asStateFlow()
    private val mutableSnapshot = MutableStateFlow(LanSnapshot())
    val snapshot = mutableSnapshot.asStateFlow()
    private var registered = false
    private var interfacePoll: Job? = null
    /** Resolves the current framework object on API 24+, retaining immutable handle snapshots. */
    fun bindSocket(handle: Long, socket: java.net.DatagramSocket) {
        val network = manager.allNetworks.firstOrNull { it.networkHandle == handle }
            ?: throw java.io.IOException("Source network is unavailable")
        network.bindSocket(socket)
    }
    /** Interface-only sockets must additionally bind their local IP or multicast interface. */
    fun bindSocket(endpoint: LanEndpoint, socket: java.net.DatagramSocket) {
        endpoint.networkId?.let { bindSocket(it, socket); return }
        if (endpoint !in HotspotInterfaces.current()) throw java.io.IOException("Source hotspot is unavailable")
    }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
    }
    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = refresh()
    }
    @Synchronized
    fun start() {
        if (!registered) {
            val request = NetworkRequest.Builder().apply {
                if (Build.VERSION.SDK_INT >= 30) clearCapabilities() else {
                    // These are the default capabilities on API 24–29.
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                    removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                }
            }
            manager.registerNetworkCallback(request
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET).build(), callback)
            try {
                manager.registerDefaultNetworkCallback(defaultCallback)
            } catch (failure: RuntimeException) {
                manager.unregisterNetworkCallback(callback)
                throw failure
            }
            registered = true
            // Soft AP is not a Network and has no public ConnectivityManager callback.
            interfacePoll = CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    delay(2_000)
                    refresh()
                }
            }
        }
        refresh()
    }
    @Synchronized
    fun close() {
        interfacePoll?.cancel()
        interfacePoll = null
        if (registered) {
            manager.unregisterNetworkCallback(callback)
            manager.unregisterNetworkCallback(defaultCallback)
            registered = false
        }
        mutableEndpoint.value = null
        mutableSnapshot.value = LanSnapshot()
    }
    @Synchronized
    fun refresh() {
        if (!registered) return
        val interfaces = manager.allNetworks.mapNotNull { candidate ->
            val capabilities = manager.getNetworkCapabilities(candidate) ?: return@mapNotNull null
            val links = manager.getLinkProperties(candidate) ?: return@mapNotNull null
            val name = links.interfaceName ?: return@mapNotNull null
            val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                (!wifi && !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@mapNotNull null
            val addresses = links.linkAddresses.map { it.address }.filter {
                (it is Inet4Address || it is Inet6Address) && !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isMulticastAddress
            }.mapNotNull { it.hostAddress }.distinct().sorted()
            if (addresses.isEmpty()) null else LanInterface(name, candidate.networkHandle, wifi, addresses)
        }.distinctBy { it.interfaceName }.sortedBy { it.interfaceName }
        val managedLan = interfaces.filter { LanSelection.eligible(it.interfaceName) }
        val primary = LanSelection.primary(managedLan, mutableEndpoint.value, manager.activeNetwork?.networkHandle)
        mutableEndpoint.value = primary
        val hotspot = HotspotInterfaces.current().filter { local -> interfaces.none { it.interfaceName == local.interfaceName } }
        val socketPrimary = HotspotInterfaces.select(primary, mutableSnapshot.value.socketPrimary, hotspot)
        mutableSnapshot.value = LanSnapshot(primary, managedLan, socketPrimary,
            DiscoveryInterfaces.merge(interfaces, DiscoveryInterfaces.current()))
    }
}
