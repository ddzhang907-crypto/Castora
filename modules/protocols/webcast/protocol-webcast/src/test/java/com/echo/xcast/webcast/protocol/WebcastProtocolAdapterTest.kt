package com.echo.xcast.webcast.protocol

import com.echo.xcast.api.*
import com.echo.xcast.webcast.api.WebcastStreams
import com.echo.xcast.webcast.api.WebcastIdentity
import com.echo.xcast.webcast.api.WebcastSignal
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class WebcastProtocolAdapterTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun missingCodeRetriesEveryFifteenSecondsAndStopsAfterRecoveryOrShutdown() = runBlocking {
        val clock = TestCoroutineScheduler()
        val f = Fixture(dispatcher = UnconfinedTestDispatcher(clock))
        suspend fun registered(code: String?) {
            val value = code?.let { "\"$it\"" } ?: "null"
            f.connection.await().send("""{"version":1,"type":"registered","requestId":"retry","receiverId":"tv","token":"registration-token-fixture-1234","code":$value,"expiresAt":1800000300000}""")
            withTimeout(5000) { while (!f.adapter.guide.value.online || f.adapter.guide.value.code != code) delay(10) }
        }
        suspend fun noRequest() { assertNull(withTimeoutOrNull(100) { f.outbound.receive() }) }
        try {
            f.start()
            withTimeout(5000) { while (f.adapter.guide.value.code == null) delay(10) }
            registered(null)
            repeat(2) {
                clock.advanceTimeBy(14_999); clock.runCurrent(); noRequest()
                clock.advanceTimeBy(1); clock.runCurrent()
                assertTrue(f.next("availability").contains("\"busy\":false"))
            }
            registered("87654321")
            clock.advanceTimeBy(45_000); clock.runCurrent(); noRequest()
            assertEquals("87654321", f.adapter.guide.value.code)
            registered(null)
            f.adapter.stop()
            clock.advanceTimeBy(45_000); clock.runCurrent(); noRequest()
            assertEquals(ReceiverState.STOPPED, f.adapter.receiverState.value)
            assertTrue(f.commands.isEmpty())
        } finally { f.close() }
    }

    @Test fun expiresStructuredCodeAndStopClearsRegistration() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            withTimeout(5000) { while (f.adapter.guide.value.code == null) delay(10) }
            val expiry = System.currentTimeMillis() + 300
            f.connection.await().send("""{"version":1,"type":"registered","requestId":"expiry","receiverId":"tv","token":"registration-token-fixture-1234","code":"87654321","expiresAt":$expiry}""")
            withTimeout(5000) { while (f.adapter.guide.value.code != "87654321") delay(10) }
            assertEquals(expiry, f.adapter.guide.value.expiresAt)
            withTimeout(5000) { while (f.adapter.guide.value.code != null) delay(10) }
            assertEquals(ReceiverState.STARTING, f.adapter.receiverState.value)
            f.adapter.stop()
            assertFalse(f.adapter.guide.value.online)
            assertNull(f.adapter.guide.value.code)
            assertNull(f.adapter.guide.value.expiresAt)
        } finally { f.close() }
    }
    private class Fixture(maxSessions: Int = 4, dispatcher: CoroutineDispatcher = Dispatchers.Default) {
        val server = MockWebServer()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val streams = WebcastStreams(maxSessions)
        val outbound = Channel<String>(32)
        val connection = CompletableDeferred<WebSocket>()
        val commands = CopyOnWriteArrayList<CastCommand>()
        val contexts = CopyOnWriteArrayList<RequestContext>()
        val capacityNotices = java.util.concurrent.atomic.AtomicInteger()
        val adapter: WebcastProtocolAdapter
        init {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { connection.complete(webSocket) }
                override fun onMessage(webSocket: WebSocket, text: String) { outbound.trySend(text) }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            }))
            server.start()
            adapter = WebcastProtocolAdapter(scope, server.url("/").toString().trimEnd('/'), "Fixture", streams, { true }, true)
        }
        suspend fun start(allow: Boolean = true) {
            adapter.start(object : CommandSink {
                override fun reportCapacityExceeded() { capacityNotices.incrementAndGet() }
                override suspend fun submit(command: CastCommand) = submit(command, RequestContext())
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    commands += command; contexts += context
                    return if (allow) CommandResult.Accepted else CommandResult.Rejected(RejectReason.BUSY, "Fixture capacity")
                }
            })
            assertTrue(next().contains("register"))
            connection.await().send("""{"version":1,"type":"registered","requestId":"r","receiverId":"tv","token":"registration-token-fixture-1234","code":"12345678","expiresAt":1800000300000}""")
        }
        suspend fun pair(identity: String = "session-fixture") {
            connection.await().send("""{"version":1,"type":"pair-request","requestId":"p","sessionId":"$identity","generation":1}""")
        }
        suspend fun next(type: String? = null): String = withTimeout(5000) {
            var message = outbound.receive()
            while (if (type == null) message.contains("\"type\":\"availability\"") else !message.contains("\"type\":\"$type\""))
                message = outbound.receive()
            message
        }
        suspend fun close() { adapter.stop(); scope.cancel(); server.shutdown() }
    }

    @Test fun reservesBeforeAcceptAndRejectsBusyWithoutLoadingMedia() = runBlocking {
        val f = Fixture()
        try {
            f.start(allow = false); f.pair()
            assertTrue(f.next().contains("reject"))
            assertEquals(1, f.commands.size)
            assertTrue(f.commands.single() is CastCommand.BeginStartup)
            assertEquals(CommandOrigin.REMOTE_PROTOCOL, f.contexts.single().origin)
            assertNotNull(f.contexts.single().startupId)
        } finally { f.close() }
    }
    @Test fun cloudDisconnectDoesNotEndBoundMediaAndCloseRevokesItsResource() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.pair(); assertTrue(f.next().contains("accept"))
            val ws = f.connection.await()
            ws.send("""{"version":1,"type":"paired","requestId":"k","sessionId":"session-fixture","generation":1,"token":"session-token-fixture-1234567890"}""")
            ws.send("""{"version":1,"type":"offer","requestId":"o","sessionId":"session-fixture","generation":1,"token":"session-token-fixture-1234567890","sdp":"v=0\r\n"}""")
            withTimeout(5000) { while (f.commands.none { it is CastCommand.SetMedia }) delay(10) }
            val media = (f.commands.first { it is CastCommand.SetMedia } as CastCommand.SetMedia).media
            val lease = f.streams.acquire((media.input as MediaInput.ManagedStream).resource)!!
            ws.close(1000, null)
            withTimeout(5000) { while (f.adapter.guide.value.online) delay(10) }
            assertFalse(f.commands.any { it == CastCommand.EndSession })
            assertFalse(f.adapter.guide.value.busy)
            assertNull(f.streams.acquire((media.input as MediaInput.ManagedStream).resource))
            f.adapter.stop()
            lease.close()
        } finally { f.close() }
    }
    @Test fun retiringNativeLeaseRejectsPairBeforeReservingAnotherSession() = runBlocking {
        val f = Fixture(maxSessions = 1)
        val registration = f.streams.register(WebcastIdentity("retiring", 1), { true }) {}
        val lease = f.streams.acquire(registration.resource)!!
        registration.close()
        try {
            f.start(); f.pair()
            val reply = f.next()
            assertTrue(reply.contains("reject")); assertTrue(reply.contains("BUSY"))
            assertTrue(f.commands.isEmpty())
            assertEquals(1, f.capacityNotices.get())
        } finally { lease.close(); f.close() }
    }

    @Test fun multipleBrowsersHaveIndependentSignalsAndDisconnectOnlyTheirOwnMedia() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            val ws = f.connection.await()
            for (identity in listOf("one", "two")) {
                f.pair(identity); assertTrue(f.next().contains("accept"))
                assertTrue(f.next("availability").contains("\"busy\":false"))
                ws.send("""{"version":1,"type":"paired","requestId":"k","sessionId":"$identity","generation":1,"token":"session-token-$identity-1234567890"}""")
                ws.send("""{"version":1,"type":"offer","requestId":"o","sessionId":"$identity","generation":1,"token":"session-token-$identity-1234567890","sdp":"v=0\r\n"}""")
            }
            withTimeout(5000) { while (f.commands.count { it is CastCommand.SetMedia } != 2) delay(10) }
            val media = f.commands.filterIsInstance<CastCommand.SetMedia>()
            val leases = media.map { f.streams.acquire((it.media.input as MediaInput.ManagedStream).resource)!! }
            ws.send("""{"version":1,"type":"registered","requestId":"new-code","receiverId":"tv","token":"registration-token-fixture-1234","code":"87654321","expiresAt":1800000300000}""")
            withTimeout(5000) { while (f.adapter.guide.value.code != "87654321") delay(10) }
            // A v1 unscoped error (including a legacy server rejecting availability) is not a media end.
            ws.send("""{"version":1,"type":"error","requestId":"legacy","code":"BUSY"}""")
            ws.send("""{"version":1,"type":"end","requestId":"end","sessionId":"one","generation":1,"token":"session-token-one-1234567890","reason":"user"}""")
            withTimeout(5000) { while (f.commands.none { it == CastCommand.EndSession }) delay(10) }
            assertEquals(1, f.commands.count { it == CastCommand.EndSession })
            val endIndex = f.commands.indexOf(CastCommand.EndSession)
            assertEquals(SourceId("one"), f.contexts[endIndex].source)
            assertFalse(leases[0].send(WebcastSignal.Status(true)))
            assertTrue(leases[1].send(WebcastSignal.Status(true)))
            assertTrue(f.next("status").contains("\"sessionId\":\"two\""))
            leases.forEach { it.close() }
        } finally { f.close() }
    }
}
