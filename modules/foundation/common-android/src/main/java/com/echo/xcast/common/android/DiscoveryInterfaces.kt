package com.echo.xcast.common.android

import java.net.InetAddress
import java.net.NetworkInterface

/** LAN discovery includes tethering and Wi-Fi Direct, even without an Android Network. */
object DiscoveryInterfaces {
    private val names = Regex("(?:eth|en|wlan|swlan|wl|ap|softap|br|p2p)[A-Za-z0-9_.-]*")
    // Explicit LAN families: never advertise on cellular, VPN, loopback or dormant P2P devices.
    fun eligible(name: String) = names.matches(name)
    fun usable(address: InetAddress) = !address.isAnyLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress

    fun current(): List<LanInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().mapNotNull { iface ->
            runCatching {
                if (!iface.isUp || iface.isLoopback || !iface.supportsMulticast() || !eligible(iface.name)) null
                else iface.inetAddresses.toList().filter(::usable).mapNotNull { it.hostAddress }.distinct().sorted()
                    .takeIf { it.isNotEmpty() }?.let { addresses ->
                        LanInterface(iface.name, null, !iface.name.startsWith("eth") && !iface.name.startsWith("en"), addresses, iface.index)
                    }
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    fun merge(managed: List<LanInterface>, local: List<LanInterface>): List<LanInterface> = local.map { iface ->
        // The OS interface owns the addresses; ConnectivityManager only contributes a real handle.
        iface.copy(networkId = managed.firstOrNull { it.interfaceName == iface.interfaceName }?.networkId)
    }.distinctBy { it.interfaceName }.sortedBy { it.interfaceName }

    fun primary(interfaces: List<LanInterface>, previous: LanEndpoint?): LanEndpoint? {
        val candidates = interfaces.flatMap { lan -> lan.addresses.filter { ':' !in it }.map {
            LanEndpoint(lan.interfaceName, it, lan.networkId, lan.wifi)
        } }
        return candidates.firstOrNull { it == previous } ?: candidates.sortedWith(compareBy(
            { it.networkId == null }, { it.interfaceName.startsWith("p2p") }, { it.wifi }, { it.interfaceName }, { it.ipv4 }
        )).firstOrNull()
    }
}
