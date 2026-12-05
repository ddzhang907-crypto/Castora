package com.echo.xcast.receiver.control

import com.echo.xcast.wire.ANDROID_SYSTEM_INPUT
import com.echo.xcast.wire.AudioConfig
import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.XCastMessages
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.boolean
import com.echo.xcast.wire.int
import com.echo.xcast.wire.string

import com.echo.xcast.wire.*
import java.net.InetSocketAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverNegotiationTest {
    private val media = MediaCapabilities(listOf(VideoMode("hardware", 1280, 720, 30, 500_000, 6_000_000)), true)
    private val config = MediaConfig(1, 41000,
        VideoConfig(1280, 720, 30, 3_000_000, 1, 0, "Z0IAH/QCgC3I", "aM48gA=="))

    private class Lease : PreparedMedia {
        override val udpPort = 42000
        override val feedbackSsrc = 2L
        var starts = 0
        var closes = 0
        val updates = mutableListOf<MediaConfig>()
        val fecStates = mutableListOf<FecState>()
        val budgets = mutableListOf<TransportBudgetRequest>()
        override fun transportBudget(request: TransportBudgetRequest) { budgets += request }
        override fun fecState(state: FecState) { fecStates += state }
        override fun update(config: MediaConfig) { updates += config }
        override fun start() { starts++ }
        override fun close() { closes++ }
    }
    private class Backend : ReceiverMediaBackend {
        override val videoMirror = true
        override var busy = false
        override val playbackAudio = true
        override val adaptiveBitrate = true
        override val performanceTiers = true
        override val realtimeV2 = true
        override val extensions = setOf("trackUpdates", "congestionFeedback", "shortFec", "burstTolerance", "fecControl", "adaptiveTransport")
        var count = 0
        val gate = CompletableDeferred<Unit>()
        val leases = mutableListOf<Lease>()
        var failure: String? = null
        var ignoreCancellation = false
        var endpoint: InetSocketAddress? = null
        override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia {
            count++
            endpoint = peer
            if (ignoreCancellation) withContext(NonCancellable) { gate.await() } else gate.await()
            failure?.let { throw NegotiationFailure(it) }
            return Lease().also { leases += it }
        }
    }
    private inner class Fixture(scope: CoroutineScope, val backend: ReceiverMediaBackend,
        sessionId: String = "s", input: ReceiverInputControl? = null) {
        val replies = mutableListOf<ControlMessage>()
        val session = ReceiverNegotiation(scope, "tv", "TV", sessionId, media,
            InetSocketAddress("127.0.0.1", 12345), backend, input = input, send = { replies += it })
        suspend fun hello() { session.receive(XCastMessages.hello(1, "phone", "Phone", media)) }
        suspend fun command(type: String, id: Long, body: JsonObject = buildJsonObject {}) {
            session.receive(ControlMessage(type, id, sessionId, body))
        }
        private val sessionId = sessionId
    }


    @Test fun simultaneousMirrorsStopAndReconnectIndependently() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val first = Fixture(this, backend, sessionId = "one")
        val second = Fixture(this, backend, sessionId = "two")
        first.hello(); first.command("CONFIG", 2, config.json()); runCurrent()
        first.command("START", 3, buildJsonObject { put("generation", 1) })
        second.hello()
        assertFalse(second.replies.last().body.boolean("busy"))
        second.command("CONFIG", 2, config.json()); runCurrent()
        second.command("START", 3, buildJsonObject { put("generation", 1) })
        assertEquals(listOf(1, 1), backend.leases.map { it.starts })
        first.session.close()
        assertEquals(listOf(1, 0), backend.leases.map { it.closes })
        second.command("PING", 4)
        assertEquals("PONG", second.replies.last().type)
        val replacement = Fixture(this, backend, sessionId = "three")
        replacement.hello(); replacement.command("CONFIG", 2, config.json()); runCurrent()
        replacement.command("START", 3, buildJsonObject { put("generation", 1) })
        assertEquals(listOf(1, 0, 0), backend.leases.map { it.closes })
        replacement.session.close(); second.session.close()
        assertTrue(backend.leases.all { it.closes == 1 })
    }

    @Test fun helloReportsSharedCapacityAndRejectedPreparationDoesNotRetireOtherMirror() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val first = Fixture(this, backend)
        first.hello(); first.command("CONFIG", 2, config.json()); runCurrent()
        backend.busy = true
        backend.failure = "RESOURCE_EXHAUSTED"
        val second = Fixture(this, backend, sessionId = "other")
        second.hello()
        assertTrue(second.replies.last().body.boolean("busy"))
        second.command("CONFIG", 2, config.json()); runCurrent()
        assertEquals("RESOURCE_EXHAUSTED", second.replies.last().body.string("code"))
        assertEquals(0, backend.leases.single().closes)
        backend.busy = false; backend.failure = null
        second.command("CONFIG", 3, config.json()); runCurrent()
        assertEquals("READY", second.replies.last().type)
        first.session.close(); second.session.close()
        assertTrue(backend.leases.all { it.closes == 1 })
    }

    private class InputControl(val initialize: suspend () -> Int) : ReceiverInputControl {
        var opens = 0
        var closes = 0
        override suspend fun open(peer: InetSocketAddress): Int { opens++; return initialize() }
        override fun invalidate() = Unit
        override fun close() { closes++ }
    }

    @Test fun inputPreparationTimeoutNeverBlocksMediaOrHeartbeat() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val input = InputControl { awaitCancellation() }
        val f = Fixture(this, backend, input = input)
        f.session.receive(XCastMessages.hello(1, "p", "P", media, extensions = setOf(ANDROID_SYSTEM_INPUT)))
        f.command("CONFIG", 2, config.json()); runCurrent()
        assertFalse(f.replies.last().body.containsKey("inputPort"))
        assertEquals(0, input.opens)
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        f.command("INPUT_OPEN", 4); runCurrent()
        f.command("PING", 5)
        assertEquals("PONG", f.replies.last().type)
        assertEquals(1, backend.leases.single().starts)
        assertEquals(0, backend.leases.single().closes)
        advanceTimeBy(5_001); runCurrent()
        assertEquals("INPUT_READY", f.replies.last().type)
        assertEquals(0, f.replies.last().body.int("inputPort", 0..65535))
        assertTrue(input.closes > 0)
        f.command("PING", 6)
        assertEquals("PONG", f.replies.last().type)
        f.command("STOP", 7)
        assertEquals(1, backend.leases.single().closes)
    }

    @Test fun inputFailureDoesNotRetireMediaAndOldSendersCannotOpenInput() = runTest {
        for (negotiated in listOf(false, true)) {
            val backend = Backend().apply { gate.complete(Unit) }
            val input = InputControl { throw java.io.IOException("keystore or listener failure") }
            val f = Fixture(this, backend, input = input)
            f.session.receive(XCastMessages.hello(1, "p", "P", media,
                extensions = if (negotiated) setOf(ANDROID_SYSTEM_INPUT) else setOf("remoteInputV1")))
            f.command("CONFIG", 2, config.json()); runCurrent()
            f.command("START", 3, buildJsonObject { put("generation", 1) })
            f.command("INPUT_OPEN", 4); runCurrent()
            assertEquals(if (negotiated) 1 else 0, input.opens)
            assertEquals(0, f.replies.last().body.int("inputPort", 0..65535))
            assertEquals(0, backend.leases.single().closes)
            f.command("STOP", 5)
            assertEquals(1, backend.leases.single().closes)
        }
    }

    @Test fun stoppingDuringInputPreparationCancelsOnlyOwnedResources() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        var cancelled = false
        val input = InputControl { try { awaitCancellation() } finally { cancelled = true } }
        val f = Fixture(this, backend, input = input)
        f.session.receive(XCastMessages.hello(1, "p", "P", media, extensions = setOf(ANDROID_SYSTEM_INPUT)))
        f.command("CONFIG", 2, config.json()); runCurrent()
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        f.command("INPUT_OPEN", 4); runCurrent()
        f.command("STOP", 5); runCurrent()
        assertTrue(cancelled)
        assertEquals(1, backend.leases.single().closes)
        assertEquals("STOPPED", f.replies.last().type)
    }

    @Test fun preparedHandshakeReplaysRequestsAndStopsIdempotently() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val f = Fixture(this, backend)
        f.hello()
        f.command("START", 2, buildJsonObject { put("generation", 1) })
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        val request = ControlMessage("CONFIG", 3, "s", config.json())
        f.session.receive(request)
        runCurrent()
        assertEquals(config, MediaReady.parse(f.replies.last().body, config).config)
        assertEquals(InetSocketAddress("127.0.0.1", 41000), backend.endpoint)
        f.command("PING", 4)
        f.session.receive(request)
        assertEquals("READY", f.replies.last().type)
        assertEquals(1, backend.count)
        f.command("START", 5, buildJsonObject { put("generation", 1) })
        assertEquals("STARTED", f.replies.last().type)
        assertEquals(1, backend.leases.single().starts)
        f.command("STOP", 6)
        f.command("STOP", 7)
        f.session.close()
        assertEquals("STOPPED", f.replies.last().type)
        assertEquals(1, backend.leases.single().closes)
    }

    @Test fun negotiatedTrackUpdatesKeepReservationSocketAndAudioAndReplayOnce() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val f = Fixture(this, backend)
        f.session.receive(XCastMessages.hello(1, "p", "P", media, performanceTiers = true, realtimeV2 = true,
            extensions = setOf("trackUpdates")))
        val initial = config.copy(audio = AudioConfig(9, 100, "EZA="), performanceTiers = true, realtimeV2 = true, trackUpdates = true)
        f.command("CONFIG", 2, initial.json()); runCurrent()
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        val next = initial.copy(generation = 2, video = initial.video.copy(ssrc = 11, bitrate = 2_000_000))
        val update = ControlMessage("UPDATE_TRACKS", 4, "s", next.json())
        f.session.receive(update); f.session.receive(update)
        assertEquals("TRACKS_READY", f.replies.last().type)
        assertEquals(next, MediaReady.parse(f.replies.last().body, next).config)
        assertEquals(1, backend.count)
        assertEquals(listOf(next), backend.leases.single().updates)
        assertEquals(0, backend.leases.single().closes)
        f.command("UPDATE_TRACKS", 5, next.copy(generation = 3, video = next.video.copy(bitrate = 1_000_000)).json())
        assertEquals("INVALID_MESSAGE", f.replies.last().body.string("code"))
        f.command("UPDATE_TRACKS", 6, next.copy(generation = 3, udpPort = 41001, audio = null).json())
        assertEquals("INVALID_MESSAGE", f.replies.last().body.string("code"))
        f.command("UPDATE_TRACKS", 7, next.copy(generation = 3, audio = null).json())
        assertEquals("TRACKS_READY", f.replies.last().type)
        assertEquals(1, backend.leases.single().starts)
        f.command("STOP", 8); f.session.close()
        assertEquals(1, backend.leases.single().closes)
    }

    @Test fun fecControlAcknowledgesAppliedStateWithoutReconfiguringAndRejectsOldGeneration() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val f = Fixture(this, backend)
        f.session.receive(XCastMessages.hello(1, "p", "P", media, adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true,
            extensions = backend.extensions))
        val selected = config.copy(adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true,
            congestionFeedback = true, shortFec = true, fecSsrc = 3, burstTolerance = true, fecControl = true)
        f.command("CONFIG", 2, selected.json()); runCurrent()
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        val state = FecState(1, 1, true)
        f.command("FEC_STATE", 4, state.json()); f.command("FEC_STATE", 4, state.json())
        assertEquals("FEC_READY", f.replies.last().type)
        assertEquals(listOf(state), backend.leases.single().fecStates)
        assertTrue(backend.leases.single().updates.isEmpty()); assertEquals(1, backend.count)
        f.command("FEC_STATE", 5, FecState(2, 1, false).json())
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        f.command("STOP", 6); f.session.close()
        val old = Fixture(this, backend)
        old.hello(); old.command("CONFIG", 2, selected.json())
        assertEquals("NOT_READY", old.replies.last().body.string("code")); old.session.close()
    }

    @Test fun transportBudgetRequiresOptInAndGenerationAndReplaysWithoutTrackReset() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val f = Fixture(this, backend)
        f.session.receive(XCastMessages.hello(1, "p", "P", media, adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true,
            extensions = backend.extensions))
        val selected = config.copy(adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true, trackUpdates = true,
            congestionFeedback = true, burstTolerance = true, adaptiveTransport = true)
        f.command("CONFIG", 2, selected.json()); runCurrent()
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        val budget = TransportBudgetRequest(1, 1, TransportBudget.WEAK)
        f.command("TRANSPORT_BUDGET", 4, budget.json()); f.command("TRANSPORT_BUDGET", 4, budget.json())
        assertEquals("TRANSPORT_READY", f.replies.last().type)
        assertEquals(listOf(budget), backend.leases.single().budgets)
        assertTrue(backend.leases.single().updates.isEmpty())
        f.command("TRANSPORT_BUDGET", 5, budget.copy(generation = 2).json())
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        f.command("STOP", 6); f.session.close()
        val old = Fixture(this, backend)
        old.hello(); old.command("CONFIG", 2, selected.json())
        assertEquals("NOT_READY", old.replies.last().body.string("code")); old.session.close()
    }

    @Test fun adaptiveFeedbackRequiresBothHelloCapabilityAndExplicitConfigOptIn() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val old = Fixture(this, backend)
        old.hello()
        old.command("CONFIG", 2, config.copy(adaptiveBitrate = true).json())
        assertEquals("NOT_READY", old.replies.last().body.string("code"))
        old.command("CONFIG", 3, config.json()); runCurrent()
        assertFalse(MediaReady.parse(old.replies.last().body, config).config.adaptiveBitrate)
        old.session.close()
        val current = Fixture(this, backend)
        current.session.receive(XCastMessages.hello(1, "p", "P", media, adaptiveBitrate = true))
        assertTrue("adaptiveBitrate" in XCastMessages.receiver(current.replies.last(), 1).features)
        val selected = config.copy(adaptiveBitrate = true)
        current.command("CONFIG", 2, selected.json()); runCurrent()
        assertTrue(MediaReady.parse(current.replies.last().body, selected).config.adaptiveBitrate)
        current.session.close()
    }

    @Test fun preparingAcceptsHeartbeatAndIndependentSessionWithoutDuplicateAllocation() = runTest {
        val backend = Backend()
        val f = Fixture(this, backend)
        f.hello()
        f.command("CONFIG", 2, config.json())
        runCurrent()
        f.command("CONFIG", 2, config.json())
        f.command("PING", 3)
        assertEquals("PONG", f.replies.last().type)
        assertEquals(1, backend.count)
        val second = Fixture(this, backend, sessionId = "other")
        second.hello()
        assertFalse(second.replies.last().body.boolean("busy"))
        second.command("CONFIG", 2, config.json())
        runCurrent()
        assertEquals(2, backend.count)
        f.command("STOP", 4)
        runCurrent()
        assertTrue(backend.leases.isEmpty())
        assertFalse(f.replies.any { it.type == "READY" })
        backend.gate.complete(Unit)
        runCurrent()
        assertEquals("READY", second.replies.last().type)
        second.session.close()
        f.session.close()
    }

    @Test fun performanceTiersRequireBilateralConsentAndLeaveLegacyHandshakeUsable() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val old = Fixture(this, backend)
        old.hello()
        old.command("CONFIG", 2, config.copy(performanceTiers = true).json())
        assertEquals("NOT_READY", old.replies.last().body.string("code"))
        old.session.close()
        val current = Fixture(this, backend)
        current.session.receive(XCastMessages.hello(1, "p", "P", media, performanceTiers = true))
        val selected = config.copy(performanceTiers = true)
        current.command("CONFIG", 2, selected.json()); runCurrent()
        assertEquals(selected, MediaReady.parse(current.replies.last().body, selected).config)
        current.session.close()
        assertTrue(backend.leases.all { it.closes == 1 })
    }

    @Test fun timeoutAndCapacityFailureRetirePreparationAndAllowRetry() = runTest {
        val backend = Backend()
        val f = Fixture(this, backend)
        f.hello()
        f.command("CONFIG", 2, config.json())
        advanceTimeBy(15_001)
        assertEquals("TIMEOUT", f.replies.last().body.string("code"))
        backend.failure = "RESOURCE_EXHAUSTED"
        backend.gate.complete(Unit)
        f.command("CONFIG", 3, config.json())
        runCurrent()
        assertEquals("RESOURCE_EXHAUSTED", f.replies.last().body.string("code"))
        f.session.close()
    }

    @Test fun stopBeforePreparationWorkerRunsDoesNotPublishOrLeakMedia() = runTest {
        val backend = Backend()
        val f = Fixture(this, backend)
        f.hello()
        f.command("CONFIG", 2, config.json())
        f.command("STOP", 3)
        runCurrent()
        assertTrue(backend.leases.isEmpty())
        assertFalse(f.replies.any { it.type == "READY" })
        f.session.close()
    }

    @Test fun previousWorkerCannotRetireNextPreparation() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val holdReady = CompletableDeferred<Unit>()
        val nextPreparation = CompletableDeferred<Unit>()
        var count = 0
        val controlled = object : ReceiverMediaBackend {
            override val videoMirror = true
            override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia {
                if (++count == 2) withContext(NonCancellable) { nextPreparation.await() }
                return backend.prepare(config, peer)
            }
        }
        val session = ReceiverNegotiation(this, "tv", "TV", "s", media,
            InetSocketAddress("127.0.0.1", 10000), controlled, send = {
                if (it.type == "READY" && it.id == 2L) holdReady.await()
            })
        session.receive(XCastMessages.hello(1, "p", "P", media))
        session.receive(ControlMessage("CONFIG", 2, "s", config.json()))
        runCurrent()
        val second = launch { session.receive(ControlMessage("CONFIG", 3, "s",
            config.copy(generation = 2, video = config.video.copy(ssrc = 3)).json())) }
        runCurrent() // enqueue next CONFIG behind the first READY write
        holdReady.complete(Unit)
        runCurrent()
        assertEquals(2, count)
        session.receive(ControlMessage("STOP", 4, "s"))
        nextPreparation.complete(Unit)
        runCurrent()
        assertTrue(backend.leases.all { it.closes == 1 })
        second.join()
        session.close()
    }

    @Test fun latePreparationAfterStopIsRetiredWithoutPublishingReady() = runTest {
        val backend = Backend().apply { ignoreCancellation = true }
        val f = Fixture(this, backend)
        f.hello()
        f.command("CONFIG", 2, config.json())
        runCurrent()
        f.command("STOP", 3)
        backend.gate.complete(Unit)
        runCurrent()
        assertEquals(1, backend.leases.single().closes)
        assertFalse(f.replies.any { it.type == "READY" })
        f.session.close()
    }

    @Test fun reconfigurationRequiresNewGenerationAndSsrcAndRetiresOldLease() = runTest {
        val backend = Backend().apply { gate.complete(Unit) }
        val f = Fixture(this, backend)
        f.hello(); f.command("CONFIG", 2, config.json()); runCurrent()
        f.command("CONFIG", 3, config.copy(generation = 2).json())
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        val next = config.copy(generation = 2, video = config.video.copy(ssrc = 3))
        f.command("CONFIG", 4, next.json()); runCurrent()
        assertEquals("READY", f.replies.last().type)
        assertEquals(1, backend.leases.first().closes)
        f.command("START", 5, buildJsonObject { put("generation", 1) })
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        f.session.close()
        assertTrue(backend.leases.all { it.closes == 1 })
    }

    @Test fun productionReportsCandidatesButNeverReturnsReadyOrStarted() = runTest {
        val f = Fixture(this, ReceiverMediaBackend.Unavailable)
        f.hello()
        val hello = XCastMessages.receiver(f.replies.single(), 1)
        assertTrue("negotiation" in hello.features)
        assertFalse(hello.videoMirror)
        assertEquals(media, hello.media)
        f.command("CONFIG", 2, config.json())
        assertEquals("NOT_READY", f.replies.last().body.string("code"))
        f.command("START", 3, buildJsonObject { put("generation", 1) })
        assertEquals("NOT_READY", f.replies.last().body.string("code"))
        f.command("STOP", 4)
        assertEquals("STOPPED", f.replies.last().type)
        f.session.close()
    }

    @Test fun badVersionIdentityOrderAndUnsupportedMediaNeverReserveResources() = runTest {
        val backend = Backend()
        val f = Fixture(this, backend)
        f.session.receive(XCastMessages.hello(1, "p", "P").copy(version = 2))
        assertEquals("UNSUPPORTED_VERSION", f.replies.last().body.string("code"))
        f.hello()
        f.session.receive(ControlMessage("CONFIG", 2, "old", config.json()))
        assertEquals("INVALID_STATE", f.replies.last().body.string("code"))
        f.command("PING", 2)
        assertEquals("INVALID_MESSAGE", f.replies.last().body.string("code"))
        f.command("CONFIG", 3, config.copy(video = config.video.copy(fps = 15)).json())
        assertEquals("UNSUPPORTED_MEDIA", f.replies.last().body.string("code"))
        assertEquals(0, backend.count)
        f.session.close()
    }
}
