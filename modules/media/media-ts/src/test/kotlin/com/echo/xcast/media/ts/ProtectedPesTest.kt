package com.echo.xcast.media.ts

import org.junit.Assert.*
import org.junit.Test

class ProtectedPesTest {
    @Test fun opaquePayloadMetadataAndTsAlignmentStayInContainerLayer() {
        val private = ByteArray(16) { 1 }
        var expected = byteArrayOf()
        val mux = MpegTsMuxer(AudioMode.NONE, 0, { _, bytes ->
            expected = bytes.map { (it.toInt() xor 0x55).toByte() }.toByteArray()
            PesPayload(expected, private)
        }, byteArrayOf(5, 4, 84, 69, 83, 84), 16)
        val packets = mux.mux(EncodedAccessUnit(Track.VIDEO, byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(1100) { 0x77 }, 0, true), 0)
        val data = packets.filter { (((it[1].toInt() and 31) shl 8) or (it[2].toInt() and 255)) == MpegTsMuxer.VIDEO_PID && it[3].toInt() and 16 != 0 }
        data.dropLast(1).forEachIndexed { index, packet ->
            val start = if (packet[3].toInt() and 32 != 0) 5 + (packet[4].toInt() and 255) else 4
            val header = if (index == 0) 9 + (packet[start + 8].toInt() and 255) else 0
            assertEquals(0, (188 - start - header) % 16)
        }
        val pes = mutableListOf<PesPacket>()
        val demux = TsDemuxer(pes::add) { }
        packets.forEach { demux.feed(it) }; demux.finish()
        assertEquals(1, pes.size)
        assertArrayEquals(private, pes.single().privateData)
        assertArrayEquals(expected, pes.single().payload)
        assertArrayEquals(byteArrayOf(5, 4, 84, 69, 83, 84), pes.single().programDescriptors)
    }
    @Test fun unrelatedPrivateDataPreservesOrdinaryElementaryParsing() {
        fun samples(private: Boolean): List<TsEvent.Sample> {
            val events = mutableListOf<TsEvent>(); val demux = TsDemuxer(events::add)
            val mux = MpegTsMuxer(AudioMode.LPCM, 0,
                if (private) { _, bytes -> PesPayload(bytes, ByteArray(16)) } else null)
            mux.mux(EncodedAccessUnit(Track.AUDIO, ByteArray(320) { it.toByte() }, 0), 0).forEach { demux.feed(it) }
            demux.finish()
            return events.filterIsInstance<TsEvent.Sample>()
        }
        val original = samples(false); val metadata = samples(true)
        assertTrue(original.isNotEmpty())
        assertEquals(original.map { it.bytes.toList() }, metadata.map { it.bytes.toList() })
    }
}
