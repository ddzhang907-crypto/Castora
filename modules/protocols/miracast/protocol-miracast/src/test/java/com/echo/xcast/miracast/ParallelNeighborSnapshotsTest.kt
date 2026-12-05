package com.echo.xcast.miracast

import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.platform.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ParallelNeighborSnapshotsTest {
    private val peer = P2pPeer("a0:11:22:33:44:55", null, "Windows", 7236)
    private val group = P2pGroup("p2p0", NeighborTable.ipv4("192.168.88.1")!!, listOf(peer), 1, 24)
    private fun arp(mac: String = peer.address, flags: String = "0x2", ip: String = "192.168.88.2") =
        "$ip 0x1 $flags $mac * p2p0"
    private fun neigh(state: String = "REACHABLE", mac: String = peer.address) =
        "192.168.88.2 dev p2p0 lladdr $mac $state"
    private val quiet = NeighborMonitor { _, _ -> awaitCancellation() }

    @Test fun arpParserRequiresCompleteEthernetUnicastMappingOnCurrentInterface() {
        val text = listOf(arp(), arp(flags = "0x0"), arp(mac = "00:00:00:00:00:00"),
            arp(mac = "ff:ff:ff:ff:ff:ff"), arp(flags = "0xa"),
            arp().replace("p2p0", "wlan0"), arp().replace("0x1", "0x6"), arp(ip = "300.1.1.1"))
        assertEquals(1, NeighborTable.parseArp(text.joinToString("\n"), "p2p0").size)
    }

    @Test fun arpNeverEnablesFuzzyOrSinglePeerFallbackAndRespectsConflictsAndClaims() {
        val exact = NeighborTable.parseArp(arp(), "p2p0").single()
        fun choices(entries: List<NeighborEntry>, early: Boolean = true, available: Boolean = true) =
            NeighborEvidence(early).candidates(NeighborSnapshot(1, entries), group, peer, true) { available }
        assertEquals(IpMatch.DEVICE_EXACT, choices(listOf(exact)).single().match)
        assertTrue(choices(listOf(exact), early = false).isEmpty())
        assertTrue(choices(listOf(exact), available = false).isEmpty())
        assertTrue(choices(listOf(exact.copy(mac = "a2:11:22:33:44:55"))).isEmpty())
        assertTrue(choices(listOf(exact.copy(mac = "b0:00:00:00:00:88"))).isEmpty())
        assertTrue(choices(listOf(exact, exact.copy(mac = "a2:11:22:33:44:55"))).isEmpty())
        assertTrue(choices(listOf(exact.copy(mac = "a2:11:22:33:44:55", state = NeighborState.REACHABLE),
            exact.copy(ip = NeighborTable.ipv4("192.168.88.3")!!, mac = "a4:11:22:33:44:55"))).isEmpty())
        val sharedAlias = group.copy(peers = listOf(peer, peer.copy(address = "a2:11:22:33:44:55",
            interfaceAddress = peer.address)))
        assertTrue(NeighborEvidence(true).candidates(NeighborSnapshot(1, listOf(exact)), sharedAlias, peer, true).isEmpty())
    }

    @Test fun arpStartsOneConnectionBeforeSlowDumpAndPollingPausesInsideConnection() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var arpReads = 0; var dumps = 0; var monitors = 0; var closed = 0; var attempts = 0
        val snapshots = ParallelNeighborSnapshots(
            NeighborReader { dumps++; delay(1200); neigh() },
            NeighborReader { arpReads++; arp() },
            NeighborMonitor { _, _ -> monitors++; try { awaitCancellation() } finally { closed++ } }, clock)
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), snapshots, clock,
            warmer = NeighborWarmer { _, _, _ -> }, earlyExactIp = true)
        resolver.connect("one", group, peer.address, 0) { candidate, _ ->
            attempts++
            assertEquals(0, clock.nowMs())
            assertEquals(NeighborState.ARP_COMPLETE, candidate.entry.state)
            delay(2000)
            assertEquals(1, arpReads)
            assertEquals(1, dumps)
            null
        }
        assertEquals(1, attempts); assertEquals(1, monitors); assertEquals(1, closed)
    }

    @Test fun permissionFailuresDisableOptionalSourcesButFullDumpStillConnects() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var arpReads = 0; var monitors = 0
        val snapshots = ParallelNeighborSnapshots(
            NeighborReader { if (clock.nowMs() >= 300) neigh() else "" },
            NeighborReader { arpReads++; throw IOException("denied") },
            NeighborMonitor { _, _ -> monitors++; throw IOException("denied") }, clock)
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), snapshots, clock,
            warmer = NeighborWarmer { _, _, _ -> }, earlyExactIp = true)
        resolver.connect("one", group, peer.address, 0) { candidate, _ ->
            assertEquals(300L, clock.nowMs())
            assertEquals(NeighborState.REACHABLE, candidate.entry.state)
            null
        }
        assertEquals(1, arpReads); assertEquals(1, monitors)
    }

    @Test fun eventWakesLongPollAndRejectsDumpStartedBeforeDeletion() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val events = Channel<Unit>(Channel.UNLIMITED)
        var hasAddress = false; var delayedOldDump = false
        val snapshots = ParallelNeighborSnapshots(NeighborReader {
            val old = hasAddress
            if (delayedOldDump) { delayedOldDump = false; delay(200) }
            if (old) neigh() else ""
        }, NeighborReader { throw IOException("denied") },
            NeighborMonitor { _, changed -> for (event in events) changed() }, clock)
        snapshots.observe(group.key) {
            snapshots.read(group.key)
            advanceTimeBy(10_010); runCurrent()
            val previous = snapshots.read(group.key)
            val wake = async { snapshots.awaitChange(group.key, previous, 1000) }
            hasAddress = true; events.send(Unit); runCurrent()
            assertTrue(wake.isCompleted)
            assertEquals(1, snapshots.read(group.key).entries.size)
            delayedOldDump = true
            advanceTimeBy(1000); runCurrent()
            hasAddress = false; events.send(Unit); runCurrent()
            assertTrue(snapshots.read(group.key).entries.isEmpty())
            advanceTimeBy(200); runCurrent()
            assertTrue(snapshots.read(group.key).entries.isEmpty())
        }
    }

    @Test fun observersAreSharedAndLastUserCancellationClosesMonitorAndReaders() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var monitors = 0; var closed = 0; var readerClosed = 0; var reads = 0
        val snapshots = ParallelNeighborSnapshots(
            NeighborReader { reads++; try { awaitCancellation() } finally { readerClosed++ } },
            NeighborReader { arp() },
            NeighborMonitor { _, _ -> monitors++; try { awaitCancellation() } finally { closed++ } }, clock)
        val first = launch { snapshots.observe(group.key) { awaitCancellation() } }
        val second = launch { snapshots.observe(group.key) { awaitCancellation() } }
        runCurrent()
        assertEquals(1, monitors); assertEquals(1, reads)
        first.cancelAndJoin()
        assertEquals(0, closed)
        second.cancelAndJoin()
        assertEquals(1, closed); assertEquals(1, readerClosed)
        snapshots.observe(group.copy(epoch = 2).key) {
            assertEquals(NeighborState.ARP_COMPLETE, snapshots.read(group.copy(epoch = 2).key).entries.single().state)
        }
        assertEquals(2, monitors); assertEquals(2, closed)
    }

    @Test fun arpRefreshDoesNotCountAsSecondStaleNeighborObservation() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val snapshots = ParallelNeighborSnapshots(NeighborReader { neigh("STALE", "a2:11:22:33:44:55") },
            NeighborReader { "" }, quiet, clock)
        val evidence = NeighborEvidence(true)
        snapshots.observe(group.key) {
            val first = snapshots.read(group.key)
            assertTrue(evidence.candidates(first, group, peer, false).isEmpty())
            advanceTimeBy(50); runCurrent()
            val second = snapshots.read(group.key)
            assertEquals(first.sequence, second.sequence)
            assertNotEquals(first.revision, second.revision)
            assertTrue(evidence.candidates(second, group, peer, false).isEmpty())
            advanceTimeBy(50); runCurrent()
            assertEquals(1, evidence.candidates(snapshots.read(group.key), group, peer, false).size)
        }
    }

    @Test fun fastRefreshDoesNotExtendLifetimeOfOldNeighborEntries() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var dumps = 0
        val snapshots = ParallelNeighborSnapshots(NeighborReader {
            if (++dumps > 1) delay(500)
            neigh()
        }, NeighborReader { "" }, quiet, clock)
        snapshots.observe(group.key) {
            assertEquals(1, snapshots.read(group.key).entries.size)
            advanceTimeBy(50); runCurrent()
            assertEquals(0L, snapshots.read(group.key).readFinishedAtMs)
            advanceTimeBy(75); runCurrent()
            assertTrue(snapshots.read(group.key).entries.isEmpty())
        }
    }

    @Test fun blockedSnapshotCannotOverrunOriginalDeadline() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), object : NeighborSnapshots {
            override suspend fun read(key: P2pGroupKey): NeighborSnapshot = awaitCancellation()
        }, clock)
        val failure = runCatching {
            resolver.connect("one", group, peer.address, 0) { _, _ -> fail("Unexpected TCP"); null }
        }.exceptionOrNull()
        assertTrue(failure is java.net.SocketTimeoutException)
        assertEquals(180_000L, clock.nowMs())
    }

    @Test fun arpCannotOverrideInvalidNeighborOrConflictingMac() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        for (dump in listOf(neigh("FAILED"), neigh("INCOMPLETE"), neigh("mystery"),
            "192.168.88.2 dev p2p0 INCOMPLETE", neigh(mac = "a2:11:22:33:44:55"),
            (3..15).joinToString("\n") { "192.168.88.$it dev p2p0 INCOMPLETE" } +
                "\n192.168.88.2 dev p2p0 INCOMPLETE")) {
            val snapshots = ParallelNeighborSnapshots(NeighborReader { dump }, NeighborReader { arp() }, quiet, clock)
            snapshots.observe(group.key) {
                snapshots.read(group.key)
                runCurrent()
                assertTrue(NeighborEvidence(true).candidates(snapshots.read(group.key), group, peer, true).isEmpty())
            }
        }
    }

    @Test fun newGroupCannotReuseOldArpAndCancellationLeavesNoPollers() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var address = arp()
        var arpReads = 0
        val snapshots = ParallelNeighborSnapshots(NeighborReader { "" },
            NeighborReader { arpReads++; address }, quiet, clock)
        snapshots.observe(group.key) {
            snapshots.read(group.key); runCurrent()
            assertEquals(1, snapshots.read(group.key).entries.size)
        }
        address = ""
        snapshots.observe(group.copy(epoch = 2).key) {
            assertTrue(snapshots.read(group.copy(epoch = 2).key).entries.isEmpty())
        }
        val completedReads = arpReads
        advanceTimeBy(1000)
        assertEquals(completedReads, arpReads)
    }

    @Test fun silentAddressSourcesStillRespectOriginalThreeMinuteDeadline() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val snapshots = ParallelNeighborSnapshots(NeighborReader { "" }, NeighborReader { "" }, quiet, clock)
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), snapshots, clock, earlyExactIp = true)
        val startup = MiracastStartup(0, clock)
        val failure = runCatching {
            resolver.connect("one", group, peer.address, 0, startup) { _, _ -> fail("Unexpected TCP"); null }
        }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals(180_000L, clock.nowMs())
    }

    @Test fun lateArpAtOneTwoAndAlmostThreeMinutesCanConnectWithoutRenewingDeadline() = runTest {
        for (readyAt in listOf(60_000L, 120_000L, 179_000L)) {
            val began = testScheduler.currentTime
            val clock = MonotonicClock { testScheduler.currentTime - began }
            val snapshots = ParallelNeighborSnapshots(NeighborReader { "" },
                NeighborReader { if (clock.nowMs() >= readyAt) arp() else "" }, quiet, clock)
            val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), snapshots, clock,
                warmer = NeighborWarmer { _, _, _ -> }, earlyExactIp = true)
            val startup = MiracastStartup(0, clock)
            resolver.connect("one", group, peer.address, 0, startup) { _, _ ->
                assertTrue(clock.nowMs() in readyAt..readyAt + 250)
                assertEquals(180_000L, startup.deadlineMs)
                null
            }
        }
    }
}
