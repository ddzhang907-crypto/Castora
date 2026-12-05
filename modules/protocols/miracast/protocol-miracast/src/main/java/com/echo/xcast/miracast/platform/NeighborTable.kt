package com.echo.xcast.miracast.platform

import java.net.Inet4Address
import java.net.InetAddress

internal enum class NeighborState { REACHABLE, DELAY, PROBE, PERMANENT, STALE, FAILED, INCOMPLETE, UNKNOWN, ARP_COMPLETE }
internal data class NeighborEntry(val ip: Inet4Address, val mac: String, val state: NeighborState)
internal data class NeighborSnapshot(val sequence: Long, val entries: List<NeighborEntry>, val successful: Boolean = true,
    val rawSummary: Map<String, Int> = emptyMap(), val readStartedAtMs: Long? = null, val readFinishedAtMs: Long? = null,
    val unresolved: List<String> = emptyList(), val revision: Long = sequence,
    val unresolvedIps: Set<Inet4Address> = emptySet())
internal data class NeighborDecision(val matched: Int, val usable: Int, val reasons: Map<String, Int>, val details: List<String>)
internal enum class IpMatch { SOURCE_EXACT, DEVICE_EXACT, SOURCE_FUZZY, DEVICE_FUZZY, SINGLE_PEER, GROUP_OWNER }
internal data class IpCandidate(val group: P2pGroupKey, val entry: NeighborEntry, val match: IpMatch) {
    val identity: Pair<Inet4Address, String> get() = entry.ip to entry.mac
}

internal object NeighborTable {
    fun mac(value: String?): String? = value?.lowercase()?.takeIf {
        it.matches(Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")) && it != "00:00:00:00:00:00" &&
            it.substring(0, 2).toInt(16) and 1 == 0
    }

    fun ipv4(value: String): Inet4Address? {
        val parts = value.split('.')
        if (parts.size != 4 || parts.any { !it.matches(Regex("[0-9]{1,3}")) || it.toInt() !in 0..255 }) return null
        return InetAddress.getByAddress(parts.map { it.toInt().toByte() }.toByteArray()) as Inet4Address
    }

    fun parse(text: String, interfaceName: String, audit: MutableMap<String, Int>? = null,
        unresolved: MutableList<String>? = null,
        unresolvedIps: MutableSet<Inet4Address>? = null): List<NeighborEntry> = text.lineSequence().mapNotNull { line ->
        fun count(reason: String) { if (audit != null) audit[reason] = (audit[reason] ?: 0) + 1 }
        val fields = line.trim().split(Regex("\\s+"))
        val dev = fields.indexOf("dev"); val lladdr = fields.indexOf("lladdr")
        if (dev < 0 || fields.getOrNull(dev + 1) != interfaceName) return@mapNotNull null
        count("interfaceRows")
        val states = fields.mapNotNull { token -> NeighborState.entries.firstOrNull {
            it != NeighborState.ARP_COMPLETE && it.name == token
        } }.distinct()
        count("state_${states.singleOrNull() ?: NeighborState.UNKNOWN}")
        val ip = ipv4(fields.first()) ?: run { count("nonIpv4"); return@mapNotNull null }
        count("ipv4Rows")
        fun noteUnresolved(reason: String) {
            count(reason)
            unresolvedIps?.add(ip)
            if (unresolved != null && unresolved.size < 8)
                unresolved += "${ip.hostAddress}/${states.singleOrNull() ?: NeighborState.UNKNOWN}:$reason"
        }
        if (lladdr < 0) { noteUnresolved("missingMac"); return@mapNotNull null }
        val mac = mac(fields.getOrNull(lladdr + 1)) ?: run { noteUnresolved("invalidMac"); return@mapNotNull null }
        NeighborEntry(ip, mac, states.singleOrNull() ?: NeighborState.UNKNOWN)
    }.groupBy { it.ip to it.mac }.map { (_, duplicates) ->
        // Conflicting records are not evidence of a usable neighbor.
        duplicates.first().copy(state = duplicates.map { it.state }.distinct().singleOrNull() ?: NeighborState.UNKNOWN)
    }

    fun aliases(peer: P2pPeer): List<String> = listOfNotNull(mac(peer.interfaceAddress), mac(peer.address)).distinct()

    /** ATF_COM establishes a MAC mapping, not a NUD reachability state. Only exact owners may use it. */
    fun parseArp(text: String, interfaceName: String): List<NeighborEntry> =
        text.lineSequence().mapNotNull { line ->
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size != 6 || fields[5] != interfaceName) return@mapNotNull null
            val type = fields[1].removePrefix("0x").toIntOrNull(16)
            val flags = fields[2].removePrefix("0x").toIntOrNull(16) ?: return@mapNotNull null
            if (type != 1 || flags and 2 == 0 || flags and 8 != 0) return@mapNotNull null
            val ip = ipv4(fields[0]) ?: return@mapNotNull null
            val mac = mac(fields[3]) ?: return@mapNotNull null
            NeighborEntry(ip, mac, NeighborState.ARP_COMPLETE)
        }.distinct().toList()
    fun near(first: String, second: String): Boolean = first.indices.count { first[it] != second[it] } <= 2
    fun number(ip: InetAddress): Long = ip.address.fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 255) }
    fun sameSubnet(ip: Inet4Address, group: P2pGroup): Boolean {
        val prefix = group.prefixLength?.takeIf { it in 1..32 } ?: return false
        val mask = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        return number(ip) and mask == number(group.localAddress) and mask
    }

    fun rank(ip: Inet4Address, group: P2pGroup): Int? {
        val value = number(ip)
        if (ip == group.localAddress || ip.isAnyLocalAddress || ip.isLoopbackAddress || ip.isMulticastAddress ||
            value ushr 24 == 0L || value ushr 28 == 15L) return null
        val prefix = group.prefixLength
        if (sameSubnet(ip, group)) {
            if (prefix != null && prefix in 1..30) {
                val hostMask = (1L shl (32 - prefix)) - 1
                if (value and hostMask == 0L || value and hostMask == hostMask) return null
            }
            return 0
        }
        if (value ushr 24 == 10L || value ushr 20 == 0xac1L || value ushr 16 == 0xc0a8L) return 1
        if (value ushr 16 == 0xa9feL) return 2
        return null
    }
}

