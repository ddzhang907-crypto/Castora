package com.echo.xcast.media.ts

import org.junit.Assert.*
import org.junit.Test

class ElementaryReadersTest {
    @Test fun aacAcrossPesKeepsFirstFrameTimestampAndUsesRationalClock() {
        val events = mutableListOf<TsEvent>()
        val reader = AacReader(100, events::add)
        val frame = MpegTsMuxer.adts(byteArrayOf(1, 2, 3, 4)).also { it[2] = 0x50 } // 44.1 kHz
        reader.append(frame.copyOfRange(0, 8), Stamp(1_000_000, null, 10))
        reader.append(frame.copyOfRange(8, frame.size) + frame + frame, Stamp(2_000_000, null, 20))
        repeat(100) { reader.append(frame, Stamp(null, null, 30)) }
        val samples = events.filterIsInstance<TsEvent.Sample>()
        assertEquals(1_000_000L, samples[0].ptsUs)
        assertEquals(2_000_000L, samples[1].ptsUs)
        assertEquals(2_000_000L + 101L * 1024 * 1_000_000 / 44100, samples.last().ptsUs)
        samples.forEach { assertArrayEquals(byteArrayOf(1, 2, 3, 4), it.bytes) }
    }

    @Test fun avcWithoutAudAndWithSplitNalBoundariesStillProducesWholePictures() {
        val corpus = requireNotNull(javaClass.getResourceAsStream("/mirror.ts")).use { it.readBytes() }
        val reference = mutableListOf<TsEvent>()
        TsDemuxer(reference::add).apply { feed(corpus); finish() }
        val frames = reference.filterIsInstance<TsEvent.Sample>().filter { it.pid == 256 }
        assertTrue(frames.size > 10)
        val events = mutableListOf<TsEvent>()
        val reader = AvcReader(256, events::add)
        frames.forEach { sample ->
            val bytes = Avc.annexB(Avc.split(sample.bytes).filter { it[0].toInt() and 31 != 9 })
            // Each PES may end halfway through a start code, header or slice.
            var offset = 0
            while (offset < bytes.size) {
                val end = minOf(offset + 127, bytes.size)
                reader.append(bytes.copyOfRange(offset, end), Stamp(sample.ptsUs, sample.dtsUs, 1))
                offset = end
            }
        }
        reader.finish()
        val actual = events.filterIsInstance<TsEvent.Sample>()
        assertEquals(frames.size, actual.size)
        frames.zip(actual).forEach { (a, b) ->
            assertArrayEquals(Avc.annexB(Avc.split(a.bytes).filter { it[0].toInt() and 31 in 1..5 }),
                Avc.annexB(Avc.split(b.bytes).filter { it[0].toInt() and 31 in 1..5 }))
            assertEquals(a.ptsUs, b.ptsUs); assertEquals(a.keyFrame, b.keyFrame)
        }
    }

    @Test fun lpcmPreservesSamplesAndRejectsTruncation() {
        val events = mutableListOf<TsEvent>(); val reader = LpcmReader(100, events::add)
        val pcm = ByteArray(640) { it.toByte() }
        val packet = MpegTsMuxer.lpcm(pcm)
        reader.append(packet, Stamp(12345, null, 1))
        assertArrayEquals(pcm, events.filterIsInstance<TsEvent.Sample>().single().bytes)
        reader.append(packet.copyOf(packet.size - 1), Stamp(12345, null, 1))
        assertTrue(events.last() is TsEvent.Damage)
    }

    @Test fun multiplePicturesInOnePesAdvanceFromOneTimestampAnchor() {
        val input = requireNotNull(javaClass.getResourceAsStream("/mirror.ts")).use { it.readBytes() }
        val original = mutableListOf<TsEvent>()
        TsDemuxer(original::add).apply { feed(input); finish() }
        val format = original.filterIsInstance<TsEvent.Format>().first { it.value.mime == "video/avc" }.value
        val frames = original.filterIsInstance<TsEvent.Sample>().filter { it.pid == format.pid }.take(12)
        val events = mutableListOf<TsEvent>()
        val reader = AvcReader(format.pid, events::add)
        val pes = java.io.ByteArrayOutputStream()
        frames.forEach { pes.write(it.bytes) }
        reader.append(pes.toByteArray(), Stamp(1_000_000, null, 10)); reader.finish()
        val samples = events.filterIsInstance<TsEvent.Sample>()
        assertEquals(12, samples.size)
        samples.forEachIndexed { i, sample -> assertEquals(1_000_000 + (i * 1_000_000 / format.frameRate!!).toLong(), sample.ptsUs) }
    }
}
