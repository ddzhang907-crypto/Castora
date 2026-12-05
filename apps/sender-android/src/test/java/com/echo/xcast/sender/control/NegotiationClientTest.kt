package com.echo.xcast.sender.control

import com.echo.xcast.wire.ANDROID_SYSTEM_INPUT
import com.echo.xcast.wire.ControlIdleTimeout
import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.WireCodec
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.obj

import com.echo.xcast.wire.*
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NegotiationClientTest {
    private val media = MediaCapabilities(listOf(VideoMode("encoder", 1280, 720, 30, 500_000, 6_000_000)))
    private val config = MediaConfig(1, 41000,
        VideoConfig(1280, 720, 30, 3_000_000, 1, 0, "Z0IAH/QCgC3I", "aM48gA=="))

    @Test fun optionalInputTimeoutAndLateReplyLeaveCastingConnectionAlive() = runBlocking {
        withTimeout(8_000) {
            ServerSocket(0).use { listener ->
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 5_000
                        val input = peer.getInputStream(); val output = peer.getOutputStream()
                        val hello = WireCodec.read(input)!!
                        assertTrue(hello.body["features"]!!.jsonArray.contains(JsonPrimitive(ANDROID_SYSTEM_INPUT)))
                        val offered = caps(hello.id)
                        WireCodec.write(output, offered.copy(body = JsonObject(offered.body +
                            ("features" to JsonArray(offered.body["features"]!!.jsonArray + JsonPrimitive(ANDROID_SYSTEM_INPUT))))))
                        var pendingInput: ControlMessage? = null
                        var pings = 0
                        while (true) {
                            val message = WireCodec.read(input) ?: break
                            when (message.type) {
                                "CONFIG" -> WireCodec.write(output, ControlMessage("READY", message.id, "session", MediaReady(config, 42000, 2).json()))
                                "START" -> WireCodec.write(output, ControlMessage("STARTED", message.id, "session", message.body))
                                "INPUT_OPEN" -> pendingInput = message
                                "PING" -> {
                                    WireCodec.write(output, ControlMessage("PONG", message.id, "session"))
                                    if (pendingInput != null && ++pings >= 8) {
                                        WireCodec.write(output, ControlMessage("INPUT_READY", pendingInput!!.id, "session", buildJsonObject { put("inputPort", 43000) }))
                                        pendingInput = null
                                    }
                                }
                                "STOP" -> {
                                    WireCodec.write(output, ControlMessage("STOPPED", message.id, "session"))
                                    // Let the client consume STOPPED and close; peer EOF must not race the reply.
                                    assertEquals(-1, input.read())
                                    break
                                }
                            }
                        }
                        assertTrue(pings >= 8)
                    }
                }
                val socket = Socket("127.0.0.1", listener.localPort)
                val finished = CompletableDeferred<Unit>()
                val client = NegotiationClient(socket, this, heartbeatMs = 50, remoteInput = true, inputTimeoutMs = 200)
                val job = launch {
                    try {
                        client.run("phone", "Phone", media, "tv") {
                            client.configure(config); client.start()
                            assertEquals(0, client.openInput())
                            delay(600)
                            assertFalse(socket.isClosed)
                            client.stop(); finished.complete(Unit)
                        }
                    } catch (failure: Throwable) { finished.completeExceptionally(failure) }
                }
                try { finished.await(); server.await() }
                finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    @Test fun latePartialPongRecoversAndOnlyTwoConsecutiveWindowsDisconnect() = runBlocking {
        withTimeout(7_000) {
            ServerSocket(0).use { listener ->
                val states = java.util.concurrent.CopyOnWriteArrayList<ControlIdleTimeout.State>()
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 4_000
                        val input = peer.getInputStream(); val output = peer.getOutputStream()
                        WireCodec.write(output, caps(WireCodec.read(input)!!.id))
                        val first = WireCodec.read(input)!!
                        assertEquals("PING", first.type)
                        val pong = WireCodec.encode(ControlMessage("PONG", first.id, "session"))
                        output.write(pong, 0, 2)
                        delay(1_200) // past one window and this PING's request timeout
                        assertTrue(ControlIdleTimeout.State.SUSPECT in states)
                        output.write(pong, 2, pong.size - 2)
                        val retry = WireCodec.read(input)!!
                        assertEquals("PING", retry.type)
                        WireCodec.write(output, ControlMessage("PONG", retry.id, "session"))
                        while (WireCodec.read(input) != null) { /* then omit all replies */ }
                    }
                }
                val socket = Socket("127.0.0.1", listener.localPort)
                val failure = CompletableDeferred<Exception>()
                val client = NegotiationClient(socket, this, idleWindowMs = 1_000, heartbeatMs = 50, controlState = { states += it })
                val job = launch {
                    try { client.run("p", "P", media, "tv") { } }
                    catch (error: Exception) { failure.complete(error) }
                }
                try {
                    failure.await(); server.await()
                    assertEquals(listOf(ControlIdleTimeout.State.SUSPECT, ControlIdleTimeout.State.HEALTHY,
                        ControlIdleTimeout.State.SUSPECT, ControlIdleTimeout.State.EXPIRED), states.toList())
                    assertTrue(socket.isClosed)
                } finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    @Test fun heartbeatPassesPendingConfigThenReadyStartStopUseMatchingSession() = runBlocking {
        withTimeout(8_000) {
            ServerSocket(0).use { listener ->
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 5_000
                        val input = peer.getInputStream()
                        val output = peer.getOutputStream()
                        val hello = WireCodec.read(input)!!
                        assertEquals(media, MediaCapabilities.parse(hello.body.obj("media")))
                        WireCodec.write(output, caps(hello.id))
                        val configure = WireCodec.read(input)!!
                        assertEquals("CONFIG", configure.type)
                        assertEquals("session", configure.sessionId)
                        assertEquals(config, MediaConfig.parse(configure.body))
                        val ping = WireCodec.read(input)!! // heartbeat must run while CONFIG awaits READY
                        assertEquals("PING", ping.type)
                        assertTrue(ping.id > configure.id)
                        WireCodec.write(output, ControlMessage("PONG", ping.id, "session"))
                        WireCodec.write(output, ControlMessage("READY", configure.id, "session", MediaReady(config, 42000, 2).json()))
                        val start = WireCodec.read(input)!!
                        assertEquals("START", start.type)
                        WireCodec.write(output, ControlMessage("STARTED", start.id, "session", start.body))
                        val stop = WireCodec.read(input)!!
                        assertEquals("STOP", stop.type)
                        WireCodec.write(output, ControlMessage("STOPPED", stop.id, "session"))
                        assertEquals(-1, input.read())
                    }
                }
                val finished = CompletableDeferred<Unit>()
                val socket = Socket("127.0.0.1", listener.localPort)
                val client = NegotiationClient(socket, this)
                val job = launch {
                    try {
                        client.run("phone", "Phone", media, "tv") {
                            assertEquals(42000, client.configure(config).udpPort)
                            client.start()
                            client.stop()
                            finished.complete(Unit)
                        }
                    } catch (failure: Exception) { if (!finished.isCompleted) finished.completeExceptionally(failure) }
                }
                try { finished.await(); server.await() }
                finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    @Test fun alteredReadyCannotEnableStart() = runBlocking {
        withTimeout(5_000) {
            ServerSocket(0).use { listener ->
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 3_000
                        WireCodec.write(peer.getOutputStream(), caps(WireCodec.read(peer.getInputStream())!!.id))
                        val configure = WireCodec.read(peer.getInputStream())!!
                        WireCodec.write(peer.getOutputStream(), ControlMessage("READY", configure.id, "session",
                            MediaReady(config.copy(generation = 2), 42000, 2).json()))
                        assertEquals(-1, peer.getInputStream().read())
                    }
                }
                val socket = Socket("127.0.0.1", listener.localPort)
                val failure = CompletableDeferred<Throwable>()
                val client = NegotiationClient(socket, this)
                val job = launch {
                    try { client.run("p", "P", media, "tv") { client.configure(config); fail("Changed CONFIG accepted") } }
                    catch (error: Exception) { failure.complete(error) }
                }
                try { assertTrue(failure.await() is IllegalArgumentException); server.await() }
                finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    @Test fun stopWithoutReplyStillClosesLocallyWithinDeadline() = runBlocking {
        withTimeout(5_000) {
            ServerSocket(0).use { listener ->
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 2_000
                        WireCodec.write(peer.getOutputStream(), caps(WireCodec.read(peer.getInputStream())!!.id))
                        assertEquals("STOP", WireCodec.read(peer.getInputStream())!!.type)
                        assertEquals(-1, peer.getInputStream().read())
                    }
                }
                val socket = Socket("127.0.0.1", listener.localPort)
                val client = NegotiationClient(socket, this)
                val job = launch { runCatching { client.run("p", "P", media, "tv") { client.stop() } } }
                try { server.await(); assertTrue(socket.isClosed) }
                finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    @Test fun optionalTransportTimeoutAndLateAckDoNotCloseMediaControl() = runBlocking {
        optionalTimeout(transport = true)
    }

    @Test fun optionalFecTimeoutAndLateAckDoNotCloseMediaControl() = runBlocking {
        optionalTimeout(transport = false)
    }

    private suspend fun optionalTimeout(transport: Boolean) = coroutineScope {
        withTimeout(8_000) {
            val selected = config.copy(adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true,
                congestionFeedback = true, shortFec = true, fecSsrc = 3, fecControl = true,
                trackUpdates = true, burstTolerance = true, adaptiveTransport = transport)
            val command = if (transport) "TRANSPORT_BUDGET" else "FEC_STATE"
            val reply = if (transport) "TRANSPORT_READY" else "FEC_READY"
            ServerSocket(0).use { listener ->
                val server = async(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 5_000
                        val input = peer.getInputStream(); val output = peer.getOutputStream()
                        fun next(): ControlMessage {
                            while (true) {
                                val message = requireNotNull(WireCodec.read(input))
                                if (message.type != "PING") return message
                                WireCodec.write(output, ControlMessage("PONG", message.id, "session"))
                            }
                        }
                        WireCodec.write(output, caps(next().id, listOf("fecControl")))
                        val configure = next()
                        WireCodec.write(output, ControlMessage("READY", configure.id, "session", MediaReady(selected, 42000, 2).json()))
                        val start = next()
                        WireCodec.write(output, ControlMessage("STARTED", start.id, "session", start.body))
                        val enable = next(); assertEquals(command, enable.type)
                        // Wait for the compensating OFF; the first optional request must time out locally.
                        val disable = next(); assertEquals(command, disable.type)
                        WireCodec.write(output, ControlMessage(reply, enable.id, "session", enable.body))
                        WireCodec.write(output, ControlMessage(reply, disable.id, "session", disable.body))
                        val stop = next(); assertEquals("STOP", stop.type)
                        WireCodec.write(output, ControlMessage("STOPPED", stop.id, "session"))
                        assertEquals(-1, input.read())
                    }
                }
                val finished = CompletableDeferred<Unit>()
                val socket = Socket("127.0.0.1", listener.localPort)
                val client = NegotiationClient(socket, this)
                val job = launch {
                    try {
                        client.run("p", "P", media, "tv") {
                            client.configure(selected); client.start()
                            suspend fun change(generation: Int, revision: Int, enabled: Boolean) = if (transport)
                                client.transportBudget(TransportBudgetRequest(generation, revision,
                                    if (enabled) TransportBudget.WEAK else TransportBudget.NORMAL))
                                else client.fecState(FecState(generation, revision, enabled))
                            assertFalse(change(1, 1, true))
                            assertFalse(socket.isClosed)
                            assertTrue(change(1, 2, false))
                            assertFalse(change(2, 1, true))
                            client.stop(); finished.complete(Unit)
                        }
                    } catch (failure: Exception) { if (!finished.isCompleted) finished.completeExceptionally(failure) }
                }
                try { finished.await(); server.await() }
                finally { socket.close(); job.cancelAndJoin() }
            }
        }
    }

    private fun caps(id: Long, extensions: List<String> = emptyList()) = ControlMessage("CAPS", id, "session", buildJsonObject {
        put("deviceId", "tv"); put("name", "TV"); put("role", "receiver")
        put("features", JsonArray((listOf("discovery", "negotiation") + extensions).map(::JsonPrimitive)))
        put("videoMirror", false); put("playbackAudio", false); put("busy", false); put("media", media.json())
    })
}
