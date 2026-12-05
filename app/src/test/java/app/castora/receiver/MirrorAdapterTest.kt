package app.castora.receiver

import app.castora.core.CastProtocol
import app.castora.core.Receiver
import app.castora.core.PlaybackState as CorePlayback
import com.echo.xcast.api.*
import com.echo.xcast.ui.api.SessionSurfaceFactory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MirrorAdapterTest {
    private class Wire : ProtocolAdapter {
        override val id = ProtocolId("xcast")
        override val receiverState = MutableStateFlow(ReceiverState.STOPPED)
        lateinit var sink: CommandSink
        val disconnected = mutableListOf<SourceId>()
        override suspend fun start(sink: CommandSink) { this.sink = sink; receiverState.value = ReceiverState.LISTENING }
        override suspend fun stop() { receiverState.value = ReceiverState.STOPPED }
        override fun publish(snapshot: CastSnapshot) = Unit
        override suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) { disconnected += target.owner.source }
    }

    private class Output(val events: PlaybackEventSink) : RenderSession {
        var closes = 0
        var muted: Boolean? = null
        override val capabilities = RenderCapabilities.LIVE
        override val timeline = null
        override val audio = object : AudioControl {
            override fun setVolume(level: Int, muted: Boolean) { this@Output.muted = muted }
        }
        override fun load(media: MediaItem, version: Long) = Unit
        override fun stop(version: Long) = Unit
        override fun close() { closes++ }
    }

    @Test fun admissionFramesVolumeAndTeardownBelongToTheirOwnSource() = runTest {
        val wire = Wire()
        val outputs = mutableListOf<Output>()
        val factory = object : RenderFactory {
            override fun capabilities(media: MediaItem) = RenderCapabilities.LIVE
            override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink) =
                Output(events).also(outputs::add)
        }
        val main = StandardTestDispatcher(testScheduler)
        val bridge = MirrorAdapter(CastProtocol.XCast, wire, factory, SessionSurfaceFactory { _, _ -> error("No UI needed") }, main)
        val receiver = Receiver(listOf(bridge), sessionLimit = 2, dispatcher = main)
        receiver.start(); runCurrent()
        fun context(key: String) = RequestContext(source = SourceId(key), startupId = StartupId(key))
        val a = context("one"); val b = context("two")
        suspend fun begin(c: RequestContext) = wire.sink.submit(CastCommand.BeginStartup(StartupRequest(
            requireNotNull(c.startupId), 0, RenderPreparationHint(RenderInputKind.MANAGED, MediaKind.MIRROR), "test")), c)
        suspend fun media(c: RequestContext) = wire.sink.submit(CastCommand.SetMedia(MediaItem(
            MediaInput.ManagedStream(MediaResourceId(c.source.value), "webcast-webrtc-v1"), "Same sender", kind = MediaKind.MIRROR)), c)
        assertEquals(CommandResult.Accepted, begin(a)); assertEquals(CommandResult.Accepted, begin(b))
        assertEquals(RejectReason.BUSY, (begin(context("third")) as CommandResult.Rejected).reason)
        assertEquals(CommandResult.Accepted, media(a)); assertEquals(CommandResult.Accepted, media(b))
        val (first, second) = bridge.tiles.value
        assertNotEquals(first.id, second.id)
        assertTrue(receiver.state.value.sessions.all { it.playback == CorePlayback.Buffering })
        outputs[0].events.send(PlaybackEvent.Presented(1))
        assertEquals(CorePlayback.Playing, receiver.state.value.sessions.first { it.id == first.id }.playback)
        assertEquals(CorePlayback.Buffering, receiver.state.value.sessions.first { it.id == second.id }.playback)
        assertTrue(receiver.selectMainAudio(second.id)); bridge.audioOwner(receiver.state.value.mainAudio)
        assertEquals(listOf(true, false), outputs.map { it.muted })
        assertEquals(RejectReason.EXPIRED, (wire.sink.submit(CastCommand.EndSession, a.copy(startupId = StartupId("old"))) as CommandResult.Rejected).reason)
        receiver.end(first.id); runCurrent()
        assertEquals(listOf(a.source), wire.disconnected)
        assertEquals(listOf(1, 0), outputs.map { it.closes })
        outputs[0].events.send(PlaybackEvent.Presented(1))
        assertEquals(listOf(second.id), bridge.tiles.value.map { it.id })
        assertEquals(CommandResult.Accepted, wire.sink.submit(CastCommand.EndSession, b))
        runCurrent(); receiver.stop()
        assertTrue(bridge.tiles.value.isEmpty())
        assertEquals(listOf(1, 1), outputs.map { it.closes })
        assertEquals(listOf(a.source), wire.disconnected)
    }

    @Test fun swappingSurvivesOtherSessionsJoiningAndLeaving() {
        assertEquals(listOf(2, 1, 3), orderedLive(listOf(2, 1), listOf(1, 2, 3)))
        assertEquals(listOf(2, 3, 4), orderedLive(listOf(2, 1, 3), listOf(2, 3, 4)))
    }
}
