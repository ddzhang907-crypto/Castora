package app.castora.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UrlSessionsTest {
    private class Output : UrlPlayback {
        override var activeId: SessionId? = null
        override val clock = MutableStateFlow(MediaClock())
        var closes = 0
        var lastPosition: Long? = null
        override fun accepts(uri: String) = uri.startsWith("https://")
        override suspend fun open(id: SessionId, media: UrlMedia): Boolean {
            check(activeId == null)
            activeId = id
            clock.value = MediaClock(MediaPhase.Stopped, 12000, 0, seekable = true)
            return true
        }
        override suspend fun control(id: SessionId, command: SessionCommand, positionMs: Long?): Boolean {
            check(id == activeId)
            if (command == SessionCommand.Seek) lastPosition = positionMs
            return true
        }
        override suspend fun level(id: SessionId?, volume: Int?, muted: Boolean?): Boolean {
            if (activeId != id) return false
            clock.value = clock.value.copy(volume = volume ?: 100)
            return true
        }
        override suspend fun close(id: SessionId) {
            if (id == activeId) { closes++; activeId = null; clock.value = MediaClock() }
        }
    }
    @Test fun sharedPlayerHidesTheOtherProtocolsClockAndControls() = runTest {
        withReceiver(limit = 1) {
            val player = Output()
            val a = UrlSessions(airplay.input, player, "url")
            val d = UrlSessions(dlna.input, player, "transport")
            val media = UrlMedia("https://example.org/video", "video/mp4", "", "", ContentKind.Video)
            assertEquals(MediaAdmission.Open, a.load(media))
            val airId = player.activeId
            assertEquals(MediaPhase.Stopped, a.clock.phase)
            assertEquals(MediaPhase.Empty, d.clock.phase)
            assertEquals(MediaAdmission.Busy, d.load(media) { fail("A busy URL must not displace playback") })
            assertFalse(d.level(12, null))
            assertEquals(ControlResult.NoSession, d.control(SessionCommand.Pause))
            assertEquals(MediaAdmission.Unavailable, a.load(media.copy(uri="file:///local")) {
                fail("An invalid URL must not displace playback")
            })
            assertEquals(airId, player.activeId)
            assertEquals(ControlResult.Accepted, a.control(SessionCommand.Seek,2500))
            assertEquals(2500L, player.lastPosition)
            a.end()
            assertEquals(MediaAdmission.Open, d.load(media))
            assertNotEquals(airId, player.activeId)
            a.end()
            assertNotNull(player.activeId)
            player.clock.value = MediaClock(MediaPhase.Ended)
            runCurrent()
            advanceTimeBy(90001)
            runCurrent()
            assertNull(player.activeId)
            assertEquals(2, player.closes)
        }
    }
    @Test fun failedHandoffReleasesTheSlotAndAnAdmittedVideoCanRetry() = runTest {
        withReceiver(limit = 1) {
            val player = Output()
            val sessions = UrlSessions(airplay.input, player, "url")
            val media = UrlMedia("https://example.org/clip.mp4", "video/mp4", "", "", ContentKind.Video)
            val failed = runCatching { sessions.load(media) { error("Renderer unavailable") } }
            assertTrue(failed.exceptionOrNull() is IllegalStateException)
            assertNull(player.activeId)
            var handoffs = 0
            assertEquals(MediaAdmission.Open, sessions.load(media) { handoffs++; assertNull(player.activeId) })
            assertEquals(1, handoffs)
            assertNotNull(player.activeId)
        }
    }
    @Test fun aDisabledOrRebindingListenerDoesNotInvalidateItsSibling() = runTest {
        val dlna = TestAdapter(CastProtocol.Dlna)
        val air = TestAdapter(CastProtocol.AirPlay)
        val receiver = Receiver(listOf(dlna,air),dispatcher=StandardTestDispatcher(testScheduler))
        try {
            assertTrue(receiver.start(setOf(CastProtocol.Dlna)))
            runCurrent()
            assertEquals(0,air.starts)
            assertEquals(ListenerState.Stopped, receiver.state.value.protocols[CastProtocol.AirPlay])
            receiver.stop()
            assertTrue(receiver.start())
            runCurrent()
            dlna.input.interrupted()
            assertEquals(ListenerState.Starting, receiver.state.value.protocols[CastProtocol.Dlna])
            assertEquals(ListenerState.Listening, receiver.state.value.protocols[CastProtocol.AirPlay])
            assertEquals(Admission.Denied.NotListening, dlna.input.admit(offer(),TestSession()))
            dlna.input.ready()
            assertEquals(ListenerState.Listening,receiver.state.value.protocols[CastProtocol.Dlna])
        } finally {receiver.stop()}
    }
}
