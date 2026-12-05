package com.echo.xcast.receiver

import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.WireCodec
import com.echo.xcast.wire.XCastMessages

import com.echo.xcast.api.*
import com.echo.xcast.common.android.LanEndpoint
import com.echo.xcast.wire.*
import java.net.Socket
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class XCastProtocolAdapterTest {
    private class Registration : XCastRegistration {
        override val registeredName = CompletableDeferred<String>()
        val closed = CompletableDeferred<Unit>()
        override suspend fun close() { closed.complete(Unit) }
    }

    @Test fun manualEndpointSurvivesAdvertisementFailureAndStopRetiresPendingGeneration() = runBlocking {
        val registrations = Channel<Pair<Int, Registration>>(Channel.UNLIMITED)
        val lan = MutableStateFlow<LanEndpoint?>(LanEndpoint("test", "127.0.0.1", 1, false))
        val adapter = XCastProtocolAdapter(this, lan, "tv", "TV", XCastAdvertiser { _, port, _, _ ->
            Registration().also { registrations.trySend(port to it) }
        })
        val sink = CommandSink { error("Discovery must not create media sessions") }
        try {
            adapter.start(sink)
            val (port, first) = withTimeout(3_000) { registrations.receive() }
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
            assertEquals(port, adapter.listening.value?.port)
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2_000
                WireCodec.write(socket.getOutputStream(), XCastMessages.hello(1, "phone", "Phone"))
                val session = requireNotNull(WireCodec.read(socket.getInputStream())).sessionId
                first.registeredName.completeExceptionally(IllegalStateException("NSD daemon unavailable"))
                val (samePort, retry) = withTimeout(3_000) { registrations.receive() }
                assertTrue(first.closed.isCompleted)
                assertEquals(port, samePort)
                WireCodec.write(socket.getOutputStream(), ControlMessage("PING", 2, session))
                assertEquals("PONG", requireNotNull(WireCodec.read(socket.getInputStream())).type)
                retry.registeredName.complete("Renamed TV")
            }
            val published = withTimeout(3_000) { adapter.listening.filterNotNull().first { it.serviceName == "Renamed TV" } }
            assertEquals(port, published.port)
            assertEquals("Renamed TV", published.serviceName)
            lan.value = null
            withTimeout(3_000) { first.closed.await() }
            withTimeout(3_000) { adapter.receiverState.first { it == ReceiverState.STOPPED } }
            assertThrows(java.io.IOException::class.java) { Socket("127.0.0.1", port).close() }
            lan.value = LanEndpoint("test", "127.0.0.1", 2, false)
            val (_, pending) = withTimeout(3_000) { registrations.receive() }
            adapter.stop()
            assertTrue(pending.closed.isCompleted)
            pending.registeredName.complete("Late callback")
            assertNull(adapter.listening.value)
            assertEquals(ReceiverState.STOPPED, adapter.receiverState.value)
        } finally { adapter.stop() }
    }
}
