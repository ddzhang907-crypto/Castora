package app.castora.core

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverConcurrencyTest {
    @Test fun competingAdmissionsHaveUniqueIdsAndNeverExceedTheLimit() = runBlocking {
        withConcurrentReceiver {
            val contenders = List(16) { TestSession() }
            val results = race(contenders.mapIndexed { i, transport ->
                suspend { dlna.input.admit(offer("request-$i"), transport) }
            })
            val admitted = results.filterIsInstance<Admission.Accepted>()
            assertEquals(2, admitted.size)
            assertEquals(2, admitted.map { it.id }.distinct().size)
            assertEquals(14, results.count { it == Admission.Denied.AtCapacity })
            assertEquals(admitted.map { it.id }.toSet(), state.sessions.map { it.id }.toSet())
            receiver.stop()
            results.forEachIndexed { i, admission ->
                assertEquals(if (admission is Admission.Accepted) 1 else 0, contenders[i].closes.get())
            }
        }
    }

    @Test fun parallelStopEndAndAdmissionHaveExactlyOneOwnerForEveryResource() = runBlocking {
        withConcurrentReceiver {
            val session = TestSession()
            val incoming = TestSession()
            val id = admit(session)
            session.started.await()
            session.connected()
            val results = race<Admission?>(listOf(
                { receiver.end(id); null },
                { receiver.stop(); null },
                { airplay.input.admit(offer(), incoming) },
            ))
            val admission = results.last()
            assertTrue(admission is Admission.Accepted || admission == Admission.Denied.NotListening)
            assertEquals(if (admission is Admission.Accepted) 1 else 0, incoming.closes.get())
            assertEquals(1, session.closes.get())
            assertEquals(ReceiverPhase.Stopped, state.phase)
            assertTrue(state.sessions.isEmpty())
            assertNull(state.mainAudio)
            assertFalse(session.events.report(2, SessionEvent.Connected))
        }
    }

    @Test fun closingBeforeTheWorkerRunsStillReleasesTheTransferredResource() = runTest {
        withReceiver(limit = 1) {
            val transport = TestSession()
            val id = admit(transport)
            val end = launch(start = CoroutineStart.UNDISPATCHED) { receiver.end(id) }
            assertEquals(SessionPhase.Closing, state.sessions.single().phase)
            assertEquals(Admission.Denied.AtCapacity, dlna.input.admit(offer("different"), TestSession()))
            end.join()
            receiver.end(id)
            assertEquals(0, transport.starts)
            assertEquals(1, transport.closes.get())
            assertEquals(SessionEnd(id, EndReason.LocalEnded, ReleaseResult.Released), state.lastEnded)
            assertEquals(1, state.availableSlots)
        }
    }

    @Test fun stopClosesBothInParallelAndSurvivesCancellationOfItsFirstCaller() = runTest {
        withReceiver {
            val gate = CompletableDeferred<Unit>()
            val first = TestSession().apply { onClose = { gate.await() } }
            val second = TestSession().apply { onClose = { gate.await() } }
            val a = dlna.input.admit(offer(), first) as Admission.Accepted
            val b = airplay.input.admit(offer(), second) as Admission.Accepted
            val abandoned = launch { a.awaitEnd() }
            runCurrent()
            first.connected()
            second.connected()
            val caller = launch { receiver.stop() }
            runCurrent()
            assertEquals(ReceiverPhase.Stopping, state.phase)
            assertTrue(state.sessions.all { it.phase == SessionPhase.Closing })
            assertNull(state.mainAudio)
            assertEquals(1, first.closes.get())
            assertEquals(1, second.closes.get())
            assertFalse(receiver.start())
            assertEquals(Admission.Denied.NotListening, dlna.input.admit(offer("late"), TestSession()))
            caller.cancelAndJoin()
            abandoned.cancelAndJoin()
            val joiner = launch { receiver.stop() }
            runCurrent()
            assertFalse(joiner.isCompleted)
            gate.complete(Unit)
            joiner.join()
            assertEquals(ReceiverPhase.Stopped, state.phase)
            assertTrue(state.sessions.isEmpty())
            assertEquals(EndReason.ReceiverStopped, state.lastEnded?.reason)
            assertEquals(1, dlna.exits)
            assertEquals(1, airplay.exits)
            assertEquals(SessionEnd(a.id, EndReason.ReceiverStopped, ReleaseResult.Released), a.awaitEnd())
            assertEquals(SessionEnd(b.id, EndReason.ReceiverStopped, ReleaseResult.Released), b.awaitEnd())
            assertFalse(first.releasedDuringWork || second.releasedDuringWork)
            assertTrue(receiver.start())
        }
    }

    @Test fun aBusySessionDoesNotBlockAnotherAndCloseCancelsItsInFlightControl() = runTest {
        withReceiver {
            val slow = TestSession().apply { onControl = { awaitCancellation() } }
            val other = TestSession()
            val slowId = admit(slow)
            val otherId = admit(other, airplay)
            runCurrent()
            slow.connected()
            other.connected()
            val pending = async { receiver.control(slowId, SessionCommand.Pause) }
            runCurrent()
            assertTrue(slow.controlling)
            assertEquals(ControlResult.Busy, receiver.control(slowId, SessionCommand.Resume))
            assertEquals(ControlResult.Accepted, receiver.control(otherId, SessionCommand.Pause))
            receiver.end(slowId)
            assertEquals(ControlResult.NotActive, pending.await())
            assertEquals(listOf(SessionCommand.Pause), slow.commands)
            assertFalse(slow.releasedDuringWork)
            assertTrue(other.running)
        }
    }

    @Test fun cancelledTimedOutAndFailedCommandsFreeTheGateWithoutInventingPlayback() = runTest {
        withReceiver {
            val session = TestSession().apply { onControl = { awaitCancellation() } }
            val id = admit(session)
            runCurrent()
            session.connected()
            val cancelled = launch { receiver.control(id, SessionCommand.Pause) }
            runCurrent()
            assertTrue(session.controlling)
            cancelled.cancelAndJoin()
            runCurrent()
            assertFalse(session.controlling)
            val start = currentTime
            assertEquals(ControlResult.TimedOut, receiver.control(id, SessionCommand.Pause))
            assertEquals(Receiver.IO_TIMEOUT_MS, currentTime - start)
            session.onControl = { error("test protocol refusal") }
            assertEquals(ControlResult.Failed, receiver.control(id, SessionCommand.Pause))
            session.onControl = { true }
            assertEquals(ControlResult.Accepted, receiver.control(id, SessionCommand.Resume))
            assertNull(state.sessions.single().playback)
            assertEquals(SessionPhase.Active, state.sessions.single().phase)
        }
    }

    private suspend fun withConcurrentReceiver(test: suspend Fixture.() -> Unit) {
        val fixture = Fixture(Dispatchers.Default, 2)
        try {
            fixture.receiver.start()
            fixture.receiver.state.first { state -> state.protocols.values.count { it == ListenerState.Listening } == 2 }
            fixture.test()
        } finally {
            fixture.receiver.stop()
        }
    }

    // All contenders reach the same gate on real dispatcher threads; assertions allow either legal ordering.
    private suspend fun <T> race(actions: List<suspend () -> T>): List<T> = coroutineScope {
        val ready = Channel<Unit>(actions.size)
        val go = CompletableDeferred<Unit>()
        val jobs = actions.map { action ->
            async(Dispatchers.Default) {
                ready.send(Unit)
                go.await()
                action()
            }
        }
        repeat(actions.size) { ready.receive() }
        go.complete(Unit)
        jobs.awaitAll()
    }
}
