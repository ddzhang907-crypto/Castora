package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.transport.ContainerRegistry
import java.net.*
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Real loopback control/media sockets verify ownership across the negotiation/I/O boundary. */
class WfdConnectionTest {
    @Test fun sourceTriggeredTeardownAfterStartupDeadlineUsesCloseWindow() = runBlocking<Unit> {
        withTimeout(8000) {
            for (acknowledged in listOf(true, false)) {
                val clock = java.util.concurrent.atomic.AtomicLong(179_000)
                val local = InetAddress.getByName("127.0.0.1")
                val registry = ContainerRegistry()
                val sink = object : CommandSink {
                    override suspend fun submit(command: CastCommand) = error("Identity required")
                    override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                        if (command is CastCommand.SetMedia) {
                            registry.open((command.media.input as MediaInput.ContainerStream).resource).apply {
                                read(ByteBuffer.allocate(188), 0)
                                setVideoRecoveryNeeded(false)
                            }
                        }
                        return CommandResult.Accepted
                    }
                }
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "phone", SourceId("closing"),
                        sink, registry, LogSink.NONE, startup = MiracastStartup(0, MonotonicClock(clock::get)))
                    val result = async { runCatching { connection.run() } }
                    try {
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                val wire = Wire(socket)
                                setup(wire)
                                val play = wire.read()
                                assertEquals("PLAY", play.method)
                                wire.send(RtspMessage.response(play))
                                wire.request("GET_PARAMETER", 90)
                                assertEquals(90, wire.read().cseq)
                                clock.set(181_000)
                                wire.request("SET_PARAMETER", 91, "wfd_trigger_method: TEARDOWN\r\n")
                                assertEquals(91, wire.read().cseq)
                                val teardown = wire.read()
                                assertEquals("TEARDOWN", teardown.method)
                                delay(80) // Exercise read timeouts while the source delays its reply.
                                assertTrue("Normal closing must not re-enter startup timeout", result.isActive)
                                if (acknowledged) wire.send(RtspMessage.response(teardown))
                                else clock.set(181_500)
                                assertEquals(WfdConnectionResult.Finished, result.await().getOrThrow())
                            }
                        }
                    } finally { connection.close(); result.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun handshakeAndControlDoNotWaitForAdmissionOrCoreCommandsButPlayWaitsForMedia() = runBlocking<Unit> {
        withTimeout(8000) {
            val admission = CompletableDeferred<Unit>()
            val transportEntered = CompletableDeferred<Unit>()
            val transportGate = CompletableDeferred<Unit>()
            val mediaGate = CompletableDeferred<Unit>()
            val protocolEntered = CompletableDeferred<Unit>()
            val protocolCancelled = CompletableDeferred<Unit>()
            val opened = CompletableDeferred<ContainerStreamLease>()
            val commands = CopyOnWriteArrayList<CastCommand>()
            val registry = ContainerRegistry()
            val logs = CopyOnWriteArrayList<String>()
            val clock = java.util.concurrent.atomic.AtomicLong(1)
            val startup = MiracastStartup(0, MonotonicClock(clock::get))
            val local = InetAddress.getByName("127.0.0.1")
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    commands += command
                    when (command) {
                        is CastCommand.StartupProgress -> when (command.milestone) {
                            StartupMilestone.TRANSPORT_READY -> { transportEntered.complete(Unit); transportGate.await() }
                            StartupMilestone.PROTOCOL_READY -> {
                                protocolEntered.complete(Unit)
                                try { awaitCancellation() } finally { protocolCancelled.complete(Unit) }
                            }
                            else -> error("Unexpected milestone")
                        }
                        is CastCommand.SetMedia -> {
                            opened.complete(registry.open((command.media.input as MediaInput.ContainerStream).resource))
                            mediaGate.await()
                        }
                        else -> error("Unexpected core command")
                    }
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("parallel"),
                    sink, registry, LogSink { _, message, _ -> logs += message }, StartupId("parallel"), startup,
                    awaitAdmission = { admission.await() })
                val result = async { connection.run() }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket)
                            setup(wire) // Even SETUP completes while admission is blocked.
                            assertTrue(commands.isEmpty()); assertFalse(connection.mediaSubmissionStarted)
                            wire.request("GET_PARAMETER", 70); assertEquals(70, wire.read().cseq)
                            clock.set(1000); admission.complete(Unit); transportEntered.await()
                            wire.request("GET_PARAMETER", 71); assertEquals(71, wire.read().cseq)
                            transportGate.complete(Unit)
                            val lease = opened.await()
                            assertEquals(ContainerReadResult.Timeout, lease.read(ByteBuffer.allocate(188), 0))
                            // A consumer alone is insufficient: SetMedia is still pending.
                            wire.request("GET_PARAMETER", 72); assertEquals(72, wire.read().cseq)
                            mediaGate.complete(Unit)
                            val play = wire.read(); assertEquals("PLAY", play.method)
                            clock.set(2000); wire.send(RtspMessage.response(play)); protocolEntered.await()
                            wire.request("GET_PARAMETER", 73); assertEquals(73, wire.read().cseq)
                            wire.request("TEARDOWN", 74); assertEquals(74, wire.read().cseq)
                        }
                    }
                    assertEquals(WfdConnectionResult.Finished, result.await())
                    protocolCancelled.await()
                    assertEquals(3, commands.size)
                    assertEquals(StartupMilestone.TRANSPORT_READY, (commands[0] as CastCommand.StartupProgress).milestone)
                    assertTrue(commands[1] is CastCommand.SetMedia)
                    assertEquals(StartupMilestone.PROTOCOL_READY, (commands[2] as CastCommand.StartupProgress).milestone)
                    assertEquals(1L, (commands[0] as CastCommand.StartupProgress).occurredAtMs)
                    assertEquals(2000L, (commands[2] as CastCommand.StartupProgress).occurredAtMs)
                    assertEquals(ContainerReadResult.Closed, opened.await().read(ByteBuffer.allocate(188), 0))
                    assertFalse(logs.any { "RTSP handshake" in it })
                    for (seq in listOf(73, 74)) {
                        assertTrue(logs.any { "RTSP wire" in it && "dir=rx" in it && "cseq=$seq " in it })
                        assertTrue(logs.any { "RTSP wire" in it && "dir=tx" in it && "cseq=$seq " in it })
                    }
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }

    @Test fun rejectionTeardownOrEofWhileAdmissionIsPendingClosesWithoutSubmittingMedia() = runBlocking<Unit> {
        withTimeout(8000) {
            for (ending in listOf("teardown", "reject", "eof")) {
                val local = InetAddress.getByName("127.0.0.1")
                val gate = CompletableDeferred<Unit>()
                val waiting = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("pending"),
                        CommandSink { error("Unaccepted source must not submit core commands") }, ContainerRegistry(),
                        LogSink.NONE, StartupId("pending"), awaitAdmission = {
                            waiting.complete(Unit)
                            try { gate.await() } finally { cancelled.complete(Unit) }
                        })
                    val result = async { runCatching { connection.run() } }
                    try {
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                val wire = Wire(socket); setup(wire); waiting.await()
                                if (ending == "reject") {
                                    gate.completeExceptionally(IllegalStateException("admission rejected"))
                                    assertEquals(-1, socket.getInputStream().read())
                                } else if (ending == "teardown") {
                                    wire.request("TEARDOWN", 77); assertEquals(77, wire.read().cseq)
                                }
                            }
                        }
                        val outcome = result.await()
                        when (ending) {
                            "reject" -> assertEquals("admission rejected", outcome.exceptionOrNull()?.message)
                            "eof" -> assertTrue(outcome.getOrThrow() is WfdConnectionResult.RetryableFailure)
                            else -> assertEquals(WfdConnectionResult.Finished, outcome.getOrThrow())
                        }
                        cancelled.await()
                        assertFalse(connection.mediaSubmissionStarted)
                        gate.complete(Unit) // A late acceptance cannot revive the closed attempt.
                    } finally { connection.close(); result.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun localTeardownBeforeMediaAdmissionSendsSessionAndWaitsForReplyOrTimeout() = runBlocking<Unit> {
        withTimeout(8000) {
            for (acknowledged in listOf(true, false)) {
                val local = InetAddress.getByName("127.0.0.1")
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("local-close"),
                        CommandSink { error("No media before admission") }, ContainerRegistry(), LogSink.NONE,
                        awaitAdmission = { awaitCancellation() })
                    val result = async { connection.run() }
                    try {
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                val wire = Wire(socket)
                                setup(wire)
                                // The heartbeat proves SETUP's Session header has been processed.
                                wire.request("GET_PARAMETER", 88); assertEquals(88, wire.read().cseq)
                                assertFalse(connection.mediaSubmissionStarted)
                                connection.teardown()
                                val teardown = wire.read()
                                assertEquals("TEARDOWN", teardown.method)
                                assertEquals("retry", teardown.header("session"))
                                delay(80)
                                assertTrue("The control channel must survive the close window", result.isActive)
                                if (acknowledged) wire.send(RtspMessage.response(teardown))
                                assertEquals(WfdConnectionResult.Finished, result.await())
                            }
                        }
                    } finally { connection.close(); result.cancelAndJoin() }
                }
            }
        }
    }

    private class Wire(private val socket: Socket) {
        private val framer = RtspFramer()
        private val pending = ArrayDeque<RtspMessage>()
        init { socket.soTimeout = 3000 }
        fun send(message: RtspMessage) {
            val bytes = message.encode()
            // Deliberately fragmented headers/body; a TCP read is not a message boundary.
            bytes.asList().chunked(7).forEach { socket.getOutputStream().write(it.toByteArray()) }
            socket.getOutputStream().flush()
        }
        fun sendTogether(first: RtspMessage, second: RtspMessage) {
            socket.getOutputStream().write(first.encode() + second.encode())
            socket.getOutputStream().flush()
        }
        fun read(): RtspMessage {
            val bytes = ByteArray(4096)
            while (pending.isEmpty()) {
                val count = socket.getInputStream().read(bytes)
                check(count >= 0) { "Peer closed before response" }
                pending.addAll(framer.feed(bytes, count))
            }
            return pending.removeFirst()
        }
        fun request(method: String, seq: Int, body: String = "") = send(
            RtspMessage("$method rtsp://127.0.0.1/wfd1.0 RTSP/1.0", mapOf("cseq" to seq.toString()), body))
    }
    private fun setup(wire: Wire, afterCapabilities: () -> Unit = {}, beforeSetupResponse: () -> Unit = {}) {
        wire.request("OPTIONS", 40)
        assertEquals(40, wire.read().cseq)
        wire.send(RtspMessage.response(wire.read()))
        wire.request("GET_PARAMETER", 41, "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\n")
        val capability = wire.read()
        val ports = capability.body.lineSequence().first { it.startsWith("wfd_client_rtp_ports:") }
            .substringAfter(": ").split(' ')
        assertEquals("RTP/AVP/UDP;unicast", ports[0])
        assertTrue(ports[1].toInt() in 1..65535)
        assertEquals("0", ports[2]) // Stagefright's M3 gate; this is not the RTCP port.
        afterCapabilities()
        wire.request("SET_PARAMETER", 42, "wfd_presentation_URL: rtsp://255.255.255.255/wfd1.0 none\r\n")
        assertEquals(200, wire.read().status)
        wire.request("SET_PARAMETER", 43, "wfd_trigger_method: SETUP\r\n")
        assertEquals(43, wire.read().cseq)
        val setup = wire.read()
        assertEquals("SETUP", setup.method)
        assertEquals("RTP/AVP/UDP;unicast;client_port=${ports[1]}-${ports[1].toInt() + 1}", setup.header("transport"))
        beforeSetupResponse()
        wire.send(RtspMessage.response(setup, headers = mapOf("session" to "retry;timeout=30",
            "transport" to "RTP/AVP/UDP;unicast;server_port=30000-30001")))
    }

    @Test fun windowsCanRemainSilentForOneOrTwoMinutesAfterCapabilitiesAndResume() = runBlocking<Unit> {
        withTimeout(10_000) {
            for (replyAt in listOf(60_000L, 120_000L)) {
                val clock = java.util.concurrent.atomic.AtomicLong(1)
                val startup = MiracastStartup(0, MonotonicClock(clock::get), tcpPolicy = TcpConnectPolicy.SUSTAINED)
                val local = InetAddress.getByName("127.0.0.1")
                val registry = ContainerRegistry()
                val submitted = java.util.concurrent.atomic.AtomicInteger()
                val sink = object : CommandSink {
                    override suspend fun submit(command: CastCommand) = error("Identity required")
                    override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                        if (command is CastCommand.SetMedia) {
                            submitted.incrementAndGet()
                            registry.open((command.media.input as MediaInput.ContainerStream).resource)
                                .read(ByteBuffer.allocate(188), 0)
                        }
                        return CommandResult.Accepted
                    }
                }
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "slow Windows",
                        SourceId("slow-$replyAt"), sink, registry, LogSink.NONE,
                        StartupId("slow-$replyAt"), startup)
                    val result = async { connection.run() }
                    try {
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                val wire = Wire(socket)
                                setup(wire, afterCapabilities = {
                                    clock.set(replyAt)
                                    Thread.sleep(100) // Let the real socket read time out repeatedly.
                                    assertTrue("M3 silence must not close at $replyAt ms", result.isActive)
                                    assertEquals(0, submitted.get())
                                })
                                val play = wire.read()
                                assertEquals("PLAY", play.method)
                                wire.send(RtspMessage.response(play))
                                wire.request("TEARDOWN", 99)
                                assertEquals(99, wire.read().cseq)
                            }
                        }
                        assertEquals(WfdConnectionResult.Finished, result.await())
                        assertEquals(1, submitted.get())
                    } finally { connection.close(); result.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun windowsCanWaitForOptionsSetupAndPlayWithinOriginalBudget() = runBlocking<Unit> {
        withTimeout(10_000) {
            val logs = CopyOnWriteArrayList<String>()
            val clock = java.util.concurrent.atomic.AtomicLong(1)
            val startup = MiracastStartup(0, MonotonicClock(clock::get))
            val local = InetAddress.getByName("127.0.0.1")
            val registry = ContainerRegistry()
            var mediaCount = 0
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.SetMedia) {
                        mediaCount++
                        registry.open((command.media.input as MediaInput.ContainerStream).resource)
                            .read(ByteBuffer.allocate(188), 0)
                    }
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "Windows", SourceId("windows"),
                    sink, registry, LogSink { _, message, _ -> logs += message }, StartupId("windows"), startup,
                    traceRtsp = true)
                val result = async { connection.run() }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket)
                            clock.set(60_000); delay(100); assertTrue(result.isActive)
                            setup(wire) { clock.set(120_000); Thread.sleep(100); assertTrue(result.isActive) }
                            val play = wire.read(); assertEquals("PLAY", play.method)
                            clock.set(179_000); delay(100); assertTrue(result.isActive)
                            wire.sendTogether(RtspMessage.response(play), RtspMessage(
                                "GET_PARAMETER rtsp://127.0.0.1/wfd1.0 RTSP/1.0", mapOf("cseq" to "777")))
                            assertEquals(777, wire.read().cseq)
                            wire.request("TEARDOWN", 99); assertEquals(99, wire.read().cseq)
                        }
                    }
                    assertEquals(WfdConnectionResult.Finished, result.await()); assertEquals(1, mediaCount)
                    assertTrue(logs.any { it.contains("RTSP wire") && it.contains("data=SETUP ") })
                    assertTrue(logs.any { it.contains("RTSP wire") && it.contains("data=PLAY ") })
                    assertTrue(logs.any { it.contains("RTSP handshake") && it.contains("match=PLAY peerResponseMs=") })
                    assertFalse("A keepalive following the PLAY response belongs to the streaming phase",
                        logs.any { it.contains("RTSP handshake") && it.contains("cseq=777") })
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }

    @Test fun silentControlPeerExpiresAtSharedDeadlineAndClosesSocket() = runBlocking<Unit> {
        withTimeout(5000) {
            val clock = java.util.concurrent.atomic.AtomicLong(1)
            val local = InetAddress.getByName("127.0.0.1")
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = CommandResult.Accepted
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "silent", SourceId("silent"),
                    sink, ContainerRegistry(), LogSink.NONE, startup = MiracastStartup(0, MonotonicClock(clock::get)))
                val result = async { connection.run() }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            clock.set(179_999); delay(80); assertTrue(result.isActive)
                            clock.set(180_000)
                            assertTrue(result.await() is WfdConnectionResult.RetryableFailure)
                            socket.soTimeout = 1000; assertEquals(-1, socket.getInputStream().read())
                        }
                    }
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }

    @Test fun startupIdrHasGracePeriodAndStopsOnlyOnValidFrameFeedback() = runBlocking<Unit> {
        withTimeout(5000) {
            val clock = java.util.concurrent.atomic.AtomicLong(1)
            val local = InetAddress.getByName("127.0.0.1")
            val registry = ContainerRegistry()
            val consumer = CompletableDeferred<ContainerStreamLease>()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.SetMedia) {
                        val lease = registry.open((command.media.input as MediaInput.ContainerStream).resource)
                        lease.read(ByteBuffer.allocate(188), 0); consumer.complete(lease)
                    }
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "phone", SourceId("initial"), sink,
                    registry, LogSink.NONE, startup = MiracastStartup(0, MonotonicClock(clock::get)))
                val result = async { connection.run() }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket); setup(wire)
                            wire.send(RtspMessage.response(wire.read()))
                            wire.request("GET_PARAMETER", 90); assertEquals(90, wire.read().cseq)
                            clock.set(250); socket.soTimeout = 80
                            assertThrows(SocketTimeoutException::class.java) { wire.read() }
                            clock.set(251); socket.soTimeout = 1000
                            val request = wire.read(); assertEquals("wfd_idr_request\r\n", request.body)
                            wire.send(RtspMessage.response(request))
                            clock.set(1251)
                            val retry = wire.read(); assertEquals("wfd_idr_request\r\n", retry.body)
                            wire.send(RtspMessage.response(retry))
                            consumer.await().setVideoRecoveryNeeded(false)
                            clock.set(10_000)
                            wire.request("GET_PARAMETER", 91); assertEquals(91, wire.read().cseq)
                            wire.request("TEARDOWN", 92); assertEquals(92, wire.read().cseq)
                        }
                    }
                    assertEquals(WfdConnectionResult.Finished, result.await())
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }

    @Test fun optionalIdrTimeoutsAndLateRejectionDoNotClosePlayingConnection() = runBlocking<Unit> {
        withTimeout(18_000) {
            val local = InetAddress.getLoopbackAddress(); val registry = ContainerRegistry()
            val opened = CompletableDeferred<ContainerStreamLease>()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.SetMedia) {
                        val lease = registry.open((command.media.input as MediaInput.ContainerStream).resource)
                        lease.read(ByteBuffer.allocate(188), 0)
                        lease.setVideoRecoveryNeeded(true) // Before PLAY acknowledgement.
                        opened.complete(lease)
                    }
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("long-gop"), sink, registry, LogSink.NONE)
                val result = async { connection.run() }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket); setup(wire)
                            wire.send(RtspMessage.response(wire.read()))
                            val first = wire.read()
                            assertEquals("wfd_idr_request\r\n", first.body)
                            assertEquals("retry", first.header("session"))
                            val started = System.nanoTime()
                            socket.soTimeout = 4000
                            var requests = 1
                            while ((System.nanoTime() - started) / 1_000_000 < 10_100) {
                                val next = wire.read()
                                assertEquals("SET_PARAMETER", next.method); requests++
                            }
                            assertTrue(requests in 5..7) // 0, 1, 2, 5, 8, 11 seconds.
                            wire.send(RtspMessage.response(first, 405)) // Late unsupported reply is harmless.
                            opened.await().setVideoRecoveryNeeded(false)
                            wire.request("GET_PARAMETER", 90)
                            assertEquals(90, wire.read().cseq)
                            assertTrue(result.isActive)
                            wire.request("TEARDOWN", 91)
                            assertEquals(91, wire.read().cseq)
                        }
                    }
                    assertEquals(WfdConnectionResult.Finished, result.await())
                    assertEquals(ContainerReadResult.Closed, opened.await().read(ByteBuffer.allocate(188), 0))
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }

    @Test fun premediaEofAllowsAnotherAttemptWithTheSameStartupIdentity() = runBlocking<Unit> {
        withTimeout(10_000) {
            val local = InetAddress.getByName("127.0.0.1")
            val source = SourceId("same-source")
            val startup = StartupId("same-startup")
            val commands = CopyOnWriteArrayList<Pair<CastCommand, RequestContext>>()
            val registry = ContainerRegistry()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    commands += command to context
                    if (command is CastCommand.SetMedia) registry.open((command.media.input as MediaInput.ContainerStream).resource)
                        .read(ByteBuffer.allocate(188), 0)
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 2, local).use { server ->
                val first = WfdConnection(local, local, server.localPort, "Phone", source, sink, registry, LogSink.NONE, startup)
                try {
                    val result = async { first.run() }
                    withContext(Dispatchers.IO) { server.accept().close() }
                    assertTrue(result.await() is WfdConnectionResult.RetryableFailure)
                    assertFalse(first.mediaSubmissionStarted)
                    assertFalse(commands.any { it.first is CastCommand.SetMedia || it.first == CastCommand.EndSession })
                } finally { first.close() }
                val second = WfdConnection(local, local, server.localPort, "Phone", source, sink, registry, LogSink.NONE, startup)
                try {
                    val result = async { second.run() }
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket)
                            setup(wire)
                            val play = wire.read()
                            assertEquals("PLAY", play.method)
                            wire.send(RtspMessage.response(play))
                            wire.request("TEARDOWN", 43)
                            assertEquals(200, wire.read().status)
                        }
                    }
                    assertEquals(WfdConnectionResult.Finished, result.await())
                    assertTrue(second.mediaSubmissionStarted)
                } finally { second.close() }
            }
            assertEquals(1, commands.count { it.first is CastCommand.SetMedia })
            assertFalse(commands.any { it.first == CastCommand.EndSession }) // Adapter owns the single final EndSession.
            assertTrue(commands.all { it.second.source == source && it.second.startupId == startup })
            val resource = ((commands.single { it.first is CastCommand.SetMedia }.first as CastCommand.SetMedia).media.input as MediaInput.ContainerStream).resource
            assertThrows(IllegalStateException::class.java) { registry.open(resource) }
        }
    }

    @Test fun gracefulRemoteTeardownAndLocalCloseAreTerminalBeforeMedia() = runBlocking<Unit> {
        withTimeout(5000) {
            val local = InetAddress.getByName("127.0.0.1")
            for (remoteTeardown in listOf(true, false)) {
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("closed"),
                        CommandSink { error("No media expected") }, ContainerRegistry(), LogSink.NONE)
                    try {
                        val result = async { connection.run() }
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                if (remoteTeardown) {
                                    val wire = Wire(socket)
                                    wire.request("TEARDOWN", 1)
                                    assertEquals(200, wire.read().status)
                                } else connection.close()
                            }
                        }
                        assertEquals(WfdConnectionResult.Finished, result.await())
                        assertFalse(connection.mediaSubmissionStarted)
                    } finally { connection.close() }
                }
            }
        }
    }

    @Test fun failureWhileSubmittingMediaIsTerminalAndRevokesContainer() = runBlocking<Unit> {
        withTimeout(5000) {
            val local = InetAddress.getByName("127.0.0.1")
            val registry = ContainerRegistry()
            var resource: MediaResourceId? = null
            val submitted = CompletableDeferred<Unit>()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.SetMedia) {
                        resource = (command.media.input as MediaInput.ContainerStream).resource
                        submitted.complete(Unit)
                        error("media handoff failed")
                    }
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("submitted"), sink,
                    registry, LogSink.NONE, StartupId("submitted"))
                try {
                    val result = async { runCatching { connection.run() } }
                    withContext(Dispatchers.IO) { server.accept().use { setup(Wire(it)); submitted.await() } }
                    assertEquals("media handoff failed", result.await().exceptionOrNull()?.message)
                    assertTrue(connection.mediaSubmissionStarted)
                    assertThrows(IllegalStateException::class.java) { registry.open(requireNotNull(resource)) }
                } finally { connection.close() }
            }
        }
    }

    @Test fun independentPeersDeliverRtpAndRetireOnlyTheirOwnLease() = runBlocking<Unit> {
        withTimeout(10_000) {
            val local = InetAddress.getByName("127.0.0.1")
            val registry = ContainerRegistry()
            val commands = CopyOnWriteArrayList<Pair<SourceId?, CastCommand>>()
            val leases = CopyOnWriteArrayList<ContainerStreamLease>()
            val connections = mutableListOf<WfdConnection>()
            val sockets = mutableListOf<Socket>()
            val jobs = mutableListOf<Job>()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Source identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    check(command != CastCommand.Play) { "Live containers have no local Play timeline" }
                    commands += context.source to command
                    if (command is CastCommand.SetMedia) {
                        val lease = registry.open((command.media.input as MediaInput.ContainerStream).resource)
                        leases += lease
                        lease.read(ByteBuffer.allocate(188), 0)
                    }
                    return CommandResult.Accepted
                }
            }
            try {
                repeat(2) { index ->
                    ServerSocket(0, 1, local).use { server ->
                        val source = SourceId("peer-$index")
                        val connection = WfdConnection(local, local, server.localPort, "Phone", source, sink, registry, LogSink.NONE)
                        connections += connection
                        jobs += launch { connection.run() }
                        withContext(Dispatchers.IO) {
                            val socket = server.accept().also { sockets += it }
                            val wire = Wire(socket)
                            wire.request("OPTIONS", 40)
                            assertEquals(40, wire.read().cseq)
                            wire.send(RtspMessage.response(wire.read()))
                            wire.request("SET_PARAMETER", 41, "wfd_presentation_URL: rtsp://255.255.255.255/wfd1.0 none\r\n")
                            assertEquals(200, wire.read().status)
                            wire.request("SET_PARAMETER", 42, "wfd_trigger_method: SETUP\r\n")
                            assertEquals(42, wire.read().cseq)
                            val setup = wire.read()
                            assertEquals("SETUP rtsp://255.255.255.255/wfd1.0 RTSP/1.0", setup.startLine)
                            val ports = Regex("client_port=(\\d+)-(\\d+)").find(setup.header("transport")!!)!!
                            DatagramSocket(0, local).use { rtp ->
                                val transport = if (index == 0) "RTP/AVP/UDP;unicast;server_port=${rtp.localPort}-0"
                                    else "rtp/avp/udp;Unicast;SERVER_PORT = ${rtp.localPort}-0;rtcp=enabled"
                                wire.send(RtspMessage.response(setup, headers = mapOf("session" to "s$index;timeout=30",
                                    "transport" to transport)))
                                val play = wire.read()
                                assertEquals("PLAY", play.method)
                                val lease = leases[index]
                                wire.send(RtspMessage.response(play))
                                val payload = ByteArray(188) { index.toByte() }.apply { this[0] = 0x47 }
                                val packet = ByteBuffer.allocate(200).put(0x80.toByte()).put(33).putShort(1)
                                    .putInt(0).putInt(index + 1).put(payload).array()
                                rtp.send(DatagramPacket(packet, packet.size, local, ports.groupValues[1].toInt()))
                                val buffer = ByteBuffer.allocate(2048)
                                assertTrue(lease.read(buffer, 1000) is ContainerReadResult.Data)
                                assertArrayEquals(payload, ByteArray(buffer.remaining()).also(buffer::get))
                            }
                        }
                    }
                }
                connections.first().teardown()
                withContext(Dispatchers.IO) {
                    val wire = Wire(sockets.first())
                    val teardown = wire.read()
                    assertEquals("TEARDOWN", teardown.method)
                    wire.send(RtspMessage.response(teardown))
                }
                jobs.first().join()
                assertEquals(ContainerReadResult.Closed, leases.first().read(ByteBuffer.allocate(188), 0))
                assertEquals(ContainerReadResult.Timeout, leases.last().read(ByteBuffer.allocate(188), 0))
                assertTrue(jobs.last().isActive)
                assertTrue(commands.any { it.first == SourceId("peer-0") && it.second == CastCommand.EndSession })
                assertFalse(commands.any { it.first == SourceId("peer-1") && it.second == CastCommand.EndSession })
            } finally {
                connections.forEach { it.close() }; sockets.forEach { it.close() }
                jobs.forEach { it.cancelAndJoin() }; leases.forEach { it.close() }
            }
        }
    }

    @Test fun playWaitsForFirstConsumerReadWhileControlAndTeardownRemainResponsive() = runBlocking<Unit> {
        withTimeout(8000) {
            for (startReader in listOf(false, true)) {
                val local = InetAddress.getByName("127.0.0.1")
                val registry = ContainerRegistry()
                val opened = CompletableDeferred<ContainerStreamLease>()
                val sink = object : CommandSink {
                    override suspend fun submit(command: CastCommand) = error("Identity required")
                    override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                        if (command is CastCommand.SetMedia) opened.complete(registry.open((command.media.input as MediaInput.ContainerStream).resource))
                        return CommandResult.Accepted
                    }
                }
                ServerSocket(0, 1, local).use { server ->
                    val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("slow-consumer"), sink, registry, LogSink.NONE)
                    val result = async { connection.run() }
                    try {
                        withContext(Dispatchers.IO) {
                            server.accept().use { socket ->
                                val wire = Wire(socket); setup(wire)
                                val lease = opened.await()
                                socket.soTimeout = 200
                                assertThrows(SocketTimeoutException::class.java) { wire.read() } // Open is not ready.
                                socket.soTimeout = 3000
                                wire.request("GET_PARAMETER", 70)
                                assertEquals(70, wire.read().cseq) // No blocking wait on RTSP worker.
                                if (startReader) {
                                    assertEquals(ContainerReadResult.Timeout, lease.read(ByteBuffer.allocate(188), 0))
                                    val play = wire.read(); assertEquals("PLAY", play.method)
                                    wire.send(RtspMessage.response(play))
                                }
                                wire.request("TEARDOWN", 71)
                                assertEquals(71, wire.read().cseq)
                            }
                        }
                        assertEquals(WfdConnectionResult.Finished, result.await())
                        assertEquals(ContainerReadResult.Closed, opened.await().read(ByteBuffer.allocate(188), 0))
                    } finally { connection.close(); result.cancelAndJoin() }
                }
            }
        }
    }

    @Test fun missingConsumerTimesOutAndRevokesItsLease() = runBlocking<Unit> {
        withTimeout(8000) {
            val local = InetAddress.getByName("127.0.0.1")
            val registry = ContainerRegistry(); val opened = CompletableDeferred<ContainerStreamLease>()
            val sink = object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.SetMedia) opened.complete(registry.open((command.media.input as MediaInput.ContainerStream).resource))
                    return CommandResult.Accepted
                }
            }
            ServerSocket(0, 1, local).use { server ->
                val connection = WfdConnection(local, local, server.localPort, "Phone", SourceId("no-consumer"), sink, registry, LogSink.NONE)
                val result = async { runCatching { connection.run() } }
                try {
                    withContext(Dispatchers.IO) {
                        server.accept().use { socket ->
                            val wire = Wire(socket); setup(wire); socket.soTimeout = 7000
                            assertThrows(IllegalStateException::class.java) { wire.read() }
                        }
                    }
                    assertEquals("TS consumer startup timed out", result.await().exceptionOrNull()?.message)
                    assertEquals(ContainerReadResult.Closed, opened.await().read(ByteBuffer.allocate(188), 0))
                } finally { connection.close(); result.cancelAndJoin() }
            }
        }
    }
}
