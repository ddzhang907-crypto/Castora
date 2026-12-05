package com.echo.xcast.realtime.container

import com.echo.xcast.api.*
import com.echo.xcast.media.ts.MpegTsMuxer
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class TsDemuxSessionTest {
    @Test fun processingGenerationFlushesBothTracksEvenWhenRenewingWasNotObserved() {
        val original = File("../media-ts/src/test/resources/high-bframes.ts").readBytes()
        var generation = 1L; var at = 0; var reset = 0; var keyFrames = 0
        val processing = object : com.echo.xcast.media.ts.PesPayloadProcessor {
            override val state get() = com.echo.xcast.media.ts.PayloadProcessingState(generation, true)
            override fun process(packet: com.echo.xcast.media.ts.PesPacket) = packet.payload
        }
        lateinit var session: TsDemuxSession
        var leases = emptyList<SampleStreamLease>()
        var epochs = emptyList<Long>()
        val scratch = ByteBuffer.allocate(4 * 1024 * 1024)
        val input = object : ContainerStreamLease {
            override fun read(buffer: ByteBuffer, timeoutMs: Int): ContainerReadResult {
                if (at == original.size) {
                    leases = listOf(session.samples.open(1), session.samples.open(2))
                    epochs = leases.map { (it.read(scratch, 0) as SampleReadResult.FormatChanged).streamEpoch }
                    generation++ // an entire renewal can finish between two consumer polls
                    at++; return ContainerReadResult.Timeout
                }
                if (at > original.size) return ContainerReadResult.Closed
                val count = minOf(1316, original.size - at)
                buffer.clear(); buffer.put(original, at, count); buffer.flip(); at += count
                return ContainerReadResult.Data(count, 1, System.nanoTime() / 1000, false)
            }
            override fun requestKeyFrame() { keyFrames++ }
            override fun close() = Unit
        }
        session = TsDemuxSession(input, sourceReset = { reset++ }, processor = processing)
        try {
            session.run()
            assertEquals(1, reset); assertTrue(keyFrames > 0)
            leases.zip(epochs).forEach { (lease, old) ->
                val changed = lease.read(scratch, 0) as SampleReadResult.FormatChanged
                assertTrue(changed.streamEpoch > old)
                assertEquals(SampleReadResult.Timeout, lease.read(scratch, 0))
            }
        } finally { leases.forEach { it.close() }; session.close() }
    }
    @Test fun pmtPidChangesKeepTwoStableConsumerLeases() {
        val original = File("../media-ts/src/test/resources/high-bframes.ts").readBytes()
        val replacement = original.copyOf()
        for (at in replacement.indices step 188) {
            fun u(i: Int) = replacement[at + i].toInt() and 255
            val pid = ((u(1) and 31) shl 8) or u(2)
            if (pid in 256..257) {
                val next = pid + 32
                replacement[at + 1] = ((u(1) and 224) or (next ushr 8)).toByte()
                replacement[at + 2] = next.toByte()
            } else if (pid == 4096 && u(1) and 64 != 0) {
                val start = 4 + if (u(3) and 32 != 0) 1 + u(4) else 0
                val sectionAt = at + start + 1 + u(start)
                val length = 3 + (((replacement[sectionAt + 1].toInt() and 15) shl 8) or (replacement[sectionAt + 2].toInt() and 255))
                val section = replacement.copyOfRange(sectionAt, sectionAt + length)
                section[5] = (section[5].toInt() or 2).toByte() // new PMT version
                fun replacePid(offset: Int) {
                    val old = ((section[offset].toInt() and 31) shl 8) or (section[offset + 1].toInt() and 255)
                    section[offset] = ((section[offset].toInt() and 224) or ((old + 32) ushr 8)).toByte()
                    section[offset + 1] = (old + 32).toByte()
                }
                replacePid(8)
                var offset = 12 + (((section[10].toInt() and 15) shl 8) or (section[11].toInt() and 255))
                while (offset < section.size - 4) {
                    replacePid(offset + 1)
                    offset += 5 + (((section[offset + 3].toInt() and 15) shl 8) or (section[offset + 4].toInt() and 255))
                }
                val crc = MpegTsMuxer.crc(section.copyOf(section.size - 4))
                repeat(4) { section[section.size - 4 + it] = (crc ushr (24 - it * 8)).toByte() }
                section.copyInto(replacement, sectionAt)
            }
        }
        val bytes = original + replacement
        var at = 0
        val input = object : ContainerStreamLease {
            override fun read(buffer: ByteBuffer, timeoutMs: Int): ContainerReadResult {
                if (at == bytes.size) return ContainerReadResult.Closed
                val count = minOf(1316, bytes.size - at)
                buffer.clear(); buffer.put(bytes, at, count); buffer.flip(); at += count
                return ContainerReadResult.Data(count, 1, System.nanoTime() / 1000, false)
            }
            override fun close() = Unit
        }
        val session = TsDemuxSession(input)
        try {
            session.run()
            val tracks = session.samples.tracks.value
            assertEquals(setOf(1L, 2L), tracks.map { it.id }.toSet())
            assertEquals(setOf("video/avc", "audio/mp4a-latm"), tracks.map { it.mimeType }.toSet())
            session.samples.open(1).close(); session.samples.open(2).close()
        } finally { session.close() }
    }
}
