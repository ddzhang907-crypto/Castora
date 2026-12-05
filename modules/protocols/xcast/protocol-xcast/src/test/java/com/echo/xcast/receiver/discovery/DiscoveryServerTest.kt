package com.echo.xcast.receiver.discovery

import com.echo.xcast.receiver.control.NegotiationFailure
import com.echo.xcast.receiver.control.PreparedMedia
import com.echo.xcast.receiver.control.ReceiverMediaBackend
import com.echo.xcast.wire.ControlIdleTimeout
import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.WireCodec
import com.echo.xcast.wire.XCastMessages
import com.echo.xcast.wire.boolean
import com.echo.xcast.wire.string

import com.echo.xcast.wire.*
import java.net.Socket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class DiscoveryServerTest {
    @Test fun nineMirrorsShareListenerAndOneDisconnectKeepsOthersStreaming() = runBlocking {
        val media = MediaCapabilities(listOf(VideoMode("test", 1280, 720, 30, 500_000, 6_000_000)))
        val config = MediaConfig(1, 41000, VideoConfig(1280, 720, 30, 3_000_000, 1, 0, "Z0IAH/QCgC3I", "aM48gA=="))
        val live = java.util.concurrent.atomic.AtomicInteger()
        val backend = object : ReceiverMediaBackend {
            override val videoMirror = true
            override val busy get() = live.get() >= 9
            override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia {
                if (live.incrementAndGet() > 9) { live.decrementAndGet(); throw NegotiationFailure("RESOURCE_EXHAUSTED") }
                val udp = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
                return object : PreparedMedia {
                    override val udpPort = udp.localPort
                    override val feedbackSsrc = 2L
                    private val closed = java.util.concurrent.atomic.AtomicBoolean()
                    override fun start() = Unit
                    override fun close() { if (closed.compareAndSet(false, true)) { udp.close(); live.decrementAndGet() } }
                }
            }
        }
        val server = DiscoveryServer("127.0.0.1", "tv", "TV", media = media, backend = backend)
        val job = launch(Dispatchers.IO) { server.serve() }
        val sockets = mutableListOf<Pair<Socket, String>>()
        fun open(): Pair<Socket, ControlMessage> {
            val socket = Socket("127.0.0.1", server.port).apply { soTimeout = 3_000 }
            WireCodec.write(socket.getOutputStream(), XCastMessages.hello(1, "phone", "Phone", media))
            return socket to requireNotNull(WireCodec.read(socket.getInputStream()))
        }
        try {
            repeat(9) {
                val (socket, hello) = open()
                assertFalse(hello.body.boolean("busy"))
                val identity = requireNotNull(hello.sessionId)
                sockets += socket to identity
                WireCodec.write(socket.getOutputStream(), ControlMessage("CONFIG", 2, identity, config.json()))
                assertEquals("READY", WireCodec.read(socket.getInputStream())!!.type)
                WireCodec.write(socket.getOutputStream(), ControlMessage("START", 3, identity,
                    buildJsonObject { put("generation", 1) }))
                assertEquals("STARTED", WireCodec.read(socket.getInputStream())!!.type)
            }
            val (probe, caps) = open()
            probe.use {
                assertTrue(caps.body.boolean("busy"))
                WireCodec.write(it.getOutputStream(), ControlMessage("CONFIG", 2, caps.sessionId, config.json()))
                assertEquals("RESOURCE_EXHAUSTED", WireCodec.read(it.getInputStream())!!.body.string("code"))
                assertNull("Only the rejected TCP connection must close", WireCodec.read(it.getInputStream()))
            }
            assertEquals(9, live.get())
            sockets.first().first.close()
            withTimeout(3_000) { while (live.get() != 8) delay(10) }
            for ((socket, identity) in sockets.drop(1)) {
                WireCodec.write(socket.getOutputStream(), ControlMessage("PING", 4, identity))
                assertEquals("PONG", WireCodec.read(socket.getInputStream())!!.type)
            }
            val (replacement, available) = open()
            replacement.use {
                assertFalse(available.body.boolean("busy"))
                WireCodec.write(it.getOutputStream(), ControlMessage("CONFIG", 2, available.sessionId, config.json()))
                assertEquals("READY", WireCodec.read(it.getInputStream())!!.type)
                assertEquals(9, live.get())
            }
        } finally { sockets.forEach { it.first.close() }; server.close(); job.cancelAndJoin() }
        assertEquals(0, live.get())
    }

    @Test fun realSocketReadyHasBoundUdpAndDisconnectReleasesReservation() = runBlocking {
        val media = MediaCapabilities(listOf(VideoMode("test", 1280, 720, 30, 500_000, 6_000_000)))
        val config = MediaConfig(1, 41000, VideoConfig(1280, 720, 30, 3_000_000, 1, 0, "Z0IAH/QCgC3I", "aM48gA=="))
        val closed = CompletableDeferred<Int>()
        val backend = object : ReceiverMediaBackend {
            override val videoMirror = true
            override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia {
                val udp = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
                return object : PreparedMedia {
                    override val udpPort = udp.localPort
                    override val feedbackSsrc = 2L
                    override fun start() = Unit
                    override fun close() { udp.close(); closed.complete(udpPort) }
                }
            }
        }
        val server = DiscoveryServer("127.0.0.1", "tv", "TV", media = media, backend = backend)
        val job = launch(Dispatchers.IO) { runCatching { server.serve() } }
        try {
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 2_000
                WireCodec.write(socket.getOutputStream(), XCastMessages.hello(1, "p", "P", media))
                val hello = XCastMessages.receiver(WireCodec.read(socket.getInputStream())!!, 1)
                WireCodec.write(socket.getOutputStream(), ControlMessage("CONFIG", 2, hello.sessionId, config.json()))
                val ready = MediaReady.parse(WireCodec.read(socket.getInputStream())!!.body, config)
                assertThrows(java.net.BindException::class.java) {
                    DatagramSocket(InetSocketAddress("127.0.0.1", ready.udpPort)).close()
                }
            }
            val port = withTimeout(3_000) { closed.await() }
            DatagramSocket(InetSocketAddress("127.0.0.1", port)).close()
            // A malformed/disconnected media client has not retired the listener.
            Socket("127.0.0.1", server.port).use { socket ->
                socket.soTimeout = 2_000
                WireCodec.write(socket.getOutputStream(), XCastMessages.hello(1, "p2", "P2", media))
                assertFalse(WireCodec.read(socket.getInputStream())!!.body.boolean("busy"))
            }
        } finally { server.close(); job.cancelAndJoin() }
    }

    @Test fun boundedListenerSurvivesMalformedPeerAndClosesAllClients() = runBlocking {
        val server = DiscoveryServer("127.0.0.1", "tv", "TV")
        val job = launch(Dispatchers.IO) { runCatching { server.serve() } }
        try {
            Socket("127.0.0.1", server.port).use {
                it.soTimeout = 2_000
                it.getOutputStream().write(byteArrayOf(-1, -1, -1, -1))
                assertEquals(-1, it.getInputStream().read())
            }
            Socket("127.0.0.1", server.port).use {
                it.soTimeout = 2_000
                WireCodec.write(it.getOutputStream(), XCastMessages.hello(1, "p", "Phone"))
                val hello = XCastMessages.receiver(WireCodec.read(it.getInputStream())!!, 1, "tv")
                WireCodec.write(it.getOutputStream(), ControlMessage("PING", 2, hello.sessionId))
                assertEquals("PONG", WireCodec.read(it.getInputStream())!!.type)
                server.close()
                assertEquals(-1, it.getInputStream().read())
            }
        } finally { server.close(); job.cancelAndJoin() }
    }

    @Test fun partialEstablishedMessageExpiresAfterTwoIdleWindows() = runBlocking {
        val clock = AtomicLong(0)
        val server = DiscoveryServer("127.0.0.1", "tv", "TV", clock::get)
        val job = launch(Dispatchers.IO) { runCatching { server.serve() } }
        try {
            Socket("127.0.0.1", server.port).use {
                it.soTimeout = 2_000
                // Confirm the handler is running, then feed a partial next frame.
                WireCodec.write(it.getOutputStream(), XCastMessages.hello(1, "p", "Phone"))
                assertEquals("CAPS", WireCodec.read(it.getInputStream())!!.type)
                it.getOutputStream().write(0)
                clock.set(60_001)
                assertEquals(-1, it.getInputStream().read())
            }
        } finally { server.close(); job.cancelAndJoin() }
    }

    @Test fun partialPingSurvivesFirstWindowAndCompletePingClearsSuspect() = runBlocking {
        withTimeout(5_000) {
            val clock = AtomicLong(0)
            val states = kotlinx.coroutines.channels.Channel<ControlIdleTimeout.State>(8)
            val server = DiscoveryServer("127.0.0.1", "tv", "TV", clock::get,
                controlState = { states.trySend(it) })
            val job = launch(Dispatchers.IO) { server.serve() }
            try {
                Socket("127.0.0.1", server.port).use { peer ->
                    peer.soTimeout = 2_000
                    val output = peer.getOutputStream(); val input = peer.getInputStream()
                    WireCodec.write(output, XCastMessages.hello(1, "p", "Phone"))
                    val hello = requireNotNull(WireCodec.read(input))
                    val ping = WireCodec.encode(ControlMessage("PING", 2, hello.sessionId))
                    output.write(ping, 0, 2)
                    clock.set(30_000)
                    assertEquals(ControlIdleTimeout.State.SUSPECT, states.receive())
                    output.write(ping, 2, ping.size - 2)
                    assertEquals("PONG", WireCodec.read(input)!!.type)
                    assertEquals(ControlIdleTimeout.State.HEALTHY, states.receive())
                    clock.set(60_000)
                    assertEquals(ControlIdleTimeout.State.SUSPECT, states.receive())
                    WireCodec.write(output, ControlMessage("STOP", 3, hello.sessionId))
                    assertEquals("STOPPED", WireCodec.read(input)!!.type)
                    clock.set(90_000)
                    assertEquals(-1, input.read())
                    assertEquals(ControlIdleTimeout.State.EXPIRED, states.receive())
                }
            } finally { server.close(); job.cancelAndJoin(); states.close() }
        }
    }
}
