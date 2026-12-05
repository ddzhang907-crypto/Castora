package com.echo.xcast.common.android

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Local socket routes only: these interfaces do not have Android Network handles. */
internal object HotspotInterfaces {
    private val names = Regex("(?:wlan|swlan|ap)\\d+|(?:softap|br_softap)\\d*")
    fun eligible(name: String) = names.matches(name)
    fun usable(address: InetAddress, prefix: Int) = address is Inet4Address &&
        address.isSiteLocalAddress && !address.isLoopbackAddress && prefix in 1..30

    fun current(): List<LanEndpoint> = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter {
            it.isUp && !it.isLoopback && eligible(it.name)
        }.flatMap { iface ->
            iface.interfaceAddresses.filter { usable(it.address, it.networkPrefixLength.toInt()) }
                .map { LanEndpoint(iface.name, requireNotNull(it.address.hostAddress), null, true) }
        }.sortedWith(compareBy({ it.interfaceName }, { it.ipv4 }))
    }.getOrDefault(emptyList())

    fun select(managed: LanEndpoint?, previous: LanEndpoint?, candidates: List<LanEndpoint>): LanEndpoint? =
        managed ?: candidates.firstOrNull { it == previous } ?: candidates.firstOrNull()
}
