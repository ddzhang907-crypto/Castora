package com.echo.xcast.wire

import com.echo.xcast.wire.transport.AvcNals
import com.echo.xcast.wire.transport.PictureLoss
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp
import com.echo.xcast.wire.transport.unwrapRtp

import org.junit.Assert.*
import org.junit.Test

class VideoTransportTest {
    @Test fun configurationOnlyUnitIsNotAFrameOrPredictionLoss() {
        val output = mutableListOf<VideoAccessUnit>()
        var losses = 0
        val receiver = VideoReassembler(7, { losses++ }, output::add)
        val config = VideoRtp(0, 1, 7, true, byteArrayOf(0x06, 1)).bytes()
        receiver.receive(config, config.size, 0); receiver.tick(20_000)
        assertTrue(output.isEmpty()); assertEquals(0, losses)
        val video = VideoRtp(1, 2, 7, true, byteArrayOf(0x65, 1)).bytes()
        receiver.receive(video, video.size, 30_000)
        assertEquals(1, output.size); assertEquals(0, losses)
    }
    @Test fun goldenSingleNalAndPictureLoss() {
        val fixture = byteArrayOf(0x80.toByte(), 0xe0.toByte(), 0x12, 0x34, 1, 2, 3, 4, 5, 6, 7, 8, 0x65, 0x11, 0x22)
        val packet = requireNotNull(VideoRtp.parse(fixture))
        assertEquals(0x1234, packet.sequence); assertEquals(0x01020304L, packet.timestamp)
        assertEquals(0x05060708L, packet.ssrc); assertTrue(packet.marker)
        val output = mutableListOf<ByteArray>()
        VideoPacketizer(0x05060708, 0x1234).packetize(listOf(byteArrayOf(0x65, 0x11, 0x22)), 0x01020304, output::add)
        assertArrayEquals(fixture, output.single())
        assertArrayEquals(byteArrayOf(0x81.toByte(), 0xce.toByte(), 0, 2, 0, 0, 0, 9, 0, 0, 0, 10), PictureLoss.encode(9, 10))
        assertTrue(PictureLoss.matches(PictureLoss.encode(9, 10), 12, 9, 10))
        assertFalse(PictureLoss.matches(PictureLoss.encode(9, 10), 12, 9, 11))
    }

