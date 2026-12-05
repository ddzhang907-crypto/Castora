package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.removeExistingP2pGroup
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class P2pGroupLifecycleTest {
    @Test fun sdkRejectPolicyNeverRemovesAnExistingGroup() = runTest {
        var removals = 0
        val failure = runCatching {
            removeExistingP2pGroup(query = { "other client group" }, takeOver = false, remove = { removals++ })
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(0, removals)
        assertFalse(removeExistingP2pGroup<String>(query = { null }, takeOver = false, remove = { removals++ }))
    }
    @Test fun noExistingGroupStartsWithoutRemovalOrDelay() = runTest {
        assertFalse(removeExistingP2pGroup<String>(query = { null }, remove = { error("No group to remove") }))
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun waitsForPhysicalRemovalBeforeStartingNewGroup() = runTest {
        var oldGroup: String? = "existing group with clients"
        var removed = 0
        val result = removeExistingP2pGroup(query = { oldGroup }, remove = {
            assertEquals("existing group with clients", it)
            removed++
            launch { delay(350); oldGroup = null }
        })
        assertTrue(result)
        assertEquals(1, removed)
        assertEquals(400L, testScheduler.currentTime)
        assertNull(oldGroup)
    }

    @Test fun rejectedRemovalStopsStartupWithoutRetryingOrCreating() = runTest {
        val rejected = IllegalStateException("removeGroup failed")
        var queries = 0
        var started = false
        val failure = runCatching {
            removeExistingP2pGroup(query = { queries++; "existing" }, remove = { throw rejected })
            started = true
        }.exceptionOrNull()
        assertSame(rejected, failure)
        assertEquals(1, queries)
        assertFalse(started)
    }

    @Test fun acknowledgedRemovalThatNeverFinishesHasBoundedFailure() = runTest {
        var removals = 0
        var started = false
        val failure = runCatching {
            removeExistingP2pGroup(query = { "existing" }, remove = { removals++ })
            started = true
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.cause is TimeoutCancellationException)
        assertEquals(5000L, testScheduler.currentTime)
        assertEquals(1, removals)
        assertFalse(started)
    }

    @Test fun queryFailureDoesNotAssumeGroupWasRemoved() = runTest {
        var removed = false
        val failure = runCatching {
            removeExistingP2pGroup(query = { if (removed) error("query failed") else "existing" }, remove = { removed = true })
        }.exceptionOrNull()
        assertEquals("query failed", failure?.message)
    }

    @Test fun cancellationWhileWaitingDoesNotContinueStartupOrIssueAnotherRemove() = runTest {
        var removals = 0
        var started = false
        val job = launch {
            removeExistingP2pGroup(query = { "existing" }, remove = { removals++ })
            started = true
        }
        runCurrent()
        job.cancelAndJoin()
        assertEquals(1, removals)
        assertFalse(started)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun parentTimeoutRemainsCancellation() = runTest {
        val failure = runCatching {
            withTimeout(250) { removeExistingP2pGroup(query = { "existing" }, remove = {}) }
        }.exceptionOrNull()
        assertTrue(failure is TimeoutCancellationException)
        assertEquals(250L, testScheduler.currentTime)
    }
}
