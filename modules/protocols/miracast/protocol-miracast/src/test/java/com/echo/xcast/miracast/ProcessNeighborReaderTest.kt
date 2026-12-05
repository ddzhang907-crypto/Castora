package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.ProcessNeighborReader
import com.echo.xcast.miracast.platform.ProcessNeighborMonitor
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ProcessNeighborReaderTest {
    @Test fun monitorFiltersInterfaceAndIpv4AcceptsDeletesAndClosesOnCancellation() = runBlocking<Unit> {
        val child = process("monitor")
        var events = 0
        val ready = CompletableDeferred<Unit>()
        val job = launch {
            ProcessNeighborMonitor { child }.watch("p2p0") {
                if (++events == 2) ready.complete(Unit)
            }
        }
        try {
            withTimeout(5000) { ready.await() }
            assertEquals(2, events)
        } finally { job.cancelAndJoin() }
        assertTrue(child.waitFor(3, TimeUnit.SECONDS))
    }

    @Test fun monitorRejectsOversizeAndExitsInsteadOfSpinningOnEof() = runBlocking<Unit> {
        for (mode in listOf("oversize", "failure")) {
            val child = process(mode)
            val failure = runCatching {
                withTimeout(5000) { ProcessNeighborMonitor { child }.watch("p2p0") { fail("Invalid event") } }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertTrue(child.waitFor(3, TimeUnit.SECONDS))
        }
    }

    private fun process(mode: String): Process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath,
        "-cp", File(requireNotNull(NeighborProcessFixture::class.java.protectionDomain).codeSource.location.toURI()).absolutePath,
        NeighborProcessFixture::class.java.name, mode,
    ).redirectErrorStream(true).start()

    @Test fun drainsMoreThanPipeCapacityWhileProcessIsRunning() = runBlocking<Unit> {
        val child = process("large")
        assertEquals(60 * 1024, ProcessNeighborReader({ child }, 3000).read().length)
        assertTrue(child.waitFor(3, TimeUnit.SECONDS))
    }

    @Test fun rejectsOversizeAndNonzeroExitInsteadOfUsingPartialOutput() = runBlocking<Unit> {
        for (mode in listOf("oversize", "failure")) {
            val child = process(mode)
            assertTrue(runCatching { ProcessNeighborReader({ child }, 3000).read() }.exceptionOrNull() is IOException)
            assertTrue(child.waitFor(3, TimeUnit.SECONDS))
        }
    }

    @Test fun timeoutKillsChildAndDiscardsPartialOutput() = runBlocking<Unit> {
        val child = process("hang")
        assertTrue(runCatching { ProcessNeighborReader({ child }, 300).read() }.exceptionOrNull() is TimeoutCancellationException)
        assertTrue(child.waitFor(3, TimeUnit.SECONDS))
    }

    @Test fun cancellationClosesThePipeAndKillsChild() = runBlocking<Unit> {
        val child = process("hang")
        val started = CompletableDeferred<Unit>()
        val job = launch { ProcessNeighborReader({ started.complete(Unit); child }, 5000).read() }
        started.await()
        job.cancelAndJoin()
        assertTrue(child.waitFor(3, TimeUnit.SECONDS))
    }
}
