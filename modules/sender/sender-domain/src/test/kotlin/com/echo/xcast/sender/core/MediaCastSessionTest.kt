package com.echo.xcast.sender.core

import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaCastSessionTest {
    private val device = SenderDevice("one", "TV", "192.168.1.2")
    private fun item(name: String, kind: MediaKind = MediaKind.VIDEO) = MediaEntry(name, name, "video/mp4", kind)
    private class Control : RendererControl {
        var remote = RemotePlayback(CastPhase.PLAYING, canPause = true, canSeek = true, durationMs = 100_000)
        var plays = 0; var stops = 0; var failPrepare = false; var neverStarts = false
        override suspend fun prepare(device: SenderDevice) { check(!failPrepare) { "offline" } }
        override suspend fun setMedia(device: SenderDevice, lease: MediaLease) { remote = remote.copy(uri = lease.url, positionMs = 0) }
        override suspend fun play(device: SenderDevice) { plays++; remote = remote.copy(phase = if (neverStarts) CastPhase.PREPARING else CastPhase.PLAYING) }
        override suspend fun pause(device: SenderDevice) { remote = remote.copy(phase = CastPhase.PAUSED) }
        override suspend fun stop(device: SenderDevice) { stops++ }
        override suspend fun seek(device: SenderDevice, positionMs: Long) { remote = remote.copy(positionMs = positionMs) }
        override suspend fun volume(device: SenderDevice, value: Int) = Unit
        override suspend fun mute(device: SenderDevice, value: Boolean) = Unit
        override suspend fun query(device: SenderDevice) = remote
    }
    private class Publisher : MediaPublisher {
        var closed = 0
        override suspend fun publish(item: MediaEntry, device: SenderDevice) = object : MediaLease {
            override val item = item
            override val url = "http://fixture/${item.uri}"
            override fun close() { closed++ }
        }
    }
    @Test fun staleSeekCannotReachReplacement() = runTest {
        val control = Control(); val session = MediaCastSession(control, Publisher(), backgroundScope)
        session.start(device, listOf(item("a"))); val old = session.state.value.generation
        session.start(device, listOf(item("b")))
        session.seek(old, 50_000)
        assertEquals(0, control.remote.positionMs)
    }
    @Test fun musicEndDoesNotAutoAdvance() = runTest {
        val control = Control(); val session = MediaCastSession(control, Publisher(), backgroundScope)
        session.start(device, listOf(item("a", MediaKind.MUSIC), item("b", MediaKind.MUSIC)))
        runCurrent(); control.remote = control.remote.copy(phase = CastPhase.ENDED)
        advanceTimeBy(2_001); runCurrent()
        assertEquals(1, control.plays); assertEquals(0, session.state.value.index)
    }
    @Test fun slideshowAdvancesWithoutCancellingItsReplacement() = runTest {
        val control = Control(); val session = MediaCastSession(control, Publisher(), backgroundScope)
        session.start(device, listOf(item("a", MediaKind.PHOTO), item("b", MediaKind.PHOTO)))
        session.slideshow(session.state.value.generation, true, 3, false)
        advanceTimeBy(3_001); runCurrent()
        assertEquals(1, session.state.value.index); assertEquals(CastPhase.PLAYING, session.state.value.phase)
        advanceTimeBy(3_001); runCurrent(); assertFalse(session.state.value.slideshow)
    }
    @Test fun failedPreflightPreservesCurrentControls() = runTest {
        val control = Control(); val session = MediaCastSession(control, Publisher(), backgroundScope)
        session.start(device, listOf(item("a"))); val generation = session.state.value.generation
        control.failPrepare = true
        session.start(device.copy(id = "two"), listOf(item("b")))
        session.playPause(generation)
        assertEquals(CastPhase.PAUSED, control.remote.phase); assertEquals("a", session.state.value.item?.uri)
    }
    @Test fun handoffPreservesPositionAndPause() = runTest {
        val control = Control(); val session = MediaCastSession(control, Publisher(), backgroundScope)
        session.start(device, listOf(item("a")))
        session.seek(session.state.value.generation, 25_000); session.playPause(session.state.value.generation)
        session.start(device.copy(id = "two"), listOf(item("a")), resume = true)
        assertEquals(25_000, control.remote.positionMs); assertEquals(CastPhase.PAUSED, session.state.value.phase)
    }
    @Test fun foreignUriEndsLeaseWithoutStoppingOtherController() = runTest {
        val control = Control(); val publisher = Publisher()
        val session = MediaCastSession(control, publisher, backgroundScope)
        session.start(device, listOf(item("a"))); runCurrent()
        control.remote = control.remote.copy(uri = "http://other/content")
        advanceTimeBy(1_001); runCurrent()
        assertEquals(CastPhase.FAILED, session.state.value.phase); assertEquals(1, publisher.closed)
        session.stop(session.state.value.generation); assertEquals(0, control.stops)
    }
    @Test fun startupTimeoutReleasesLeaseAndLeavesPreparingState() = runTest {
        val control = Control().apply { neverStarts = true }; val publisher = Publisher()
        val session = MediaCastSession(control, publisher, backgroundScope)
        session.start(device, listOf(item("timeout")))
        assertEquals(CastPhase.FAILED, session.state.value.phase)
        assertEquals(1, publisher.closed)
    }
    @Test fun staleNextAndStopCannotReplaceCurrentTarget() = runTest {
        val control = Control(); val publisher = Publisher()
        val session = MediaCastSession(control, publisher, backgroundScope)
        session.start(device, listOf(item("a"), item("b")))
        val old = session.state.value.generation
        session.start(device.copy(id = "other"), listOf(item("c")))
        val stops = control.stops
        session.next(old, 1); session.stop(old)
        assertEquals("c", session.state.value.item?.uri); assertEquals(stops, control.stops)
    }
}