/** Per-source evidence; reading the same shared snapshot twice does not confirm STALE. */
internal class NeighborEvidence(private val earlyExactIp: Boolean = false) {
    private var key: P2pGroupKey? = null
    private var sequence = -1L
    private var stale = emptyMap<Pair<Inet4Address, String>, Int>()

    fun candidates(snapshot: NeighborSnapshot, group: P2pGroup, peer: P2pPeer, allowFallback: Boolean,
        diagnostic: ((NeighborDecision) -> Unit)? = null,
        available: (NeighborEntry) -> Boolean = { true }): List<IpCandidate> {
        val decisions = if (diagnostic == null) null else linkedMapOf<NeighborEntry, String>()
        fun note(entry: NeighborEntry, reason: String) { decisions?.set(entry, reason) }
        fun report(matched: Int = 0, usable: Int = 0, failure: String? = null) {
            diagnostic?.invoke(NeighborDecision(matched, usable,
                failure?.let { mapOf(it to 1) } ?: decisions.orEmpty().values.groupingBy { it }.eachCount().toSortedMap(),
                decisions.orEmpty().entries.take(4).map { (entry, reason) -> "${entry.ip.hostAddress}/${entry.state}:$reason" }))
        }
        if (key != group.key) { key = group.key; sequence = -1; stale = emptyMap() }
        if (snapshot.sequence != sequence) {
            val previous = stale.takeIf { sequence + 1 == snapshot.sequence }.orEmpty()
            stale = if (snapshot.successful) snapshot.entries.filter { it.state == NeighborState.STALE }
                .associate { (it.ip to it.mac) to ((previous[it.ip to it.mac] ?: 0) + 1).coerceAtMost(2) }
            else emptyMap()
            sequence = snapshot.sequence
        }
        if (!snapshot.successful || group.peers.none { it.address == peer.address }) {
            report(failure = if (!snapshot.successful) "SNAPSHOT_FAILED" else "PEER_RETIRED")
            return emptyList()
        }
        val conflictingIps = snapshot.entries.groupBy { it.ip }.filterValues { entries -> entries.map { it.mac }.distinct().size > 1 }.keys
        val valid = snapshot.entries.filter { entry ->
            val reason = when {
                entry.ip in conflictingIps -> "IP_CONFLICT"
                entry.ip.isLinkLocalAddress && !allowFallback -> "LINK_LOCAL_WAIT"
                NeighborTable.rank(entry.ip, group)?.let { it < 2 || allowFallback } != true -> "ADDRESS_EXCLUDED"
                entry.state !in setOf(NeighborState.REACHABLE, NeighborState.DELAY, NeighborState.PROBE,
                    NeighborState.PERMANENT, NeighborState.STALE, NeighborState.ARP_COMPLETE) -> "STATE_${entry.state}"
                else -> null
            }
            if (reason != null) note(entry, reason)
            reason == null
        }
        val sourceMac = NeighborTable.mac(peer.interfaceAddress)
        fun owners(mac: String, fuzzy: Boolean): List<P2pPeer> = group.peers.filter { device ->
            NeighborTable.aliases(device).any { if (fuzzy) NeighborTable.near(mac, it) else mac == it }
        }
        fun uniquelyOurs(mac: String, fuzzy: Boolean): Boolean = owners(mac, fuzzy).singleOrNull()?.address == peer.address
        val fuzzyMacs = valid.filter { owners(it.mac, false).isEmpty() && uniquelyOurs(it.mac, true) }
            .map { it.mac }.distinct()
        val matched = valid.mapNotNull { entry ->
            if (!available(entry)) { note(entry, "CLAIMED"); return@mapNotNull null }
            val exactOwners = owners(entry.mac, false)
            if (entry.state == NeighborState.ARP_COMPLETE && (!earlyExactIp || exactOwners.isEmpty())) {
                note(entry, "ARP_REQUIRES_EXACT_OWNER")
                return@mapNotNull null
            }
            val match = when {
                exactOwners.isNotEmpty() -> {
                    if (!uniquelyOurs(entry.mac, false)) {
                        note(entry, if (exactOwners.size > 1) "OWNER_AMBIGUOUS" else "OTHER_PEER")
                        return@mapNotNull null
                    }
                    if (entry.mac == sourceMac) IpMatch.SOURCE_EXACT else IpMatch.DEVICE_EXACT
                }
                fuzzyMacs.singleOrNull() == entry.mac ->
                    if (sourceMac != null && NeighborTable.near(entry.mac, sourceMac)) IpMatch.SOURCE_FUZZY else IpMatch.DEVICE_FUZZY
                else -> {
                    note(entry, when {
                        owners(entry.mac, true).size > 1 -> "OWNER_AMBIGUOUS"
                        entry.mac in fuzzyMacs -> "FUZZY_AMBIGUOUS"
                        else -> "MAC_UNMATCHED"
                    })
                    return@mapNotNull null
                }
            }
            IpCandidate(group.key, entry, match)
        }
        fun ready(candidate: IpCandidate) = candidate.entry.state != NeighborState.STALE ||
            (earlyExactIp && candidate.match in setOf(IpMatch.SOURCE_EXACT, IpMatch.DEVICE_EXACT)) ||
            (stale[candidate.identity] ?: 0) >= 2
        // A higher-confidence STALE record must get its second observation before falling through to fuzzy.
        val bestPendingMatch = matched.minOfOrNull { it.match.ordinal }
        val usable = matched.filter { ready(it) && (bestPendingMatch == null ||
            it.match.ordinal == bestPendingMatch || matched.any { higher -> higher.match.ordinal == bestPendingMatch && ready(higher) }) }
        val chosen = if (matched.isEmpty() && allowFallback && group.peers.size == 1) {
            valid.singleOrNull()?.takeIf { it.state != NeighborState.ARP_COMPLETE }?.takeIf(available)
                ?.let { IpCandidate(group.key, it, IpMatch.SINGLE_PEER) }
                ?.takeIf { candidate ->
                    ready(candidate).also { if (!it) note(candidate.entry, "STALE_CONFIRM") }
                }?.let(::listOf).orEmpty()
        } else usable
        matched.forEach { note(it.entry, if (!ready(it)) "STALE_CONFIRM" else "PRIORITY_WAIT") }
        chosen.forEach { note(it.entry, "SELECTABLE_${it.match}") }
        report(matched.size, chosen.size)
        return chosen.sortedWith(compareBy<IpCandidate>({ it.match.ordinal },
            { if (it.entry.state == NeighborState.STALE) 1 else 0 },
            { NeighborTable.rank(it.entry.ip, group) }, { NeighborTable.number(it.entry.ip) }))
    }
}
