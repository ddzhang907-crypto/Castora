package com.echo.xcast.miracast

import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.platform.*
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class P2pNegotiationFallbackTest {
    @Test fun autonomousGoSuccessDoesNotStartDiscovery() = runTest {
        val group = startP2pReceiver({ "GO" }) { error("must not negotiate") }
        assertEquals("GO", group)
    }

    @Test fun exhaustedChannelAttemptsEnterNegotiationOnce() = runTest {
        val channels = mutableListOf<Int>()
        var creates = 0
        var negotiations = 0
        val failure = IllegalStateException("create rejected")
        val group = startP2pReceiver({
            startP2pGroupWithFallback(P2pChannelSelection(149, 6), configure = {
                channels += it; true
            }, create = { creates++; throw failure }, rejected = { _, _ -> })
        }) {
            assertSame(failure, it)
            negotiations++
        }
        assertNull(group)
        assertEquals(listOf(149, 6, 0), channels)
        assertEquals(3, creates)
        assertEquals(1, negotiations)
    }

    @Test fun cancellationOrUnsettledCreationNeverStartsNegotiation() = runTest {
        for (failure in listOf(CancellationException("stop"), UncertainP2pGroupException(Exception("callback missing")))) {
            val result = runCatching { startP2pReceiver({ throw failure }) { error("must not discover") } }
            assertSame(failure, result.exceptionOrNull())
        }
    }

    @Test fun negotiationSetupFailureIsReported() = runTest {
        val failure = IllegalStateException("P2P disabled")
        val caught = runCatching { startP2pReceiver({ error("create rejected") }) { throw failure } }.exceptionOrNull()
        assertSame(failure, caught)
    }

    @Test fun clientTopologyContainsOnlyRemoteOwnerAndGoContainsClients() {
        assertFalse(p2pGroupBlocksAdditionalSources(isGroupOwner = true))
        assertTrue(p2pGroupBlocksAdditionalSources(isGroupOwner = false))
        assertEquals(listOf("phone"), p2pSourceDevices(false, "phone", listOf("self", "unrelated")))
        assertEquals(listOf("phone", "tablet"), p2pSourceDevices(true, "self", listOf("phone", "tablet")))
        assertTrue(p2pSourceDevices(false, null, listOf("self")).isEmpty())
    }

    @Test fun callbackAndTimeoutHandOffEachIncomingRequestOnlyOnce() {
        val approved = mutableListOf<String>()
        val requests = P2pGoIntentRequest { approved += it }
        val first = requests.begin("phone")
        val second = requests.begin("tablet")
        assertFalse(requests.finish(first))
        assertTrue(requests.finish(second))
        assertFalse(requests.finish(second))
        assertFalse(requests.pending)
        assertEquals(listOf("tablet"), approved)
        assertEquals(0, P2pGoIntentRequest.GROUP_OWNER_INTENT)
    }

    @Test fun disconnectOrStopInvalidatesPendingApproval() {
        val requests = P2pGoIntentRequest { error("must not hand off stale request") }
        val request = requests.begin("phone")
        requests.invalidate()
        assertFalse(requests.pending)
        assertFalse(requests.finish(request))
    }

    private val peer = P2pPeer("02:11:22:33:44:55", null, "source GO", 7236)
    private val group = P2pGroup("p2p0", NeighborTable.ipv4("192.168.88.8")!!, listOf(peer),
        epoch = 1, prefixLength = 24, isGroupOwner = false, ownerAddress = NeighborTable.ipv4("192.168.88.1"))

    private fun resolver(state: MutableStateFlow<P2pState>, clock: MonotonicClock, claims: P2pAddressClaims = P2pAddressClaims()) =
        P2pAddressResolver(state, object : NeighborSnapshots {
            override suspend fun read(key: P2pGroupKey): NeighborSnapshot = error("client must use framework GO IP")
        }, clock, claims = claims, dhcpReader = DhcpLeaseReader { error("client has no server leases") })

    @Test fun clientUsesFrameworkOwnerAddressAndReleasesClaimBeforeRetry() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val state = MutableStateFlow(P2pState(group))
        val claims = P2pAddressClaims()
        var attempts = 0
        resolver(state, clock, claims).connect("source", group, peer.address, 0, MiracastStartup(0, clock)) { candidate, device ->
            assertEquals(peer, device)
            assertEquals(IpMatch.GROUP_OWNER, candidate.match)
            assertFalse(claims.available("other", group.key, candidate.entry))
            attempts++
            if (attempts == 1) {
                assertEquals(group.ownerAddress, candidate.entry.ip)
                state.value = P2pState(group.copy(ownerAddress = NeighborTable.ipv4("192.168.88.2")))
                ConnectException("not ready")
            } else {
                assertEquals(NeighborTable.ipv4("192.168.88.2"), candidate.entry.ip)
                null
            }
        }
        assertEquals(2, attempts)
        assertTrue(claims.available("other", group.key, NeighborEntry(group.ownerAddress!!, peer.address, NeighborState.UNKNOWN)))
    }

    @Test fun clientWaitsForValidOwnerAddressInsteadOfUsingLocalOrOtherSubnet() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        for (invalid in listOf(null, "192.168.88.8", "192.168.88.255", "192.168.1.1")) {
            val initial = group.copy(ownerAddress = invalid?.let(NeighborTable::ipv4))
            val state = MutableStateFlow(P2pState(initial))
            var attempts = 0
            val job = launch {
                resolver(state, clock).connect("source", initial, peer.address, clock.nowMs()) { candidate, _ ->
                    attempts++
                    assertEquals(group.ownerAddress, candidate.entry.ip)
                    null
                }
            }
            advanceTimeBy(200)
            assertEquals(0, attempts)
            state.value = P2pState(group)
            job.join()
            assertEquals(1, attempts)
        }
    }

    @Test fun clientRetriesStopWhenGroupChangesAndClaimIsReleased() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val state = MutableStateFlow(P2pState(group))
        var attempts = 0
        val caught = runCatching {
            resolver(state, clock).connect("source", group, peer.address, 0, MiracastStartup(0, clock)) { _, _ ->
                attempts++
                state.value = P2pState(group.copy(epoch = 2))
                ConnectException()
            }
        }.exceptionOrNull()
        assertTrue(caught is CancellationException)
        assertEquals(1, attempts)
    }

    @Test fun clientAddressWaitUsesOriginalStartupDeadline() = runTest {
        val clock = MonotonicClock { testScheduler.currentTime }
        val state = MutableStateFlow(P2pState(group.copy(ownerAddress = null)))
        val caught = runCatching {
            resolver(state, clock).connect("source", group, peer.address, 0, MiracastStartup(0, clock)) { _, _ ->
                error("no address")
            }
        }.exceptionOrNull()
        assertTrue(caught is SocketTimeoutException)
        assertEquals(180_000L, clock.nowMs())
    }
}
