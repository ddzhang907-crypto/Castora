package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.*
import java.net.InetAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class P2pPeerReleaseTest {
    private val phone = P2pPeer("aa:bb:cc:dd:ee:01", null, "phone", 7236, connectedAtMs = 10)
    private val group = P2pGroup("p2p0", InetAddress.getByName("192.168.49.1"), listOf(phone), epoch = 1)

    @Test fun alreadyDepartedPeerKeepsGroupAfterTwoPhysicalQueries() = runTest {
        var queries = 0
        val result = releaseP2pPeer(phone, group.key, true,
            query = { queries++; group.copy(peers = emptyList()) },
            remove = { error("Departed peer must not be removed") },
            reset = { error("Healthy group must be retained") })
        assertEquals(P2pPeerRelease.DEPARTED, result)
        assertEquals(2, queries)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test fun normalRtspCloseWaitsForDelayedPhysicalDeparture() = runTest {
        val result = releaseP2pPeer(phone, group.key, true,
            query = { if (testScheduler.currentTime < 350) group else group.copy(peers = emptyList()) },
            remove = { error("Phone will leave on its own") },
            reset = { error("Do not rebuild") })
        assertEquals(P2pPeerRelease.DEPARTED, result)
        assertEquals(500L, testScheduler.currentTime)
    }

    @Test fun peerThatNeverLeavesFallsBackAfterOneSecond() = runTest {
        var removals = 0
        var resets = 0
        val result = releaseP2pPeer(phone, group.key, true, query = { group },
            remove = { removals++; false }, reset = { resets++; true })
        assertEquals(P2pPeerRelease.REBUILT, result)
        assertEquals(1000L, testScheduler.currentTime)
        assertEquals(1, removals)
        assertEquals(1, resets)
    }

    @Test fun forcedRemovalDoesNotWaitForGraceAndUsesIndividualRemoval() = runTest {
        val result = releaseP2pPeer(phone, group.key, false, query = { group },
            remove = { true }, reset = { error("Individual removal succeeded") })
        assertEquals(P2pPeerRelease.REMOVED, result)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun protocolFailureAfterPhysicalDepartureCanStillRetainHealthyGroup() = runTest {
        val result = releaseP2pPeer(phone, group.key, false,
            query = { group.copy(peers = emptyList()) },
            remove = { error("Already gone") }, reset = { error("Already gone") })
        assertEquals(P2pPeerRelease.DEPARTED, result)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test fun replacedGroupOrRejoinedPhoneCannotBeRemovedByOldSession() = runTest {
        for (replacement in listOf(group.copy(epoch = 2), group.copy(peers = listOf(phone.copy(connectedAtMs = 20))), null)) {
            val result = releaseP2pPeer(phone, group.key, true, query = { replacement },
                remove = { error("Obsolete session") }, reset = { error("Obsolete session") })
            assertEquals(P2pPeerRelease.OBSOLETE, result)
        }
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun disappearanceThenAmbiguousReappearanceNeverTriggersRemoval() = runTest {
        var queries = 0
        val result = releaseP2pPeer(phone, group.key, true,
            query = { if (queries++ == 0) group.copy(peers = emptyList()) else group },
            remove = { error("Ambiguous presence") }, reset = { error("Ambiguous presence") })
        assertEquals(P2pPeerRelease.RETAINED, result)
    }

    @Test fun departureAtGraceDeadlineIsConfirmedBeforeAnyRemoval() = runTest {
        val result = releaseP2pPeer(phone, group.key, true,
            query = { if (testScheduler.currentTime < 1000) group else group.copy(peers = emptyList()) },
            remove = { error("Already gone") }, reset = { error("Already gone") })
        assertEquals(P2pPeerRelease.DEPARTED, result)
        assertEquals(1100L, testScheduler.currentTime)
    }

    @Test fun groupWithOtherActiveOrRejoinedPeersCannotBeReset() {
        val other = phone.copy(address = "aa:bb:cc:dd:ee:02")
        val both = group.copy(peers = listOf(phone, other))
        assertFalse(both.canResetAfter(group.key, phone, listOf(phone)))
        assertTrue(both.canResetAfter(group.key, phone, listOf(phone, other)))
        assertFalse(both.copy(peers = listOf(phone, other.copy(connectedAtMs = 20)))
            .canResetAfter(group.key, phone, listOf(phone, other)))
        assertFalse(group.copy(epoch = 2).canResetAfter(group.key, phone, listOf(phone)))
        assertFalse(group.copy(peers = emptyList()).canResetAfter(group.key, phone, listOf(phone)))
    }

    @Test fun newPeerDuringWithdrawalPreventsGroupReset() = runTest {
        var current = group
        var rebuilt = false
        val advertisements = mutableListOf<Boolean>()
        val result = releaseP2pPeer(phone, group.key, false, query = { current }, remove = { false }, reset = {
            rebuildIdleP2pGroup(
                isIdle = { current.canResetAfter(group.key, phone, listOf(phone)) },
                advertise = {
                    advertisements += it
                    if (!it) current = group.copy(peers = listOf(phone, phone.copy(address = "aa:bb:cc:dd:ee:02")))
                },
                available = true, replace = { rebuilt = true })
        })
        assertEquals(P2pPeerRelease.RETAINED, result)
        assertFalse(rebuilt)
        assertEquals(listOf(false, true), advertisements)
    }

    @Test fun failedQueryDoesNotTurnIntoPermissionToReset() = runTest {
        val failure = runCatching {
            releaseP2pPeer(phone, group.key, true, query = { error("group query failed") },
                remove = { error("Must not remove") }, reset = { error("Must not reset") })
        }.exceptionOrNull()
        assertEquals("group query failed", failure?.message)
    }

    @Test fun failedIndividualRemovalUsesCheckedFallback() = runTest {
        val result = releaseP2pPeer(phone, group.key, false, query = { group },
            remove = { error("Vendor removal failed") }, reset = { false })
        assertEquals(P2pPeerRelease.RETAINED, result)
    }

    @Test fun cancelledDepartureWaitDoesNotRemoveOrReset() = runTest {
        val job = launch {
            releaseP2pPeer(phone, group.key, true, query = { group },
                remove = { error("Cancelled") }, reset = { error("Cancelled") })
        }
        runCurrent()
        job.cancelAndJoin()
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun parentTimeoutStillCancelsCleanupWithoutFallback() = runTest {
        val failure = runCatching {
            withTimeout(50) {
                releaseP2pPeer(phone, group.key, true, query = { group },
                    remove = { error("Cancelled") }, reset = { error("Cancelled") })
            }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        assertEquals(50L, testScheduler.currentTime)
    }
}
