package com.echo.xcast.miracast

import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.platform.*
import com.echo.xcast.miracast.rtsp.P2pTcpConnector
import java.net.*
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class MiracastStartupTest {
    @Test fun fastRetryStartsAtFirstTcpAttemptAndFallsBackAfterTwoSeconds() {
        var now = 120_000L // Slow DHCP must not consume the fast TCP phase.
        val startup = MiracastStartup(0, MonotonicClock { now })
        val started = now
        repeat(6) { index ->
            assertEquals(if (index == 5) 250L else 300L, startup.beginConnect())
            now += if (index == 5) 250 else 300
            startup.failed(SocketTimeoutException("no SYN response"))
            assertEquals(50L, startup.retryDelayMs())
            now += startup.retryDelayMs()
        }
        assertEquals(started + 2050, now)
        assertEquals(1500L, startup.beginConnect())
        assertEquals(180_000L, startup.deadlineMs)
    }

    @Test fun fastRetryStopsAtAttemptLimitEvenWhenRefusalsReturnImmediately() {
        var now = 0L
        val startup = MiracastStartup(0, MonotonicClock { now })
        repeat(6) {
            assertEquals(300L, startup.beginConnect())
            startup.failed(ConnectException("refused"))
            assertEquals(100L, startup.retryDelayMs())
            now += startup.retryDelayMs()
        }
        assertEquals(600L, now)
        assertEquals(1500L, startup.beginConnect())
    }

    @Test fun fastRetryExpiresWhileWaitingForANewAddressAndCannotRestart() {
        var now = 0L
        val startup = MiracastStartup(0, MonotonicClock { now })
        assertEquals(300L, startup.beginConnect())
        now = 300
        startup.failed(SocketTimeoutException())
        now = 2000 // No valid candidate was available until now.
        assertEquals(1500L, startup.beginConnect())
        now = 10_000
        startup.failed(SocketTimeoutException())
        assertEquals(1000L, startup.retryDelayMs())
        now = 120_000
        assertEquals(1500L, startup.beginConnect())
    }

    @Test fun fastRetryDoesNotRestartAfterTcpSuccessOrShortenRtspFailureBackoff() {
        var now = 0L
        val messages = mutableListOf<String>()
        val startup = MiracastStartup(0, MonotonicClock { now }, diagnostic = messages::add)
        assertEquals(300L, startup.beginConnect())
        now = 3
        startup.connected()
        assertTrue(messages.last().contains("durationMs=3 connectTimeoutMs=300"))
        now = 10
        startup.failed(SocketTimeoutException("RTSP read timed out"))
        assertEquals(250L, startup.retryDelayMs())
        now = 260
        assertEquals(1500L, startup.beginConnect())
        now = 270
        startup.failed(ConnectException("refused"))
        assertEquals(100L, startup.retryDelayMs())
        now = 370
        assertEquals(1500L, startup.beginConnect())
    }

    @Test fun fastRetryClipsAttemptsToOriginalStartupDeadline() {
        var now = 179_850L
        val startup = MiracastStartup(0, MonotonicClock { now })
        assertEquals(150L, startup.beginConnect())
        now = 180_000
        startup.failed(SocketTimeoutException())
        assertThrows(SocketTimeoutException::class.java) { startup.beginConnect() }
        assertThrows(SocketTimeoutException::class.java) { startup.remainingMs() }
    }

    @Test fun sustainedConnectKeepsSynWindowAndSeparatesRefusalTimeoutAndOtherFailures() {
        var now = 0L
        val messages = mutableListOf<String>()
        val startup = MiracastStartup(0, MonotonicClock { now }, diagnostic = messages::add,
            tcpPolicy = TcpConnectPolicy.SUSTAINED)
        assertEquals(1500L, startup.beginConnect())
        now = 1500
        startup.failed(SocketTimeoutException("local connect deadline"))
        assertEquals(50L, startup.retryDelayMs())
        now = 1550
        assertEquals(1500L, startup.beginConnect())
        now = 1554
        startup.failed(ConnectException("refused"))
        assertEquals(100L, startup.retryDelayMs())
        startup.beginConnect()
        now = 1558
        startup.connected()
        now = 2000
        startup.failed(java.io.EOFException("control peer closed"))
        assertEquals(250L, startup.retryDelayMs())
        assertTrue(messages.any { it.startsWith("RTSP attempt=3") && "durationMs=442" in it })
        startup.failed(SocketTimeoutException("RTSP read timed out"))
        assertEquals(250L, startup.retryDelayMs())
        now = 10_000
        assertEquals(1000L, startup.retryDelayMs())
        now = 179_900
        assertEquals(100L, startup.beginConnect())
        now = 180_000
        assertThrows(SocketTimeoutException::class.java) { startup.beginConnect() }
        assertTrue(messages.any { "durationMs=1500 connectTimeoutMs=1500" in it })
    }

    @Test fun attemptDiagnosticsStopGrowingUntilNextIntervalButAlwaysKeepSuccess() {
        var now = 0L
        val messages = mutableListOf<String>()
        val startup = MiracastStartup(0, MonotonicClock { now }, diagnostic = messages::add)
        repeat(100) { startup.beginConnect(); startup.failed(ConnectException("refused")) }
        assertEquals(1, messages.count { it.startsWith("TCP attempt=") })
        now = 30_000
        startup.beginConnect(); startup.failed(SocketTimeoutException())
        assertEquals(2, messages.count { it.startsWith("TCP attempt=") })
        startup.beginConnect()
        now += 4
        startup.connected()
        assertTrue(messages.last().contains("result=connected"))
        assertTrue(messages.last().contains("durationMs=4"))
        assertTrue(messages.last().contains("ConnectException=100"))
    }

    @Test fun broadcastsAndPollsKeepOriginalTimeUntilPeerOrGroupRetires() {
        val group = P2pGroupKey(1, "p2p0", InetAddress.getByName("192.168.49.1"))
        val tracker = P2pPeerObservations()
        val one = P2pPeer("aa", null, "phone", 7236)
        assertEquals(100L, tracker.observe(group, listOf(one), 150, 100).single().connectedAtMs)
        val two = P2pPeer("bb", null, "windows", 7236)
        val peers = tracker.observe(group, listOf(one, two), 500, 490)
        assertEquals(listOf(100L, 490L), peers.map { it.connectedAtMs })
        assertTrue(peers.all { it.observation == "broadcast" })
        assertEquals(100L, tracker.observe(group, listOf(one), 800, null).single().connectedAtMs)
        tracker.observe(group, emptyList(), 900, null)
        assertEquals(1000L, tracker.observe(group, listOf(one), 1000, null).single().connectedAtMs)
        val fresh = tracker.observe(group.copy(epoch = 2), listOf(one), 2000, null).single()
        assertEquals(2000L, fresh.connectedAtMs); assertEquals("poll", fresh.observation)
    }

    @Test fun retryBackoffSharesAbsoluteDeadlineAndDiagnosticsAreBounded() {
        var now = 0L
        val messages = mutableListOf<String>()
        val startup = MiracastStartup(0, MonotonicClock { now }, diagnostic = messages::add,
            tcpPolicy = TcpConnectPolicy.LEGACY)
        assertEquals(200L, startup.beginConnect()); assertEquals(50L, startup.retryDelayMs())
        now = 2000; assertEquals(500L, startup.beginConnect()); assertEquals(250L, startup.retryDelayMs())
        now = 10_000; assertEquals(1500L, startup.beginConnect()); assertEquals(1000L, startup.retryDelayMs())
        repeat(100) { startup.failed(ConnectException("refused")) }
        assertEquals(1, messages.count { "result=retry" in it })
        now = 179_900; assertEquals(100L, startup.beginConnect())
        now = 180_000
        assertThrows(SocketTimeoutException::class.java) { startup.remainingMs() }
    }

    @Test fun connectorBindsLocallyAndHandsOffUsableBlockingSocket() = runBlocking<Unit> {
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, local).use { server ->
            val reading = async(Dispatchers.IO) { server.accept().use { it.getOutputStream().write(42) } }
            withContext(Dispatchers.IO) {
                P2pTcpConnector.connect(local, local, server.localPort, 1000) {}.use {
                    assertEquals(local, it.localAddress); assertTrue(it.tcpNoDelay)
                    it.soTimeout = 1000; assertEquals(42, it.getInputStream().read())
                }
            }
            reading.await()
        }
    }

    @Test fun failedConnectorClosesOldSocketBeforeANewAttemptIsAllocated() = runBlocking<Unit> {
        val local = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0, 1, local).use { it.localPort }
        var previous: Socket? = null
        withContext(Dispatchers.IO) {
            try {
                P2pTcpConnector.connect(local, local, port, 300) { previous = it }.close()
                fail("A closed listening port must fail")
            } catch (_: java.io.IOException) {
                assertTrue(requireNotNull(previous).isClosed)
            }
            ServerSocket(0, 1, local).use { server ->
                P2pTcpConnector.connect(local, local, server.localPort, 300) { next ->
                    assertTrue(requireNotNull(previous).isClosed)
                    assertNotSame(previous, next)
                }.use { socket ->
                    server.soTimeout = 1000
                    server.accept().use { accepted ->
                        accepted.getOutputStream().write(42)
                        socket.soTimeout = 1000
                        assertEquals(42, socket.getInputStream().read())
                    }
                }
            }
        }
    }

    @Test fun cancellationDuringAllocationClosesAttemptWithoutHandoff() = runBlocking<Unit> {
        val allocated = AtomicReference<Socket>()
        val local = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 1, local).use { server ->
            val job = launch(Dispatchers.IO) {
                val ownJob = currentCoroutineContext().job
                P2pTcpConnector.connect(local, local, server.localPort, 1500) {
                    allocated.set(it); ownJob.cancel()
                }.close()
                fail("Cancelled socket must not be handed off")
            }
            job.join()
            assertTrue(allocated.get().isClosed)
        }
    }
}
