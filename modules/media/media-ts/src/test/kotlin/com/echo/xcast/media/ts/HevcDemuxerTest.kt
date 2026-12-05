package com.echo.xcast.media.ts

import org.junit.Assert.*
import org.junit.Test

class HevcDemuxerTest {
    @Test fun fragmentedTransportProducesMainUhdFormatAndThreePictures() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/hevc-main-4k60.ts")).readBytes()
        for (chunk in listOf(1, 187, 188, 997, bytes.size)) {
            val events = mutableListOf<TsEvent>()
            val demux = TsDemuxer(events::add)
            var at = 0
            while (at < bytes.size) { val size = minOf(chunk, bytes.size - at); demux.feed(bytes, 1, at, size); at += size }
            demux.finish()
            assertTrue(events.filterIsInstance<TsEvent.Damage>().toString(), events.none { it is TsEvent.Damage })
            val format = events.filterIsInstance<TsEvent.Format>().single().value
            assertEquals("video/hevc", format.mime); assertEquals(3840, format.width); assertEquals(2160, format.height)
            assertEquals(1, format.csd.size); assertEquals(1, format.profile); assertEquals(153, format.level)
            val frames = events.filterIsInstance<TsEvent.Sample>()
            assertEquals(3, frames.size); assertTrue(frames.first().keyFrame)
            assertTrue(frames.drop(1).none { it.keyFrame })
        }
    }
}
