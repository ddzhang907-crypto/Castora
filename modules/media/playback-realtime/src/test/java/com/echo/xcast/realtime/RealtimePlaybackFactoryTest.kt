package com.echo.xcast.realtime

import com.echo.xcast.api.*
import org.junit.Assert.*
import org.junit.Test

class RealtimePlaybackFactoryTest {
    private val track = MediaTrack("video/avc", 90000, width = 640, height = 360,
        codecSpecificData = listOf(CodecConfig(byteArrayOf(7)), CodecConfig(byteArrayOf(8))))
    private val media = MediaItem(MediaInput.SampleStream(MediaResourceId("stream"), listOf(track)),
        "Mirror", kind = MediaKind.MIRROR)
    @Test fun onlySingleTrackH264MirrorIsAcceptedWithoutAudioOrTimeline() {
        val factory = RealtimePlaybackFactory(SampleStreamResolver.NONE)
        assertEquals(RenderCapabilities(), factory.capabilities(media))
        assertNull(factory.capabilities(MediaItem("http://test/video.mp4", "URL")))
        assertNull(factory.capabilities(media.copy(kind = MediaKind.VIDEO)))
        assertNull(factory.capabilities(media.copy(input = MediaInput.SampleStream(MediaResourceId("two"), listOf(track, track)))))
    }
    @Test fun capacityFailureDoesNotRemoveExistingSessionsAndCloseRestoresQuota() {
        val factory = RealtimePlaybackFactory(SampleStreamResolver.NONE)
        val sessions = (1..4).map { kotlinx.coroutines.runBlocking { factory.create(SessionId("s$it"), media) { } } }
        try {
            kotlinx.coroutines.runBlocking { factory.create(SessionId("overflow"), media) { } }
            fail("Expected bounded worker limit")
        } catch (_: IllegalStateException) { }
        assertEquals(4, factory.sessions.value.size)
        sessions.first().close()
        val replacement = kotlinx.coroutines.runBlocking { factory.create(SessionId("new"), media) { } }
        assertEquals(4, factory.sessions.value.size)
        sessions.forEach { it.close() }; replacement.close()
        assertTrue(factory.sessions.value.isEmpty())
    }
}
