package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class P2pChannelPolicyTest {
    @Test fun priorityTableAndUnknownCapabilities() {
        val history = WifiChannelHistory(44, 6)
        fun target(support: Boolean?, frequency: Int?, saved: WifiChannelHistory = history) =
            P2pChannelPolicy.select(support, frequency?.let(WifiChannel::fromFrequency), saved).target
        assertEquals(36, target(true, 5180))
        assertEquals(44, target(true, 2412))
        assertEquals(44, target(true, null))
        assertEquals(149, target(true, 2412, WifiChannelHistory()))
        assertEquals(149, target(true, null, WifiChannelHistory()))
        assertEquals(1, target(false, 2412, WifiChannelHistory(last2Ghz = 6)))
        assertEquals(6, target(false, null, WifiChannelHistory(last2Ghz = 6)))
        assertEquals(11, target(false, null, WifiChannelHistory()))
        assertEquals(11, target(null, null, WifiChannelHistory()))
        assertEquals(36, target(null, 5180))
        assertEquals(36, target(false, 5180))
        assertEquals(149, target(true, null, WifiChannelHistory(6, 44)))
        assertEquals(11, target(false, null, WifiChannelHistory(6, 44)))
    }

    @Test fun frequenciesKeepBandsSeparateIncludingChannel14AndDfs() {
        assertEquals(WifiChannel(1, false), WifiChannel.fromFrequency(2412))
        assertEquals(WifiChannel(13, false), WifiChannel.fromFrequency(2472))
        assertEquals(WifiChannel(14, false), WifiChannel.fromFrequency(2484))
        assertEquals(WifiChannel(52, true), WifiChannel.fromFrequency(5260))
        assertEquals(WifiChannel(149, true), WifiChannel.fromFrequency(5745))
        for (frequency in listOf(-1, 0, 2413, 2480, 5181, 5955, 6115, 60480)) {
            assertNull("frequency=$frequency", WifiChannel.fromFrequency(frequency))
        }
    }

    @Test fun observedStaHistorySurvivesNewReaderWithoutDefaultsOrDisconnectOverwritingIt() {
        val store = object : WifiChannelHistoryStore {
            var saved = WifiChannelHistory()
            var writes = 0
            override fun load() = saved
            override fun save(history: WifiChannelHistory) { saved = history; writes++ }
        }
        val first = RememberedWifiChannels(store)
        assertEquals(149, first.select(true, null).target)
        assertEquals(0, store.writes)
        first.select(true, WifiChannel(44, true))
        assertEquals(44, first.select(true, WifiChannel(6, false)).target)
        first.select(true, WifiChannel(6, false))
        first.select(true, null)
        assertEquals(WifiChannelHistory(44, 6), store.saved)
        assertEquals(2, store.writes)
        val restarted = RememberedWifiChannels(store)
        assertEquals(44, restarted.select(true, null).target)
        assertEquals(44, restarted.select(false, null).target)
        assertEquals(2, store.writes)
    }

    @Test fun observed5GhzOverridesIncorrectCapabilityAfterBandChangeOrDisconnect() {
        val history = WifiChannelHistory(last5Ghz = 149, last2Ghz = 6)
        for (reported in listOf(false, null)) {
            assertEquals(149, P2pChannelPolicy.select(reported, WifiChannel(11, false), history).target)
            assertEquals(149, P2pChannelPolicy.select(reported, null, history).target)
            assertEquals(44, P2pChannelPolicy.select(reported, WifiChannel(44, true), history).target)
            assertEquals(6, P2pChannelPolicy.select(reported, null, WifiChannelHistory(6, 6)).target)
        }
    }

    @Test fun debounceUsesLatestTargetAndSuccessfulTargetDoesNotRebuildForStaChanges() {
        val tracker = P2pChannelTracker()
        val initial = P2pChannelSelection(149, null)
        tracker.observe(initial, 0)
        tracker.applied(initial, 149)
        tracker.observe(P2pChannelSelection(44, 44), 100)
        tracker.observe(P2pChannelSelection(36, 36), 800)
        assertFalse(tracker.pending(1799))
        assertTrue(tracker.pending(1800))
        tracker.applied(requireNotNull(tracker.latest), 36)
        tracker.observe(P2pChannelSelection(36, 6), 2000)
        assertFalse(tracker.pending(4000))
    }

    @Test fun fallbackDoesNotRetryUntilNetworkChangesAndInFlightApplyCannotEraseNewTarget() {
        val tracker = P2pChannelTracker()
        val first = P2pChannelSelection(149, 6)
        tracker.observe(first, 0)
        tracker.applied(first, 0)
        assertFalse(tracker.pending(5000))
        tracker.observe(P2pChannelSelection(149, 11), 6000)
        assertTrue(tracker.pending(7000))
        tracker.applied(first, 6)
        assertTrue(tracker.pending(7000))
    }

    @Test fun rejectedTargetAndStaFallBackToAutoInOrder() = runTest {
        val configured = mutableListOf<Int>()
        var creates = 0
        val result = startP2pGroupWithFallback(P2pChannelSelection(149, 6), configure = {
            configured += it
            if (it == 149) error("unsupported channel")
            true
        }, create = {
            creates++
            if (configured.last() == 6) error("group failed")
            "group"
        }, rejected = { _, _ -> })
        assertEquals(listOf(149, 6, 0), configured)
        assertEquals(2, creates)
        assertEquals(0, result.requestedChannel)
    }

    @Test fun successfulStaFallbackAndMissingApiDoNotTryMoreCandidates() = runTest {
        val configured = mutableListOf<Int>()
        val sta = startP2pGroupWithFallback(P2pChannelSelection(149, 6), configure = {
            configured += it
            if (it == 149) error("rejected")
            true
        }, create = { "group" }, rejected = { _, _ -> })
        assertEquals(6, sta.requestedChannel)
        assertEquals(listOf(149, 6), configured)
        configured.clear()
        val automatic = startP2pGroupWithFallback(P2pChannelSelection(149, 6), configure = {
            configured += it; false
        }, create = { "group" }, rejected = { _, _ -> })
        assertNull(automatic.requestedChannel)
        assertEquals(listOf(149), configured)
    }

    @Test fun duplicateCandidatesAndExhaustedFallbackAreBounded() = runTest {
        val configured = mutableListOf<Int>()
        val failure = runCatching {
            startP2pGroupWithFallback(P2pChannelSelection(6, 6), configure = {
                configured += it; error("rejected $it")
            }, create = { error("must not create") }, rejected = { _, _ -> })
        }.exceptionOrNull()
        assertEquals(listOf(6, 0), configured)
        assertEquals("rejected 0", failure?.message)
    }

    @Test fun unresolvedCreationAndCancellationNeverStartAnotherGroup() = runTest {
        for (failure in listOf(UncertainP2pGroupException(Exception("late callback")), CancellationException("stopped"))) {
            val configured = mutableListOf<Int>()
            val caught = runCatching {
                startP2pGroupWithFallback(P2pChannelSelection(149, 6), configure = {
                    configured += it; true
                }, create = { throw failure }, rejected = { _, _ -> })
            }.exceptionOrNull()
            assertSame(failure, caught)
            assertEquals(listOf(149), configured)
        }
    }

    @Test fun newPeerDuringAvailabilityChangePreventsGroupRemoval() = runTest {
        val advertised = mutableListOf<Boolean>()
        var queries = 0
        var replaced = false
        val changed = rebuildIdleP2pGroup(isIdle = { ++queries == 1 }, advertise = { advertised += it },
            available = true, replace = { replaced = true })
        assertFalse(changed)
        assertFalse(replaced)
        assertEquals(listOf(false, true), advertised)
    }

    @Test fun idleReplacementPreservesCapacityAdvertisementAndStopDoesNotReadvertise() = runTest {
        val order = mutableListOf<String>()
        assertTrue(rebuildIdleP2pGroup(isIdle = { true }, advertise = { order += "available=$it" },
            available = false, replace = { order += "replace" }))
        assertEquals(listOf("available=false", "replace", "available=false"), order)
        order.clear()
        val stopped = runCatching {
            rebuildIdleP2pGroup(isIdle = { true }, advertise = { order += "available=$it" },
                available = true, replace = { throw CancellationException("stop") })
        }.exceptionOrNull()
        assertTrue(stopped is CancellationException)
        assertEquals(listOf("available=false"), order)
    }
}
