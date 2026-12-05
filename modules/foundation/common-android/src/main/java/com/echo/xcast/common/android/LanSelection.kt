package com.echo.xcast.common.android

/** null networkId means an explicitly addressed local interface, never a default-network handle. */
data class LanEndpoint(val interfaceName: String, val ipv4: String, val networkId: Long?, val wifi: Boolean)

/** Address strings keep IPv6 scope IDs. No Android objects escape the network snapshot. */
data class LanInterface(val interfaceName: String, val networkId: Long?, val wifi: Boolean,
    val addresses: List<String>, val interfaceIndex: Int = 0)
data class LanSnapshot(val primary: LanEndpoint? = null, val interfaces: List<LanInterface> = emptyList(),
    val socketPrimary: LanEndpoint? = primary,
    val discoveryInterfaces: List<LanInterface> = interfaces)

/** Keep a usable LAN; default-route changes must not retire DLNA sessions. */
internal object LanSelection {
    fun eligible(name: String) = !name.startsWith("p2p", true) && !name.startsWith("awdl", true)

    fun primary(interfaces: List<LanInterface>, previous: LanEndpoint?, defaultNetwork: Long?): LanEndpoint? {
        val candidates = interfaces.filter { eligible(it.interfaceName) }.flatMap { network ->
            network.addresses.filter { address ->
                ':' !in address && !address.startsWith("169.254.") && !address.startsWith("127.") && address != "0.0.0.0"
            }.sorted().map { LanEndpoint(network.interfaceName, it, network.networkId, network.wifi) }
        }
        return candidates.firstOrNull { it == previous }
            ?: candidates.firstOrNull { it.networkId == defaultNetwork }
            ?: candidates.sortedWith(compareBy({ it.wifi }, { it.interfaceName }, { it.ipv4 })).firstOrNull()
    }
}
