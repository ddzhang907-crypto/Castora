package app.castora.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertTrue

internal class TestAdapter(override val protocol: CastProtocol, val autoReady: Boolean = true) : ProtocolAdapter {
    lateinit var input: ReceiverInput
    val listenerEnd = CompletableDeferred<Unit>()
    var starts = 0
    var exits = 0

    override suspend fun listen(input: ReceiverInput) {
        this.input = input
        starts++
        try {
            if (autoReady) input.ready()
            listenerEnd.await()
        } finally {
            exits++
        }
    }
}

internal class TestSession : ProtocolSession {
    lateinit var events: SessionEvents
    val started = CompletableDeferred<Unit>()
    val peerEnd = CompletableDeferred<Unit>()
    val commands = CopyOnWriteArrayList<SessionCommand>()
    var lastPosition: Long? = null
    val closes = AtomicInteger()
    var starts = 0
    var running = false
    var controlling = false
    var releasedDuringWork = false
    var onClose: suspend () -> Unit = {}
    var onControl: suspend () -> Boolean = { true }

    override suspend fun run(events: SessionEvents) {
        this.events = events
        starts++
        running = true
        started.complete(Unit)
        try { peerEnd.await() } finally { running = false }
    }

    override suspend fun control(command: SessionCommand, positionMs: Long?): Boolean {
        controlling = true
        commands.add(command)
        lastPosition = positionMs
        return try { onControl() } finally { controlling = false }
    }

    override suspend fun close() {
        closes.incrementAndGet()
        releasedDuringWork = running || controlling
        onClose()
    }

    fun connected() = assertTrue(events.report(1, SessionEvent.Connected))
}

internal fun offer(key: String = "transport-0") =
    SessionOffer(key, ContentKind.Video, true, setOf(SessionCommand.Pause, SessionCommand.Resume))

internal class Fixture(dispatcher: CoroutineDispatcher, limit: Int) {
    val dlna = TestAdapter(CastProtocol.Dlna)
    val airplay = TestAdapter(CastProtocol.AirPlay)
    val receiver = Receiver(listOf(dlna, airplay), limit, dispatcher)
    val state get() = receiver.state.value

    fun admit(transport: TestSession, adapter: TestAdapter = dlna, request: SessionOffer = offer()): SessionId =
        (adapter.input.admit(request, transport) as Admission.Accepted).id
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.withReceiver(limit: Int = 2, test: suspend Fixture.() -> Unit) {
    val fixture = Fixture(StandardTestDispatcher(testScheduler), limit)
    try {
        assertTrue(fixture.receiver.start())
        runCurrent()
        fixture.test()
    } finally {
        fixture.receiver.stop()
    }
}
