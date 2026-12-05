package com.echo.xcast.api

import java.nio.ByteBuffer
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test

class NamespacedSampleStreamsTest {
    @Test fun openAndTracksRouteToOneExplicitOwner() {
        val calls = mutableListOf<String>()
        fun resolver(name: String) = object : SampleStreamResolver {
            override fun open(resource: MediaResourceId, trackId: Long): SampleStreamLease {
                calls += "$name:open"
                return object : SampleStreamLease {
                    override fun read(buffer: ByteBuffer, timeoutMs: Int) = SampleReadResult.Closed
                    override fun close() = Unit
                }
            }
            override fun tracks(resource: MediaResourceId) = flowOf(emptyList<MediaTrack>()).also { calls += "$name:tracks" }
        }
        val composed = NamespacedSampleStreams(mapOf("airplay" to resolver("airplay"), "xcast" to resolver("xcast")))
        composed.open(MediaResourceId("xcast:a"), 1).close()
        composed.tracks(MediaResourceId("xcast:a"))
        composed.open(MediaResourceId("airplay:b"), 1).close()
        composed.tracks(MediaResourceId("airplay:b"))
        assertEquals(listOf("xcast:open", "xcast:tracks", "airplay:open", "airplay:tracks"), calls)
        assertTrue(runCatching { composed.open(MediaResourceId("unknown:c"), 1) }.isFailure)
        assertEquals(4, calls.size)
    }
}
