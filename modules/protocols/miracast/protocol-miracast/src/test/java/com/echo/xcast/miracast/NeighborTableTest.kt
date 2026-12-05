package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.*
import org.junit.Assert.*
import org.junit.Test

class NeighborTableTest {
    @Test fun earlyIpOnlySkipsStaleConfirmationForAnUnambiguousExactOwner() {
        val exact = entry(state = NeighborState.STALE)
        val evidence = NeighborEvidence(earlyExactIp = true)
        assertEquals(IpMatch.DEVICE_EXACT,
            evidence.candidates(NeighborSnapshot(1, listOf(exact)), group, peer, false).single().match)
        val fuzzy = exact.copy(mac = "a0:11:22:33:44:56")
        assertTrue(evidence.candidates(NeighborSnapshot(2, listOf(fuzzy)), group, peer, false).isEmpty())
        assertEquals(1, evidence.candidates(NeighborSnapshot(3, listOf(fuzzy)), group, peer, false).size)
        val conflict = exact.copy(mac = "d0:aa:bb:cc:dd:ee")
        assertTrue(evidence.candidates(NeighborSnapshot(4, listOf(exact, conflict)), group, peer, true).isEmpty())
        val other = peer.copy(address = "c0:11:22:33:44:55", interfaceAddress = peer.address)
        assertTrue(evidence.candidates(NeighborSnapshot(5, listOf(exact)),
            group.copy(peers = listOf(peer, other)), peer, true).isEmpty())
        for (state in listOf(NeighborState.FAILED, NeighborState.INCOMPLETE, NeighborState.UNKNOWN)) {
            assertTrue(evidence.candidates(NeighborSnapshot(6, listOf(exact.copy(state = state))),
                group, peer, true).isEmpty())
        }
    }

    private val peer = P2pPeer("a0:11:22:33:44:55", "b0:66:77:88:99:aa", "phone", 7236)
    private val group = P2pGroup("p2p0", ip("192.168.88.254"), listOf(peer), epoch = 7, prefixLength = 24)
    private fun ip(value: String) = requireNotNull(NeighborTable.ipv4(value))
    private fun entry(address: String = "192.168.88.2", mac: String = peer.address, state: NeighborState = NeighborState.REACHABLE) =
        NeighborEntry(ip(address), mac, state)
    private fun select(entries: List<NeighborEntry>, topology: P2pGroup = group, fallback: Boolean = false) =
        NeighborEvidence().candidates(NeighborSnapshot(1, entries), topology, peer, fallback)

    @Test fun auditRetainsMissingMacEvidenceWithoutAdmittingItAsACandidate() {
        val raw = "192.168.88.2 dev p2p0 INCOMPLETE\n" +
            "192.168.88.3 dev p2p0 lladdr ${peer.address} FAILED\n" +
            "192.168.88.4 dev wlan0 INCOMPLETE"
        val audit = linkedMapOf<String, Int>()
        val unresolved = mutableListOf<String>()
        val parsed = NeighborTable.parse(raw, "p2p0", audit, unresolved)
        assertEquals(NeighborTable.parse(raw, "p2p0"), parsed)
        assertEquals(2, audit["ipv4Rows"])
        assertEquals(1, audit["missingMac"])
        assertEquals(1, audit["state_INCOMPLETE"])
        assertEquals(1, audit["state_FAILED"])
        assertEquals(listOf(entry("192.168.88.3", state = NeighborState.FAILED)), parsed)
        assertTrue(select(parsed, fallback = true).isEmpty())
        assertEquals(listOf("192.168.88.2/INCOMPLETE:missingMac"), unresolved)
        NeighborTable.parse((1..100).joinToString("\n") { "192.168.88.$it dev p2p0 FAILED" }, "p2p0", unresolved = unresolved)
        assertEquals(8, unresolved.size)
    }

