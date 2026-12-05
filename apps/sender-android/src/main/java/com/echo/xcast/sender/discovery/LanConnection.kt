package com.echo.xcast.sender.discovery

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import com.echo.xcast.wire.DiscoveryProtocol

internal data class LanAddress(val address: InetAddress, val prefixLength: Int) {
    fun contains(remote: InetAddress) = remote is Inet4Address &&
        DiscoveryProtocol.sameSubnet(address.address, prefixLength, remote.address)
}

/** A tethering interface has no ConnectivityManager Network. Always retain its local address. */
internal data class LanConnection(val network: Network?, val interfaceName: String, val addresses: List<LanAddress>) {
    fun contains(address: InetAddress) = addresses.any { it.contains(address) }

    private fun localAddress(remote: InetAddress): InetAddress {
        val local = requireNotNull(addresses.firstOrNull { it.contains(remote) }) { "Receiver is outside the selected LAN" }.address
        val iface = NetworkInterface.getByName(interfaceName)
        check(iface?.isUp == true && iface.inetAddresses.toList().contains(local)) { "Source LAN is unavailable" }
        return local
    }

    fun bindSocket(socket: Socket, remote: InetAddress) {
        val local = localAddress(remote)
        network?.bindSocket(socket)
        socket.bind(InetSocketAddress(local, 0))
    }

    fun bindSocket(socket: DatagramSocket, remote: InetAddress) {
        val local = localAddress(remote)
        network?.bindSocket(socket)
        socket.bind(InetSocketAddress(local, 0))
    }

    companion object {
        fun current(manager: ConnectivityManager): LanConnection? = managed(manager) ?: hotspot()

        private fun managed(manager: ConnectivityManager): LanConnection? = manager.allNetworks
            .sortedBy { if (it == manager.activeNetwork) 0 else 1 }
            .firstNotNullOfOrNull { network ->
                val caps = manager.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                    (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return@firstNotNullOfOrNull null
                val links = manager.getLinkProperties(network) ?: return@firstNotNullOfOrNull null
                val name = links.interfaceName ?: return@firstNotNullOfOrNull null
                if (name.startsWith("p2p", true) || name.startsWith("awdl", true)) return@firstNotNullOfOrNull null
                val addresses = links.linkAddresses.filter {
                    it.address is Inet4Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
                }.map { LanAddress(it.address, it.prefixLength) }.sortedBy { it.address.hostAddress }
                addresses.takeIf { it.isNotEmpty() }?.let { LanConnection(network, name, it) }
            }

        private fun hotspot(): LanConnection? = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().sortedBy { it.name }
                .firstNotNullOfOrNull { iface ->
                    if (!iface.isUp || iface.isLoopback || !HotspotInterfacePolicy.eligible(iface.name)) return@firstNotNullOfOrNull null
                    val addresses = iface.interfaceAddresses.filter {
                        HotspotInterfacePolicy.usable(it.address, it.networkPrefixLength.toInt())
                    }.map { LanAddress(it.address, it.networkPrefixLength.toInt()) }.sortedBy { it.address.hostAddress }
                    addresses.takeIf { it.isNotEmpty() }?.let { LanConnection(null, iface.name, it) }
                }
        }.getOrNull()
    }
}
