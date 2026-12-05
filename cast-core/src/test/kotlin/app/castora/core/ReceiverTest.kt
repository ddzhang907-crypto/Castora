package app.castora.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReceiverTest {
    @Test fun slowWirelessHandshakeKeepsItsSlotUntilTheProtocolBudgetExpires() = runTest {
        withReceiver {
            val slow = admit(TestSession(), request = offer().copy(connectTimeoutMs = 180_000))
            advanceTimeBy(Receiver.CONNECT_TIMEOUT_MS + 1)
            runCurrent()
            assertEquals(SessionPhase.Connecting, state.sessions.single { it.id == slow }.phase)
            advanceTimeBy(180_000 - Receiver.CONNECT_TIMEOUT_MS)
            runCurrent()
            assertEquals(EndReason.ConnectionTimedOut, state.lastEnded?.reason)
        }
    }
    @Test fun remoteControlsFollowTheActiveSessionsLatestCapabilityReport() = runTest {
        withReceiver {
            val music = TestSession()
            val admission = dlna.input.admit(offer().copy(commands = emptySet()), music) as Admission.Accepted
            runCurrent()
            music.connected()
            assertEquals(ControlResult.Unsupported, admission.control(SessionCommand.Pause))
            val capabilities = mutableSetOf(SessionCommand.Pause)
            assertTrue(music.events.report(2, SessionEvent.Controls(capabilities)))
            capabilities.clear()
            assertEquals(ControlResult.Accepted, admission.control(SessionCommand.Pause))
            assertTrue(music.events.report(3, SessionEvent.Controls(emptySet())))
            assertFalse(music.events.report(2, SessionEvent.Controls(setOf(SessionCommand.Pause))))
            assertEquals(ControlResult.Unsupported, admission.control(SessionCommand.Pause))
            assertEquals(listOf(SessionCommand.Pause), music.commands)
        }
    }
    @Test fun seekRoutesOnlyValidPositionsToTheOwningSession() = runTest {
        withReceiver {
            val video = TestSession()
            val admission = dlna.input.admit(offer().copy(commands = setOf(SessionCommand.Seek)), video) as Admission.Accepted
            runCurrent()
            video.connected()
            assertEquals(ControlResult.Rejected, admission.control(SessionCommand.Seek))
            assertEquals(ControlResult.Rejected, admission.control(SessionCommand.Seek, -1))
            assertEquals(ControlResult.Rejected, admission.control(SessionCommand.Pause, 5))
            assertEquals(ControlResult.Accepted, admission.control(SessionCommand.Seek, 3750))
            assertEquals(3750L, video.lastPosition)
            admission.end()
            assertEquals(ControlResult.NoSession, admission.control(SessionCommand.Seek, 0))
            assertEquals(listOf(SessionCommand.Seek), video.commands)
        }
    }
    @Test fun invalidLimitsAndAmbiguousProtocolOwnershipAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { Receiver(sessionLimit = 0) }
        val first = TestAdapter(CastProtocol.Dlna)
        val second = TestAdapter(CastProtocol.Dlna)
        assertThrows(IllegalArgumentException::class.java) { Receiver(listOf(first, second)) }
    }

    @Test fun emptyInstallationCannotAdvertiseOrAcquireSlots() = runTest {
        val receiver = Receiver()
        assertFalse(receiver.start())
        receiver.stop()
        assertEquals(ReceiverPhase.Stopped, receiver.state.value.phase)
        assertEquals(Reception.Unavailable, receiver.state.value.reception)
        assertEquals(0, receiver.state.value.availableSlots)
    }

    @Test fun readinessIsExplicitAndOldListenersCannotReopenAfterRestart() = runTest {
        val adapter = TestAdapter(CastProtocol.Dlna, autoReady = false)
        val receiver = Receiver(listOf(adapter), dispatcher = StandardTestDispatcher(testScheduler))
        assertTrue(receiver.start())
        assertTrue(receiver.start())
        runCurrent()
        val old = adapter.input
        assertEquals(1, adapter.starts)
        assertEquals(ListenerState.Starting, receiver.state.value.protocols[CastProtocol.Dlna])
        assertEquals(Reception.Inactive, receiver.state.value.reception)
        assertEquals(Admission.Denied.NotListening, old.admit(offer(), TestSession()))
        old.ready()
        old.ready()
        assertEquals(Reception.Ready, receiver.state.value.reception)
        receiver.stop()
        receiver.stop()
        assertEquals(1, adapter.exits)
        assertTrue(receiver.start())
        runCurrent()
        old.ready()
        assertEquals(0, receiver.state.value.availableSlots)
        adapter.input.ready()
        assertEquals(Admission.Denied.NotListening, old.admit(offer(), TestSession()))
        assertEquals(1, receiver.state.value.availableSlots)
        receiver.stop()
        assertEquals(2, adapter.exits)
    }

    @Test fun protocolKeysAreScopedAndCommandsReachOnlyTheirActiveCapableTransport() = runTest {
        withReceiver {
            val video = TestSession()
            val mirror = TestSession()
            val id = admit(video)
            val mirrorId = admit(mirror, airplay, offer().copy(content = ContentKind.Mirroring,
                commands = setOf(SessionCommand.Resume)))
            assertNotEquals(id, mirrorId)
            assertEquals(listOf(CastProtocol.Dlna, CastProtocol.AirPlay), state.sessions.map { it.protocol })
            assertEquals(Reception.Connecting, state.reception)
            assertEquals(ControlResult.NotActive, receiver.control(id, SessionCommand.Pause))
            runCurrent()
            video.connected()
            mirror.connected()
            assertEquals(ControlResult.Unsupported, receiver.control(mirrorId, SessionCommand.Pause))
            assertEquals(ControlResult.Accepted, receiver.control(id, SessionCommand.Pause))
            assertNull(state.sessions.single { it.id == id }.playback)
            assertTrue(video.events.report(2, SessionEvent.Playback(PlaybackState.Paused)))
            mirror.onControl = { false }
            assertEquals(ControlResult.Rejected, receiver.control(mirrorId, SessionCommand.Resume))
            assertEquals(listOf(SessionCommand.Pause), video.commands)
            assertEquals(listOf(SessionCommand.Resume), mirror.commands)
            assertEquals(PlaybackState.Paused, state.sessions.single { it.id == id }.playback)
            receiver.end(id)
            assertEquals(ControlResult.NoSession, receiver.control(id, SessionCommand.Resume))
            assertEquals(listOf(mirrorId), state.sessions.map { it.id })
            assertEquals(Reception.Active, state.reception)
        }
    }

    @Test fun duplicateStaleAndIllegalEventsCannotRollBackOrResurrectASession() = runTest {
        withReceiver {
            val first = TestSession()
            val id = admit(first)
            val duplicate = TestSession()
            assertEquals(Admission.Denied.Duplicate, dlna.input.admit(offer(), duplicate))
            assertEquals(0, duplicate.starts)
            assertEquals(0, duplicate.closes.get())
            runCurrent()
            val events = first.events
            assertFalse(events.report(0, SessionEvent.Connected))
            assertFalse(events.report(2, SessionEvent.Playback(PlaybackState.Playing)))
            assertFalse(events.report(1, SessionEvent.Connected))
            assertTrue(events.report(3, SessionEvent.Connected))
            assertFalse(events.report(4, SessionEvent.Connected))
            assertTrue(events.report(6, SessionEvent.Playback(PlaybackState.Paused)))
            assertFalse(events.report(6, SessionEvent.Playback(PlaybackState.Playing)))
            assertFalse(events.report(5, SessionEvent.Playback(PlaybackState.Playing)))
            assertEquals(PlaybackState.Paused, state.sessions.single().playback)
            receiver.end(id)
            receiver.end(id)
            val secondId = admit(TestSession())
            assertNotEquals(id, secondId)
            assertFalse(events.report(7, SessionEvent.Connected))
            assertEquals(SessionPhase.Connecting, state.sessions.single().phase)
            assertEquals(1, first.closes.get())
        }
    }

    @Test fun losingAListenerClosesAdmissionsAndPreservesExistingTransports() = runTest {
        withReceiver {
            val first = TestSession()
            val second = TestSession()
            val firstId = admit(first)
            val secondId = admit(second, airplay)
            runCurrent()
            first.connected()
            second.connected()
            dlna.listenerEnd.completeExceptionally(IllegalStateException("test listener lost"))
            runCurrent()
            dlna.input.ready()
            assertEquals(ListenerState.Failed, state.protocols[CastProtocol.Dlna])
            assertEquals(ListenerState.Listening, state.protocols[CastProtocol.AirPlay])
            assertEquals(Admission.Denied.NotListening, dlna.input.admit(offer("new"), TestSession()))
            assertEquals(ControlResult.Accepted, receiver.control(firstId, SessionCommand.Resume))
            first.peerEnd.completeExceptionally(IllegalStateException("test transport failed"))
            runCurrent()
            assertEquals(SessionEnd(firstId, EndReason.TransportFailed, ReleaseResult.Released), state.lastEnded)
            assertEquals(listOf(secondId), state.sessions.map { it.id })
            assertEquals(secondId, state.mainAudio)
            assertEquals(0, second.closes.get())
            assertEquals(ControlResult.Accepted, receiver.control(secondId, SessionCommand.Pause))
            second.peerEnd.complete(Unit)
            runCurrent()
            assertEquals(SessionEnd(secondId, EndReason.RemoteEnded, ReleaseResult.Released), state.lastEnded)
            assertEquals(Reception.Ready, state.reception)
        }
    }

    @Test fun mainAudioFollowsUserChoiceThenTheOldestRemainingActiveAudioSession() = runTest {
        withReceiver(limit = 3) {
            val photo = TestSession()
            val first = TestSession()
            val second = TestSession()
            val photoId = admit(photo, request = SessionOffer("photo", ContentKind.Image, false))
            val firstId = admit(first, request = offer("one"))
            val secondId = admit(second, request = offer("two"))
            runCurrent()
            photo.connected()
            assertNull(state.mainAudio)
            assertFalse(receiver.selectMainAudio(photoId))
            assertFalse(receiver.selectMainAudio(secondId))
            first.connected()
            second.connected()
            assertEquals(firstId, state.mainAudio)
            assertTrue(receiver.selectMainAudio(secondId))
            assertFalse(receiver.selectMainAudio(photoId))
            assertEquals(secondId, state.mainAudio)
            receiver.end(secondId)
            assertEquals(firstId, state.mainAudio)
            receiver.end(firstId)
            assertNull(state.mainAudio)
            assertEquals(photoId, state.sessions.single().id)
        }
    }

    @Test fun connectionAndCleanupDeadlinesExposeFailureAndProtectOtherSlots() = runTest {
        withReceiver {
            val stalled = TestSession().apply { onClose = { awaitCancellation() } }
            val healthy = TestSession()
            val stalledId = admit(stalled)
            val healthyId = admit(healthy, airplay)
            runCurrent()
            healthy.connected()
            advanceTimeBy(Receiver.CONNECT_TIMEOUT_MS)
            runCurrent()
            assertEquals(SessionPhase.Closing, state.sessions.single { it.id == stalledId }.phase)
            assertEquals(Admission.Denied.AtCapacity, dlna.input.admit(offer("next"), TestSession()))
            advanceTimeBy(Receiver.IO_TIMEOUT_MS)
            runCurrent()
            assertEquals(SessionEnd(stalledId, EndReason.ConnectionTimedOut, ReleaseResult.TimedOut), state.lastEnded)
            assertEquals(1, stalled.closes.get())
            assertEquals(0, state.availableSlots)
            assertEquals(Admission.Denied.AtCapacity, dlna.input.admit(offer("next"), TestSession()))
            assertEquals(ControlResult.Accepted, receiver.control(healthyId, SessionCommand.Pause))
            healthy.onClose = { error("test release failure") }
            receiver.end(healthyId)
            assertEquals(ReleaseResult.Failed, state.lastEnded?.release)
            assertTrue(state.sessions.isEmpty())
            assertEquals(Reception.Inactive, state.reception)
        }
    }

    @Test fun admittedOfferAndPreviouslyPublishedStateDoNotChangeBehindCollectors() = runTest {
        withReceiver {
            val capabilities = mutableSetOf(SessionCommand.Pause)
            val video = TestSession()
            admit(video, request = offer().copy(commands = capabilities))
            val before = state
            capabilities.clear()
            runCurrent()
            video.connected()
            assertEquals(setOf(SessionCommand.Pause), state.sessions.single().commands)
            assertEquals(SessionPhase.Connecting, before.sessions.single().phase)
            assertNull(before.mainAudio)
            assertEquals(SessionPhase.Active, state.sessions.single().phase)
        }
    }
}