    @Test fun multiNalFuReorderDuplicateAndSequenceWrap() {
        val nals = listOf(byteArrayOf(0x67, 1), byteArrayOf(0x68, 2), ByteArray(3500) { (it % 127).toByte() }.also { it[0] = 0x65 })
        val packets = mutableListOf<ByteArray>()
        VideoPacketizer(7, 65534).packetize(nals, 0xffff_fffe, packets::add)
        assertTrue(packets.all { it.size <= 1200 })
        assertTrue(packets.dropLast(1).none { requireNotNull(VideoRtp.parse(it)).marker })
        assertTrue(requireNotNull(VideoRtp.parse(packets.last())).marker)
        var losses = 0
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, { losses++ }, output::add)
        listOf(1, 0, 1, 3, 2, 4).forEachIndexed { at, index -> receiver.receive(packets[index], packets[index].size, at * 1000L) }
        receiver.tick(21_000)
        assertEquals(1L, receiver.duplicateBufferedPackets)
        assertEquals(0L, receiver.unrecoveredPackets)
        receiver.receive(packets.last(), packets.last().size, 22_000)
        assertEquals(1L, receiver.pastSequencePackets)
        assertEquals(0, losses); assertEquals(1, output.size)
        assertTrue(output.single().keyFrame); assertArrayEquals(AvcNals.annexB(nals), output.single().bytes)
        assertEquals(output.single().bytes.size.toLong(), receiver.deliveredBytes)
        assertEquals(0L, receiver.unrecoveredPackets)
        assertEquals(0x1_0000_0002L, unwrapRtp(2, 0xffff_fffe, 32))
    }

    @Test fun recoveredOutOfOrderPacketIsSeparateFromConfirmedGap() {
        val receiver = VideoReassembler(7, {}, {}).apply { fastStart = true }
        val packets = mutableListOf<ByteArray>()
        val sender = VideoPacketizer(7, 65534)
        listOf(0x67, 0x65, 0x61, 0x61, 0x61).forEachIndexed { index, header ->
            sender.packetize(listOf(byteArrayOf(header.toByte(), 1, 2, 3, 4)), index.toLong(), packets::add)
        }
        listOf(0, 2, 1, 4).forEachIndexed { i, n -> receiver.receive(packets[n], packets[n].size, i * 1000L) }
        receiver.tick(200_000)
        assertEquals(1L, receiver.unrecoveredPackets)
        assertTrue(receiver.reorderedPackets >= 1)
    }

    @Test fun missingFuAndOldSsrcNeverProducePartialAccessUnit() {
        val packets = mutableListOf<ByteArray>()
        val packetizer = VideoPacketizer(7, 0)
        packetizer.packetize(listOf(ByteArray(3000) { 1 }.also { it[0] = 0x65 }), 10, packets::add)
        var losses = 0
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, { losses++ }, output::add)
        receiver.receive(packets[0], packets[0].size, 0)
        receiver.receive(packets[2], packets[2].size, 1000)
        receiver.tick(21_000); receiver.tick(42_000)
        assertTrue(losses > 0); assertTrue(output.isEmpty())
        assertEquals(1L, receiver.unrecoveredPackets)
        assertEquals(0L, receiver.deliveredBytes)
        val wrong = VideoRtp(3, 11, 8, true, byteArrayOf(0x65, 1)).bytes()
        receiver.receive(wrong, wrong.size, 43_000)
        assertTrue(output.isEmpty())
        val good = mutableListOf<ByteArray>()
        packetizer.packetize(listOf(byteArrayOf(0x65, 2)), 12, good::add)
        receiver.receive(good.single(), good.single().size, 44_000)
        assertEquals(1, output.size)
        receiver.receive(packets[0], packets[0].size, 45_000)
        assertEquals(1, output.size)
        assertEquals(1L, receiver.unrecoveredPackets)
    }

    @Test fun malformedHeadersAndExpiredIncompleteFrameAreRejected() {
        assertNull(VideoRtp.parse(ByteArray(1201)))
        val header = VideoRtp(0, 1, 7, false, byteArrayOf(0x7c, 0x85.toByte(), 1)).bytes()
        assertNull(VideoRtp.parse(header.copyOf().also { it[0] = 0x90.toByte() }))
        var losses = 0
        val receiver = VideoReassembler(7, { losses++ }, { fail("Incomplete FU must not escape") })
        receiver.receive(header, header.size, 0); receiver.tick(20_000); receiver.tick(80_000)
        assertEquals(1, losses)
        assertEquals(0L, receiver.unrecoveredPackets) // An expired AU does not prove how many packets were missing.
    }

    @Test fun recoveryAllowsOneDelayedRepairInsideFixedDeadlineOnly() {
        val packets = mutableListOf<ByteArray>()
        VideoPacketizer(7, 0).packetize(listOf(ByteArray(3000) { 1 }.also { it[0] = 0x65 }), 10, packets::add)
        var losses = 0
        val output = mutableListOf<VideoAccessUnit>()
        val requests = mutableListOf<List<Int>>()
        val receiver = VideoReassembler(7, { losses++ }, output::add).apply {
            recoveryEnabled = true; nack = requests::add
        }
        receiver.receive(packets[0], packets[0].size, 0)
        receiver.receive(packets[2], packets[2].size, 1000)
        receiver.tick(20_000); receiver.tick(25_000); receiver.tick(90_000)
        assertEquals(listOf(listOf(1)), requests)
        assertEquals(0, losses)
        receiver.receive(packets[1], packets[1].size, 95_000)
        assertEquals(1, output.size)
        assertEquals(0L, receiver.unrecoveredPackets)
        assertEquals(0L, output.single().receivedUs)
        assertEquals(0, losses)

        val bounded = VideoReassembler(7, { losses++ }, { fail("Partial IDR escaped") }).apply {
            recoveryEnabled = true; nack = {}
        }
        bounded.receive(packets[0], packets[0].size, 0); bounded.tick(20_000)
        bounded.tick(499_999); assertEquals(0, losses)
        bounded.tick(500_000); assertEquals(1, losses)
    }
    @Test fun completedIdrDoesNotLeaveAnExpiredDeadlineOnTheNextIdr() {
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, { fail("Complete IDR must survive delayed playback feedback") }, output::add).apply {
            recoveryEnabled = true; fastStart = true
        }
        val sender = VideoPacketizer(7, 0)
        repeat(4) { index ->
            val packets = mutableListOf<ByteArray>()
            sender.packetize(listOf(byteArrayOf(0x67, 0x42, 0, 31), ByteArray(3000) { 1 }.also { it[0] = 0x65 }), index * 90000L, packets::add)
            val start = index * 1_000_000L
            packets.forEachIndexed { i, packet -> receiver.receive(packet, packet.size, start + i * 80_000) }
        }
        assertEquals(4, output.size)
    }
}
