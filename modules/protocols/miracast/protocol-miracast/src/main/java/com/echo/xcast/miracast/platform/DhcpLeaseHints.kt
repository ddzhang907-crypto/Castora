package com.echo.xcast.miracast.platform

import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun interface DhcpLeaseReader { suspend fun read(): String }

/** Optional vendor capability. No shell/root fallback when the app cannot read this file. */
internal class DnsmasqLeaseReader(
    private val file: File = File("/data/misc/dhcp/dnsmasq.leases"),
) : DhcpLeaseReader {
    override suspend fun read(): String = withContext(Dispatchers.IO) {
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024 + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size == bytes.size) throw IOException("DHCP lease file exceeds 64 KiB")
            String(bytes, 0, size, Charsets.US_ASCII)
        }
    }
}

/** Lease addresses only prime ARP; they never authorize a TCP connection. */
internal object DhcpLeaseHints {
    fun matching(text: String, group: P2pGroup, peer: P2pPeer, nowSeconds: Long): List<NeighborEntry> {
        val leases = text.lineSequence().mapNotNull { line ->
            val fields = line.trim().split(Regex("\\s+"))
            val expiry = fields.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
            if (expiry < 0 || expiry != 0L && expiry <= nowSeconds) return@mapNotNull null
            val mac = NeighborTable.mac(fields.getOrNull(1)) ?: return@mapNotNull null
            val ip = fields.getOrNull(2)?.let(NeighborTable::ipv4) ?: return@mapNotNull null
            NeighborEntry(ip, mac, NeighborState.UNKNOWN)
        }.distinct().toList()
        val conflicts = leases.groupBy { it.ip }.filterValues { it.map { lease -> lease.mac }.distinct().size > 1 }.keys
        return leases.filter { entry ->
            entry.ip !in conflicts && NeighborTable.rank(entry.ip, group) == 0 &&
                group.peers.filter { entry.mac in NeighborTable.aliases(it) }.singleOrNull()?.address == peer.address
        }.sortedBy { if (it.mac == NeighborTable.mac(peer.interfaceAddress)) 0 else 1 }.take(4)
    }
}