    @Test fun diagnosticExplainsRejectedCandidatesWithoutChangingStaleOrClaimPolicy() {
        val observed = NeighborEvidence()
        val plain = NeighborEvidence()
        val entries = listOf(entry(state = NeighborState.STALE),
            entry("192.168.88.3", state = NeighborState.FAILED), entry("192.168.88.4"))
        val reports = mutableListOf<NeighborDecision>()
        for (sequence in 1L..2L) {
            val snapshot = NeighborSnapshot(sequence, entries)
            val available: (NeighborEntry) -> Boolean = { it.ip != ip("192.168.88.4") }
            assertEquals(plain.candidates(snapshot, group, peer, false, available = available),
                observed.candidates(snapshot, group, peer, false, reports::add, available))
        }
        assertEquals(mapOf("STALE_CONFIRM" to 1, "STATE_FAILED" to 1, "CLAIMED" to 1), reports[0].reasons)
        assertEquals(0, reports[0].usable)
        assertEquals(1, reports[1].usable)
        assertEquals(1, reports[1].reasons["SELECTABLE_DEVICE_EXACT"])
    }

    @Test fun parserRejectsMalformedIpsMacsInterfacesAndConflictingStates() {
        val text = listOf(
            "192.168.88.2 dev p2p0 lladdr A0:11:22:33:44:55 REACHABLE",
            "192.168.88.3 dev p2p0-other lladdr ${peer.address} REACHABLE",
            "192.168.88.300 dev p2p0 lladdr ${peer.address} REACHABLE",
            "192.168.88.4 dev p2p0 lladdr 00:00:00:00:00:00 REACHABLE",
            "192.168.88.5 dev p2p0 lladdr ff:ff:ff:ff:ff:ff REACHABLE",
            "fe80::1 dev p2p0 lladdr ${peer.address} REACHABLE",
            "192.168.88.6 dev p2p0 lladdr ${peer.address} STALE",
            "192.168.88.6 dev p2p0 lladdr ${peer.address} FAILED",
        ).joinToString("\n")
        val parsed = NeighborTable.parse(text, "p2p0")
        assertEquals(listOf(entry(), entry("192.168.88.6", state = NeighborState.UNKNOWN)), parsed)
        assertNull(NeighborTable.ipv4("127.1"))
        assertNull(NeighborTable.ipv4("localhost"))
    }

    @Test fun sourceExactThenDeviceExactThenUniqueFuzzy() {
        val candidates = select(listOf(entry("192.168.88.3"), entry("192.168.88.4", "a0:11:22:33:44:56"),
            entry("192.168.88.2", peer.interfaceAddress!!)))
        assertEquals(listOf(IpMatch.SOURCE_EXACT, IpMatch.DEVICE_EXACT, IpMatch.DEVICE_FUZZY), candidates.map { it.match })
        assertEquals(IpMatch.SOURCE_FUZZY, select(listOf(entry(mac = "b0:66:77:88:99:bb"))).single().match)
        assertTrue(select(listOf(entry(mac = "b0:66:77:88:98:bb"))).isEmpty()) // three differing characters
    }

    @Test fun fuzzyNeedsOneNeighborMacAndOnePhysicalOwner() {
        val fuzzy = entry(mac = "a0:11:22:33:44:56")
        assertTrue(select(listOf(fuzzy, entry("192.168.88.3", "a0:11:22:33:44:57"))).isEmpty())
        val other = peer.copy(address = "a0:11:22:33:44:58", interfaceAddress = null)
        assertTrue(select(listOf(fuzzy), group.copy(peers = listOf(peer, other))).isEmpty())
        assertTrue(select(listOf(entry(mac = other.address)), group.copy(peers = listOf(peer, other))).isEmpty())
        assertTrue(select(listOf(entry()), group.copy(peers = listOf(peer, other.copy(interfaceAddress = peer.address)))).isEmpty())
    }

