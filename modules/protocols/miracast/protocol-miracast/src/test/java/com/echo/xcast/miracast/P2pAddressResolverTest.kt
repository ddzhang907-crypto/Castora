package com.echo.xcast.miracast

import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.common.LogSink
import com.echo.xcast.miracast.platform.*
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class P2pAddressResolverTest {
    @Test fun fastRetryRevalidatesAddressesAndWaitsForCleanupBeforeRetry() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val startup = MiracastStartup(0, clock)
        val claims = P2pAddressClaims()
        val resolving = resolver(reader = NeighborReader {
            line(if (clock.nowMs() < 600) "192.168.88.2" else "192.168.88.3")
        }, claims = claims)
        val starts = mutableListOf<Long>()
        val addresses = mutableListOf<String>()
        var liveAttempt = false
        var cleanups = 0
        resolving.connect("fast", group, peer.address, 0, startup) { candidate, _ ->
            assertFalse(liveAttempt)
            assertEquals(starts.size, cleanups)
            liveAttempt = true
            starts += clock.nowMs()
            addresses += candidate.entry.ip.hostAddress!!
            try {
                assertFalse(claims.available("other", group.key, candidate.entry))
                val window = startup.beginConnect()
                if (starts.size < 3) {
                    delay(window)
                    java.net.SocketTimeoutException("no SYN response")
                } else {
                    delay(3)
                    startup.connected()
                    null
                }
            } finally {
                liveAttempt = false
                cleanups++
            }
        }
        assertEquals(listOf(0L, 350L, 700L), starts)
        assertEquals(listOf("192.168.88.2", "192.168.88.2", "192.168.88.3"), addresses)
        assertEquals(3, cleanups)
        assertEquals(703L, clock.nowMs())
        assertTrue(claims.available("other", group.key, NeighborTable.parse(line(), "p2p0").single()))
    }

    @Test fun cancellingFastRetryDuringBackoffDoesNotStartAnotherAttempt() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val startup = MiracastStartup(0, clock)
        var attempts = 0
        var cleaned = false
        val job = launch {
            resolver().connect("fast", group, peer.address, 0, startup) { _, _ ->
                attempts++
                try {
                    delay(startup.beginConnect())
                    java.net.SocketTimeoutException()
                } finally { cleaned = true }
            }
        }
        advanceTimeBy(325)
        assertEquals(1, attempts)
        assertTrue(cleaned)
        job.cancelAndJoin()
        advanceTimeBy(2000)
        assertEquals(1, attempts)
    }

    @Test fun earlyExactStaleStartsTcpOnFirstSnapshotWithoutWaitingForArpProbe() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var reads = 0
        var cancelled = false
        val resolving = P2pAddressResolver(MutableStateFlow(P2pState(group)),
            SharedNeighborSnapshots(NeighborReader { reads++; line(state = "STALE") }, clock), clock,
            warmer = NeighborWarmer { _, _, _ ->
                try { awaitCancellation() } finally { cancelled = true }
            }, earlyExactIp = true)
        resolving.connect("one", group, peer.address, 0) { candidate, _ ->
            assertEquals(0L, clock.nowMs())
            assertEquals(NeighborState.STALE, candidate.entry.state)
            yield()
            null
        }
        assertEquals(1, reads)
        assertTrue(cancelled)
    }

    private val peer = P2pPeer("a0:11:22:33:44:55", null, "phone", 7236)
    private val group = P2pGroup("p2p0", NeighborTable.ipv4("192.168.88.1")!!, listOf(peer), 1, 24)
    private fun line(ip: String = "192.168.88.2", mac: String = peer.address, state: String = "REACHABLE") = "$ip dev p2p0 lladdr $mac $state"
    private fun TestScope.resolver(state: MutableStateFlow<P2pState> = MutableStateFlow(P2pState(group)),
        reader: NeighborReader = NeighborReader { line() }, claims: P2pAddressClaims = P2pAddressClaims()): P2pAddressResolver {
        val clock = MonotonicClock { testScheduler.currentTime }
        return P2pAddressResolver(state, SharedNeighborSnapshots(reader, clock), clock, claims = claims,
            warmer = NeighborWarmer { _, _, _ -> })
    }

    @Test fun freshDelayedNeighborConnectsImmediatelyAndDoesNotWaitForWarmup() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val reads = mutableListOf<Long>()
        val claims = P2pAddressClaims()
        val entry = NeighborTable.parse(line(state = "DELAY"), group.interfaceName).single()
        var warming = false; var warmCancelled = false
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)),
            SharedNeighborSnapshots(NeighborReader { reads += clock.nowMs(); line(state = "DELAY") }, clock),
            clock, claims = claims, warmer = NeighborWarmer { _, _, _ ->
                warming = true
                try { awaitCancellation() } finally { warmCancelled = true }
            })
        resolver.connect("one", group, peer.address, 0) { _, _ ->
            assertEquals(0L, clock.nowMs())
            assertFalse(claims.available("other", group.key, entry))
            yield() // Let the advisory probe start while TCP is in progress.
            assertTrue(warming)
            null
        }
        assertEquals(listOf(0L), reads)
        assertTrue(claims.available("other", group.key, entry))
        assertTrue(warmCancelled)
        assertEquals(0L, clock.nowMs())
    }

    @Test fun expiredSnapshotIsRefreshedBeforeConnectingAndChangedAddressIsNotReused() = runTest {
        var now = 0L
        var currentIp = "192.168.88.2"
        val claims = P2pAddressClaims()
        val original = NeighborTable.parse(line(currentIp), group.interfaceName).single()
        val clock = MonotonicClock {
            if (now == 0L && !claims.available("other", group.key, original)) {
                // Simulate a scheduling pause after claiming, independently of diagnostic output.
                now = 150
                currentIp = "192.168.88.3"
            }
            now
        }
        val state = MutableStateFlow(P2pState(group))
        var reads = 0
        val resolver = P2pAddressResolver(state,
            SharedNeighborSnapshots(NeighborReader { reads++; line(currentIp) }, clock), clock,
            claims = claims, warmer = NeighborWarmer { _, _, _ -> })
        resolver.connect("one", group, peer.address, 0) { candidate, _ ->
            assertEquals(currentIp, candidate.entry.ip.hostAddress)
            assertEquals(150L, clock.nowMs()); null
        }
        assertEquals(2, reads)
    }

    @Test fun advisoryWarmupFailureDoesNotFailOrDelayTcp() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var attempts = 0; var warms = 0
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)),
            SharedNeighborSnapshots(NeighborReader { line(state = "DELAY") }, clock), clock,
            warmer = NeighborWarmer { _, _, _ -> warms++; throw IOException("advisory send failed") })
        resolver.connect("one", group, peer.address, 0) { _, _ ->
            attempts++; yield(); null
        }
        assertEquals(0L, clock.nowMs())
        assertEquals(1, attempts); assertEquals(1, warms)
    }

    @Test fun waitTraceSeparatesReaderTimeMissingMacAndStaleConfirmationFromJoinTime() = runTest {
        advanceTimeBy(1000)
        val clock = MonotonicClock { testScheduler.currentTime }
        val logs = mutableListOf<String>()
        val stages = mutableListOf<String>()
        var reads = 0
        val reader = NeighborReader {
            delay(10)
            when (++reads) {
                1 -> ""
                2 -> "192.168.88.2 dev p2p0 INCOMPLETE"
                3, 4 -> line(state = "STALE")
                else -> line()
            }
        }
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), SharedNeighborSnapshots(reader, clock),
            clock, LogSink { _, message, _ -> logs += message }, warmer = NeighborWarmer { _, _, _ -> })
        val startup = MiracastStartup(900, clock, diagnostic = stages::add)
        resolver.connect("one", group, peer.address, 900, startup) { candidate, _ ->
            assertEquals("192.168.88.2", candidate.entry.ip.hostAddress)
            assertEquals(1340L, testScheduler.currentTime)
            null
        }
        startup.report("connected", force = true)
        val summary = stages.last()
        assertTrue(summary.contains("neighbor_first_requested=100"))
        assertTrue(summary.contains("neighbor_first_returned=110"))
        assertTrue(summary.contains("neighbor_ipv4_seen=220"))
        assertTrue(summary.contains("neighbor_peer_mac_seen=330"))
        assertTrue(summary.contains("neighbor_usable=440"))
        assertTrue(summary.contains("ip_revalidated=440"))
        assertTrue(summary.contains("neighborReads=5") && summary.contains("neighborReadMaxMs=10"))
        assertFalse(stages.any { "startup stage=" in it })
        assertFalse(logs.any { "IP wait" in it }) // Fast discovery needs no per-snapshot dumps.
    }

    @Test fun dhcpHintPrimesNeighborButOnlyVerifiedArpCanStartTcp() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        var primedAt: Long? = null
        var probes = 0
        val logs = mutableListOf<String>()
        val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)), SharedNeighborSnapshots(NeighborReader {
            if (primedAt?.let { clock.nowMs() - it >= 100 } == true) line()
            else "192.168.88.2 dev p2p0 INCOMPLETE"
        }, clock), clock, LogSink { _, message, _ -> logs += message },
            warmer = NeighborWarmer { _, remote, _ ->
                assertEquals("192.168.88.2", remote.hostAddress)
                probes++; primedAt = clock.nowMs()
            }, dhcpReader = DhcpLeaseReader {
                if (clock.nowMs() >= 250) "200 ${peer.address} 192.168.88.2 phone *" else ""
            }, wallTimeSeconds = { 100 })
        resolver.connect("one", group, peer.address, 0) { candidate, _ ->
            assertEquals(400L, clock.nowMs())
            assertEquals(IpMatch.DEVICE_EXACT, candidate.match)
            assertEquals(NeighborState.REACHABLE, candidate.entry.state)
            null
        }
        assertEquals(1, probes)
        assertEquals(1, logs.count { "DHCP neighbor probe" in it })
    }

    @Test fun missingOrSlowDhcpReaderCannotBlockKnownNeighborAndIsCancelled() = runTest {
        for (slow in listOf(false, true)) {
            val clock = MonotonicClock { testScheduler.currentTime }
            var finished = false
            val resolver = P2pAddressResolver(MutableStateFlow(P2pState(group)),
                SharedNeighborSnapshots(NeighborReader { delay(10); line() }, clock), clock,
                warmer = NeighborWarmer { _, _, _ -> error("Reachable neighbor needs no probe") },
                dhcpReader = DhcpLeaseReader {
                    try { if (slow) awaitCancellation() else throw IOException("permission denied") }
                    finally { finished = true }
                })
            val start = clock.nowMs()
            resolver.connect("one", group, peer.address, start) { _, _ ->
                assertEquals(10L, clock.nowMs() - start); null
            }
            assertTrue(finished)
        }
    }

    @Test fun leaseAloneCannotConnectAndLateReadAfterGroupReplacementCannotProbe() = runTest {
        for (retireDuringRead in listOf(false, true)) {
            val state = MutableStateFlow(P2pState(group))
            val clock = MonotonicClock { testScheduler.currentTime }
            var probes = 0
            val resolver = P2pAddressResolver(state, SharedNeighborSnapshots(NeighborReader { "" }, clock), clock,
                warmer = NeighborWarmer { _, _, _ -> probes++ },
                dhcpReader = DhcpLeaseReader {
                    if (retireDuringRead) {
                        delay(50)
                        state.value = P2pState(group.copy(epoch = 2))
                    }
                    "200 ${peer.address} 192.168.88.2 phone *"
                }, wallTimeSeconds = { 100 })
            val job = launch {
                resolver.connect("one", group, peer.address, clock.nowMs()) { _, _ -> error("DHCP is not TCP evidence") }
            }
            advanceTimeBy(800); runCurrent()
            if (!retireDuringRead) assertTrue(job.isActive)
            else assertTrue(job.isCancelled)
            job.cancelAndJoin()
            assertEquals(if (retireDuringRead) 0 else 1, probes)
        }
    }

    @Test fun waitTraceBoundsChangingStatesAndThrottlesUnchangedPolls() {
        var now = 100L
        val logs = mutableListOf<String>()
        var formatted = 0
        val trace = AddressWaitTrace(0, MonotonicClock { now }, logs::add)
        repeat(100) { trace.record("same") { formatted++; "empty" } }
        assertEquals(0, formatted)
        repeat(100) { trace.record("state-$it") { formatted++; "changed" } }
        assertTrue(logs.isEmpty())
        now = 1000
        trace.record("state-99") { formatted++; "slow snapshot" }
        assertEquals(1, logs.size)
        now = 30_999
        trace.record("state-99") { formatted++; "still waiting" }
        assertEquals(1, logs.size)
        now = 31_000
        trace.record("state-99") { formatted++; "summary" }
        assertEquals(2, logs.size)
        assertEquals(2, formatted)
        assertTrue(logs.last().contains("transitions=101"))
    }

    @Test fun pollsSharedSnapshotsOncePerIntervalAndRetiresFailedStaleEvidence() = runTest {
        var reads = 0
        val snapshots = SharedNeighborSnapshots(NeighborReader { reads++; if (reads == 2) throw IOException("temporary"); line(state = "STALE") },
            MonotonicClock { testScheduler.currentTime })
        val first = snapshots.read(group.key)
        assertSame(first, snapshots.read(group.key)); assertEquals(1, reads)
        advanceTimeBy(100)
        assertFalse(snapshots.read(group.key).successful)
        advanceTimeBy(100)
        assertTrue(snapshots.read(group.key).successful)
        assertEquals(3, reads)
        assertEquals(4L, snapshots.read(group.copy(epoch = 2).key).sequence)
    }

    @Test fun rotatesCandidatesUntilOneSharedDeadlineWithoutResettingIt() = runTest {
        val attempts = mutableListOf<String>()
        val multi = resolver(reader = NeighborReader { line() + "\n" + line("192.168.88.3") })
        val failure = runCatching { multi.connect("one", group, peer.address, 0) { candidate, _ ->
            attempts += candidate.entry.ip.hostAddress!!; IOException("wrong IP")
        } }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(listOf("192.168.88.2", "192.168.88.3"), attempts.take(2))
        assertTrue(attempts.zipWithNext().all { it.first != it.second })
        assertEquals(180_000L, testScheduler.currentTime)
        attempts.clear()
        val joined = testScheduler.currentTime
        runCatching { resolver().connect("one", group, peer.address, joined) { candidate, _ ->
            attempts += candidate.entry.ip.hostAddress!!; IOException("not ready")
        } }
        assertTrue(attempts.size > 2)
        assertTrue(attempts.all { it == "192.168.88.2" })
        assertEquals(joined + 180_000, testScheduler.currentTime)
    }

    @Test fun timeoutFallbackAndLateExactCandidatesKeepTheOriginalJoinDeadline() = runTest {
        val fallback = resolver(reader = NeighborReader { line(mac = "d0:aa:bb:cc:dd:ee") })
        fallback.connect("one", group, peer.address, 0) { candidate, _ ->
            assertTrue(testScheduler.currentTime in 30_000..31_000)
            assertEquals(IpMatch.SINGLE_PEER, candidate.match); null
        }
        val joined = testScheduler.currentTime
        var attempts = 0
        resolver(reader = NeighborReader { line(if (testScheduler.currentTime - joined < 1000) "192.168.88.2" else "192.168.88.3") })
            .connect("one", group, peer.address, joined) { candidate, _ ->
                attempts++
                if (candidate.entry.ip.hostAddress == "192.168.88.3") null else IOException("old lease")
            }
        assertTrue(attempts > 2)
        assertEquals(joined + 1000, testScheduler.currentTime)
    }

    @Test fun discoversAddressesAtSixtyOneTwentyAndOneSeventyNineSeconds() = runTest {
        for (ready in listOf(60_000L, 120_000L, 179_000L)) {
            val joined = testScheduler.currentTime
            resolver(reader = NeighborReader { if (testScheduler.currentTime - joined >= ready) line() else "" })
                .connect("late", group, peer.address, joined) { _, _ ->
                    assertTrue(testScheduler.currentTime - joined in ready until 180_000)
                    null
                }
        }
    }

    @Test fun reachableAddressConnectsImmediatelyAndOnlyFailuresWaitBeforeRetry() = runTest {
        val reads = mutableListOf<Long>()
        val tried = mutableListOf<Long>()
        resolver(reader = NeighborReader { reads += testScheduler.currentTime; line() })
            .connect("one", group, peer.address, 0) { _, _ ->
                tried += testScheduler.currentTime
                if (tried.size == 1) IOException("refused") else null
            }
        assertEquals(0L, reads.first())
        assertEquals(listOf(0L, 250L), tried)
        val joined = testScheduler.currentTime
        resolver(reader = NeighborReader { if (testScheduler.currentTime - joined < 700) "" else line() })
            .connect("late", group, peer.address, joined) { _, _ ->
                assertEquals(joined + 700, testScheduler.currentTime); null
            }
    }

    @Test fun delayedNeighborIsWarmedOnceAndRetiredPeerIsRejectedBeforeRetry() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val state = MutableStateFlow(P2pState(group))
        var probes = 0
        val resolver = P2pAddressResolver(state, SharedNeighborSnapshots(NeighborReader { line(state = "DELAY") }, clock),
            clock, warmer = NeighborWarmer { local, remote, port ->
                assertEquals(group.localAddress, local); assertEquals("192.168.88.2", remote.hostAddress)
                assertEquals(7236, port); probes++
            })
        var attempts = 0
        resolver.connect("one", group, peer.address, 0) { _, _ ->
            attempts++; yield(); if (attempts == 1) IOException("refused") else null
        }
        assertEquals(1, probes); assertEquals(250L, testScheduler.currentTime)
        var cancelledAttempts = 0
        val job = launch {
            resolver.connect("cancelled", group, peer.address, testScheduler.currentTime) { _, _ ->
                cancelledAttempts++; IOException("retry after peer leaves")
            }
        }
        runCurrent(); state.value = P2pState(group.copy(peers = emptyList()))
        job.join(); assertTrue(job.isCancelled)
        assertEquals(1, cancelledAttempts)
    }

    @Test fun refreshesInterfaceAliasAndPortBeforeAnAttemptAndRejectsRetiredEpoch() = runTest {
        val state = MutableStateFlow(P2pState(group))
        val updated = peer.copy(interfaceAddress = "d0:aa:bb:cc:dd:ee", rtspPort = 8554)
        val resolving = resolver(state, NeighborReader {
            state.value = P2pState(group.copy(peers = listOf(updated)))
            line(mac = updated.interfaceAddress!!)
        })
        resolving.connect("one", group, peer.address, 0) { candidate, currentPeer ->
            assertEquals(IpMatch.SOURCE_EXACT, candidate.match); assertEquals(8554, currentPeer.rtspPort); null
        }
        val retired = resolver(state, NeighborReader { state.value = P2pState(group.copy(epoch = 2)); line() })
        assertTrue(runCatching { retired.connect("old", group, peer.address, 0) { _, _ -> fail("retired group"); null } }
            .exceptionOrNull() is CancellationException)
    }

    @Test fun claimsProtectBothIpAndMacUntilAttemptCleanupAndReleaseOnCancellation() = runTest {
        val claims = P2pAddressClaims()
        val resolving = resolver(claims = claims)
        val started = CompletableDeferred<IpCandidate>()
        var cleaned = false
        val job = launch {
            resolving.connect("one", group, peer.address, 0) { candidate, _ ->
                try { started.complete(candidate); awaitCancellation() } finally { cleaned = true }
            }
        }
        val candidate = started.await()
        assertFalse(claims.available("two", group.key, candidate.entry))
        assertFalse(claims.available("two", group.key, candidate.entry.copy(ip = NeighborTable.ipv4("192.168.88.3")!!)))
        assertFalse(claims.available("two", group.key, candidate.entry.copy(mac = "d0:aa:bb:cc:dd:ee")))
        assertFalse(claims.acquire("two", candidate) { true })
        job.cancelAndJoin()
        assertTrue(cleaned)
        assertTrue(claims.acquire("two", candidate) { true })
        claims.release("two")
    }

    @Test fun failedAttemptReleasesClaimBeforeNextCandidate() = runTest {
        val claims = P2pAddressClaims()
        val resolving = resolver(reader = NeighborReader { line() + "\n" + line("192.168.88.3") }, claims = claims)
        var count = 0
        resolving.connect("one", group, peer.address, 0) { candidate, _ ->
            count++
            assertFalse(claims.available("two", group.key, candidate.entry))
            if (count == 1) IOException("first failed") else null
        }
        assertEquals(2, count)
    }

    @Test fun concurrentSourcesCannotAcquireTheSameAddress() {
        val claims = P2pAddressClaims()
        val candidate = IpCandidate(group.key, NeighborTable.parse(line(), group.interfaceName).single(), IpMatch.DEVICE_EXACT)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val barrier = java.util.concurrent.CyclicBarrier(2)
        try {
            val results = listOf("one", "two").map { owner ->
                workers.submit<Boolean> { barrier.await(); claims.acquire(owner, candidate) { true } }
            }
            assertEquals(1, results.count { it.get(2, java.util.concurrent.TimeUnit.SECONDS) })
        } finally { workers.shutdownNow(); claims.release("one"); claims.release("two") }
    }
}
