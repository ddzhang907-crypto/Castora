package com.echo.xcast.api

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProtocolSnapshotPublisherTest {
    @Test fun preservesOrderAndDiscardsPendingWorkBeforeCloseReturns() = runTest {
        val revisions = mutableListOf<Long>()
        val failures = mutableListOf<Throwable>()
        val publisher = ProtocolSnapshotPublisher(backgroundScope, failures::add, StandardTestDispatcher(testScheduler)) {
            revisions += it.revision
        }
        repeat(3) { publisher.offer(CastSnapshot(revision = it.toLong())) }
        assertTrue(revisions.isEmpty())
        runCurrent()
        assertEquals(listOf(0L, 1L, 2L), revisions)
        publisher.offer(CastSnapshot(revision = 3))
        publisher.close()
        runCurrent()
        assertEquals(listOf(0L, 1L, 2L), revisions)
        assertTrue(failures.isEmpty())
    }

    @Test fun overloadAndPublicationExceptionsAreExplicitFailures() = runTest {
        val failures = mutableListOf<Throwable>()
        val publisher = ProtocolSnapshotPublisher(backgroundScope, failures::add, StandardTestDispatcher(testScheduler)) {
            error("Native receiver closed")
        }
        repeat(129) { publisher.offer(CastSnapshot(revision = it.toLong())) }
        assertEquals(1, failures.size)
        runCurrent()
        assertEquals(2, failures.size)
        assertEquals("Native receiver closed", failures.last().message)
        publisher.close()
    }
}