    @Test fun sameMacMaySupplySeveralIpsAndActualSubnetWinsIncludingDotOne() {
        val candidates = select(listOf(entry("192.168.49.2"), entry("10.2.3.4"), entry("192.168.88.1"), entry("192.168.88.3")))
        assertEquals(listOf("192.168.88.1", "192.168.88.3", "10.2.3.4", "192.168.49.2"), candidates.map { it.entry.ip.hostAddress })
        val fuzzy = listOf(entry("192.168.88.2", "a0:11:22:33:44:56"), entry("192.168.88.3", "a0:11:22:33:44:56"))
        assertEquals(2, select(fuzzy).size)
    }

    @Test fun invalidStatesAndUnsafeAddressesNeverBecomeTimeoutFallbacks() {
        val excluded = listOf("192.168.88.254", "192.168.88.0", "192.168.88.255", "127.0.0.2", "224.0.0.2", "0.1.2.3", "255.255.255.255", "8.8.8.8")
        excluded.forEach { assertTrue(it, select(listOf(entry(it)), fallback = true).isEmpty()) }
        listOf(NeighborState.FAILED, NeighborState.INCOMPLETE, NeighborState.UNKNOWN).forEach {
            assertTrue(select(listOf(entry(state = it)), fallback = true).isEmpty())
        }
        assertTrue(select(listOf(entry(), entry(mac = "d0:aa:bb:cc:dd:ee")), fallback = true).isEmpty())
    }

    @Test fun staleRequiresTwoDistinctConsecutiveSnapshotsAndResetsOnFailureAbsenceOrGroup() {
        val evidence = NeighborEvidence()
        val record = entry(state = NeighborState.STALE)
        fun read(sequence: Long, entries: List<NeighborEntry> = listOf(record), success: Boolean = true, topology: P2pGroup = group) =
            evidence.candidates(NeighborSnapshot(sequence, entries, success), topology, peer, false)
        assertTrue(read(1).isEmpty()); assertTrue(read(1).isEmpty())
        assertEquals(1, read(2).size)
        assertTrue(read(3, success = false).isEmpty()); assertTrue(read(4).isEmpty())
        assertEquals(1, read(5).size)
        assertTrue(read(6, emptyList()).isEmpty()); assertTrue(read(7).isEmpty())
        assertTrue(read(8, topology = group.copy(epoch = 8)).isEmpty())
        assertEquals(1, read(9, topology = group.copy(epoch = 8)).size)
        assertTrue(read(11, topology = group.copy(epoch = 8)).isEmpty())
    }

    @Test fun pendingExactStaleDoesNotFallThroughToFuzzy() {
        val evidence = NeighborEvidence()
        val records = listOf(entry(state = NeighborState.STALE), entry("192.168.88.3", "a0:11:22:33:44:56"))
        assertTrue(evidence.candidates(NeighborSnapshot(1, records), group, peer, false).isEmpty())
        assertEquals(listOf(IpMatch.DEVICE_EXACT, IpMatch.DEVICE_FUZZY),
            evidence.candidates(NeighborSnapshot(2, records), group, peer, false).map { it.match })
    }

    @Test fun linkLocalWaitsForTimeoutEvenWhenItIsTheGroupSubnet() {
        val record = entry("169.254.2.3")
        listOf(group, group.copy(localAddress = ip("169.254.2.1"), prefixLength = 16)).forEach {
            assertTrue(select(listOf(record), it).isEmpty())
            assertEquals(1, select(listOf(record), it, fallback = true).size)
        }
    }

    @Test fun unmatchedFallbackRequiresOnePhysicalPeerAndOneUsableIp() {
        val record = entry(mac = "d0:aa:bb:cc:dd:ee")
        assertTrue(select(listOf(record)).isEmpty())
        assertEquals(IpMatch.SINGLE_PEER, select(listOf(record), fallback = true).single().match)
        assertTrue(select(listOf(record, record.copy(ip = ip("192.168.88.3"))), fallback = true).isEmpty())
        assertTrue(select(listOf(record), group.copy(peers = listOf(peer, peer.copy(address = "e0:11:aa:bb:cc:dd"))), true).isEmpty())
    }
}
