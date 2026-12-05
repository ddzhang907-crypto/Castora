package com.echo.xcast.media.ts

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class TsDemuxerTest {
    private fun decode(bytes: ByteArray, chunk: Int): List<TsEvent> {
        val events = mutableListOf<TsEvent>(); val demux = TsDemuxer(events::add)
        var offset = 0
        while (offset < bytes.size) { val count = minOf(chunk, bytes.size - offset); demux.feed(bytes, 123L, offset, count); offset += count }
        demux.finish(); return events
    }
    @Test fun syntheticCorpusIsIndependentOfInputFragmentation() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/mirror.ts")).use { it.readBytes() }
        val reference = decode(bytes, 1316)
        val samples = reference.filterIsInstance<TsEvent.Sample>()
        assertTrue("No video", samples.any { it.keyFrame && it.pid == 256 })
        assertTrue("No audio", reference.filterIsInstance<TsEvent.Format>().any { it.value.mime == "audio/mp4a-latm" })
        assertTrue(reference.filterIsInstance<TsEvent.Damage>().toString(), reference.none { it is TsEvent.Damage })
        for (chunk in listOf(1, 187, 189, 8191)) {
            val actual = decode(bytes, chunk).filterIsInstance<TsEvent.Sample>()
            assertEquals(samples.size, actual.size)
            samples.zip(actual).forEach { (a, b) ->
                assertEquals(a.pid, b.pid); assertEquals(a.ptsUs, b.ptsUs); assertEquals(a.keyFrame, b.keyFrame); assertArrayEquals(a.bytes, b.bytes)
            }
        }
    }
    @Test fun realHighProfileCaptureWhenPresent() {
        val file = File("../../../captures/miracast/2026-10-15-v810/replay.ts")
        org.junit.Assume.assumeTrue(file.exists())
        val events = decode(file.readBytes(), 1316)
        val video = events.filterIsInstance<TsEvent.Format>().first { it.value.mime == "video/avc" }.value
        assertEquals(100, video.profile); assertEquals(1920, video.width); assertEquals(1080, video.height)
        val count = events.filterIsInstance<TsEvent.Sample>().count { it.pid == video.pid }
        assertEquals(events.filterIsInstance<TsEvent.Damage>().toString(), 749, count)
    }
    @Test fun sourceTimestampWrapKeepsAudioAndVideoOnOneTimeline() {
        val clock = TsClock()
        val last = (1L shl 33) - 900
        assertEquals(last, clock.ticks(last))
        assertEquals((1L shl 33) + 90, clock.ticks(90))
        assertEquals((1L shl 33) - 100, clock.ticks((1L shl 33) - 100))
    }
    @Test fun payloadProcessingPrecedesElementaryParsingAndCannotHideFailures() {
        val bytes = javaClass.getResourceAsStream("/high-bframes.ts")!!.readBytes()
        val reference = decode(bytes, 1316).filterIsInstance<TsEvent.Sample>()
        val events = mutableListOf<TsEvent>()
        var transformed = 0
        val passthrough = TsDemuxer(null, { transformed++; it.payload }) { events += it }
        passthrough.feed(bytes); passthrough.finish()
        assertTrue(transformed > 0)
        val actual = events.filterIsInstance<TsEvent.Sample>()
        assertEquals(reference.size, actual.size)
        reference.zip(actual).forEach { (a, b) -> assertArrayEquals(a.bytes, b.bytes); assertEquals(a.ptsUs, b.ptsUs) }
        events.clear()
        val discard = TsDemuxer(null, { null }) { events += it }
        discard.feed(bytes); discard.finish()
        assertTrue(events.none { it is TsEvent.Sample || it is TsEvent.Format })
        for (failure in listOf(IllegalArgumentException("Rejected metadata"), IllegalStateException("Lost authentication"))) {
            val demux = TsDemuxer(null, { throw failure }) { }
            val thrown = runCatching { demux.feed(bytes); demux.finish() }.exceptionOrNull()
            assertTrue(thrown is PayloadProcessingException)
            assertSame(failure, thrown?.cause)
        }
    }
    @Test fun malformedInputAndDiscontinuityDoNotAccumulateUnboundedData() {
        val events = mutableListOf<TsEvent>(); val demux = TsDemuxer(events::add)
        repeat(20) { demux.feed(ByteArray(65536)) }
        demux.discontinuity(true)
        assertTrue(events.any { it is TsEvent.Damage })
        demux.feed(requireNotNull(javaClass.getResourceAsStream("/mirror.ts")).use { it.readBytes() }); demux.finish()
        assertTrue(events.any { it is TsEvent.Sample && it.keyFrame })
    }

    @Test fun highProfileBFramesMatchIndependentFfprobeBytesPtsDtsAndKeys() {
        val bytes = javaClass.getResourceAsStream("/high-bframes.ts")!!.readBytes()
        val events = decode(bytes, 187)
        assertTrue(events.filterIsInstance<TsEvent.Damage>().toString(), events.none { it is TsEvent.Damage })
        val format = events.filterIsInstance<TsEvent.Format>().first { it.value.mime == "video/avc" }.value
        assertEquals(100, format.profile); assertEquals(1920, format.width); assertEquals(1080, format.height)
        val golden = javaClass.getResourceAsStream("/high-bframes.tsv")!!.bufferedReader().readLines().map { it.split('\t') }.groupBy { it[0].toInt() }
        for ((pid, expected) in golden) {
            val actual = events.filterIsInstance<TsEvent.Sample>().filter { it.pid == pid }
            assertEquals(expected.size, actual.size)
            expected.zip(actual).forEach { (e, a) ->
                val raw = if (pid == format.pid) Avc.annexB(Avc.split(a.bytes).filter { it[0].toInt() and 31 in 1..5 }) else a.bytes
                assertEquals(e[4], MessageDigest.getInstance("SHA-256").digest(raw).joinToString("") { "%02x".format(it) })
                assertTrue("PTS ${a.ptsUs} != ${e[1]}", kotlin.math.abs(a.ptsUs!! - e[1].toLong()) <= 1)
                a.dtsUs?.let { assertTrue(kotlin.math.abs(it - e[2].toLong()) <= 1) }
                assertEquals(e[3] == "1", a.keyFrame)
            }
        }
    }

    @Test fun lostVideoPacketDoesNotDamageAudioAndExactDuplicatesAreIgnored() {
        val bytes = javaClass.getResourceAsStream("/high-bframes.ts")!!.readBytes()
        val packets = bytes.asList().chunked(188).map { it.toByteArray() }
        val reference = decode(bytes, 1316).filterIsInstance<TsEvent.Sample>()
        val damaged = java.io.ByteArrayOutputStream()
        var dropped = false
        packets.forEachIndexed { i, p ->
            val pid = ((p[1].toInt() and 31) shl 8) or (p[2].toInt() and 255)
            if (!dropped && i > 20 && pid == 256 && p[1].toInt() and 64 == 0) dropped = true else damaged.write(p)
        }
        assertTrue(dropped)
        val events = decode(damaged.toByteArray(), 1316)
        assertTrue(events.any { it is TsEvent.Damage && it.pid == 256 && it.reason == "PID_CONTINUITY" })
        val audio = events.filterIsInstance<TsEvent.Sample>().filter { it.pid == 257 }
        val expectedAudio = reference.filter { it.pid == 257 }
        assertEquals(expectedAudio.size, audio.size)
        expectedAudio.zip(audio).forEach { (a, b) -> assertEquals(a.ptsUs, b.ptsUs); assertArrayEquals(a.bytes, b.bytes) }
        val duplicate = java.io.ByteArrayOutputStream()
        packets.forEach { duplicate.write(it); duplicate.write(it) }
        val result = decode(duplicate.toByteArray(), 1316).filterIsInstance<TsEvent.Sample>()
        assertEquals(reference.size, result.size)
        reference.zip(result).forEach { (a, b) -> assertArrayEquals(a.bytes, b.bytes) }
    }
}
