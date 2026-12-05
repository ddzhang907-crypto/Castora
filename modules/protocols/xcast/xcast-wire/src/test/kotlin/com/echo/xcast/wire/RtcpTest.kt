package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.RetransmissionCache
import com.echo.xcast.wire.adaptive.RtpReception
import com.echo.xcast.wire.transport.PictureLoss
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp
import com.echo.xcast.wire.transport.VideoSampleQueue

import org.junit.Assert.*
import org.junit.Test

class RtcpTest {
    private fun hex(value: String) = value.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    @Test fun independentRrSdesNackFixtureIncludesWrapBitmap() {
        // RR(no blocks), SDES CNAME 'x', PID=65535, BLP=3 -> 65535,0,1 (RFC4585 6.2.1).
        val fixture = hex("80c90001 01020304 81ca0002 01020304 01017800 81cd0003 01020304 05060708 ffff0003")
        val packets = Rtcp.parse(fixture)!!
        assertEquals(RtcpPacket.Nack(0x01020304, 0x05060708, listOf(65535, 0, 1)), packets.last())
        assertArrayEquals(fixture, Rtcp.compound(packets))
    }
    @Test fun independentSrAndSignedLossFixture() {
        val fixture = hex("80c80006 00000001 12345678 9abcdef0 ffffffff 00000002 00000003 81ca0002 00000001 01017800")
        val sr = Rtcp.parse(fixture)!!.first() as RtcpPacket.Sender
        assertEquals(0x123456789abcdef0L, sr.ntp)
        assertEquals(0xffffffffL, sr.timestamp)
        assertArrayEquals(fixture, Rtcp.compound(Rtcp.parse(fixture)!!))
        val rr = hex("81c90007 00000002 00000001 80ffffff 00010001 00000003 12345678 00008000 81ca0002 00000002 01017800")
        val block = (Rtcp.parse(rr)!!.first() as RtcpPacket.Receiver).reports.single()
        assertEquals(-1, block.cumulativeLost); assertEquals(128, block.fractionLost)
    }
    @Test fun appRoundTripAndUnknownVersionDoesNotInventStatistics() {
        val stats = NetworkFeedback(2, 0xffffffff, 100, 10, 9, 10800, 4, 1400, 1, 20000, 40000, 12, 11, 500)
        val data = Rtcp.compound(RtcpPacket.Receiver(9, emptyList()), RtcpPacket.Cname(9, "x"), RtcpPacket.App(9, stats))
        assertEquals(stats, (Rtcp.parse(data)!!.last() as RtcpPacket.App).stats)
        val unknown = data.copyOf(); unknown[20 + 15] = 2
        assertTrue(Rtcp.parse(unknown)!!.none { it is RtcpPacket.App })
        val bad = data.copyOf(); bad[20 + 3] = 18
        assertNull(Rtcp.parse(bad))
    }
    @Test fun malformedCompoundNeverProducesPartialFeedback() {
        val valid = Rtcp.compound(RtcpPacket.Receiver(1, emptyList()), RtcpPacket.Cname(1, "x"), RtcpPacket.Pli(1, 2))
        for (n in 0 until valid.size) assertNull("length=$n", Rtcp.parse(valid, n).takeIf { n != 20 })
        val invalid = valid.copyOf(); invalid[20] = 0xa1.toByte()
        assertNull(Rtcp.parse(invalid))
        assertNull(Rtcp.parse(PictureLoss.encode(1, 2)))
        assertNull(Rtcp.parse(valid.copyOf().apply { this[8 + 7] = 2 })) // SDES no longer matches first SSRC
    }
    @Test fun srClockIsMonotonicAndRttRequiresKnownAnchor() {
        val clock = SenderClock(1000, 0)
        val tracker = RttTracker()
        val ntp = clock.ntp(1_001_000)
        assertEquals(2_208_988_801L, ntp ushr 32)
        val rr = ReceptionReport(1, 0, 0, 0, 0, (ntp ushr 16) and 0xffffffff, 32768)
        assertNull(tracker.receive(rr, 1_551_000))
        tracker.sent(ntp, 1_001_000)
        assertEquals(50_000L, tracker.receive(rr, 1_551_000))
        assertNull(tracker.receive(rr.copy(delaySinceSr = 65536), 1_551_000))
        assertNull(tracker.receive(rr.copy(lastSr = 0), 1_551_000))
    }
    @Test fun receptionCountsUniquePacketsAcrossWrapAndLateRepair() {
        val reception = RtpReception(7, 90000)
        assertTrue(reception.receive(65534, 0xfffffff0, 100, 0))
        reception.receive(0, 100, 100, 1000)
        assertFalse(reception.receive(0, 100, 100, 2000))
        val first = reception.snapshot(100000)
        assertEquals(3L, first.expected); assertEquals(2L, first.received); assertEquals(200L, first.bytes)
        assertEquals(0, first.report.cumulativeLost) // Standard RR includes duplicates; APP remains unique.
        reception.receive(65535, 0xfffffff0, 100, 110000)
        val second = reception.snapshot(200000)
        assertEquals(0L, second.expected); assertEquals(1L, second.received)
        assertEquals(-1, second.report.cumulativeLost)
    }
    @Test fun retryIsOnceAndNeverExtendsOriginalDeadlineOrCacheLifetime() {
        val cache = RetransmissionCache(); val packet = ByteArray(1200)
        cache.put(65535, packet, 0, 80000)
        assertArrayEquals(packet, cache.take(65535, 10000, 20000))
        assertNull(cache.take(65535, 11000, 20000))
        cache.put(0, packet, 0, 80000)
        assertNull(cache.take(0, 70000, 20000))
        cache.put(1, packet, 0, 500000)
        assertNull(cache.take(1, 150000, 1000))
        for (i in 0..10000) cache.put(i and 65535, packet, 200000, 500000)
        assertTrue(cache.byteSize <= 4 * 1024 * 1024); assertTrue(cache.size <= 8192)
        cache.expire(500000); assertEquals(0, cache.size)
    }
    @Test fun nackWaitsFiveMsAndRequestsEachGapOnlyOnce() {
        val requests = mutableListOf<List<Int>>()
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, {}, output::add).apply { nack = requests::add }
        receiver.receive(VideoRtp(1, 1, 7, true, byteArrayOf(0x65, 1)).bytes(), 14, 0)
        receiver.tick(20000)
        receiver.receive(VideoRtp(3, 3, 7, true, byteArrayOf(0x41, 1)).bytes(), 14, 21000)
        receiver.tick(25999); assertTrue(requests.isEmpty())
        receiver.tick(26000); receiver.tick(30000)
        assertEquals(listOf(listOf(2)), requests)
        receiver.receive(VideoRtp(2, 2, 7, true, byteArrayOf(0x41, 1)).bytes(), 14, 31000)
        assertEquals(3, output.size); assertEquals(0L, receiver.losses)
    }
    @Test fun largeRecoveryAuHasFixedDeadlineButOrdinaryAuStillExpires() {
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, {}, output::add).apply { recoveryEnabled = true }
        val packets = mutableListOf<ByteArray>()
        VideoPacketizer(7, 1).packetize(listOf(ByteArray(4000).apply { this[0] = 0x65 }), 1, packets::add)
        packets.forEachIndexed { i, bytes -> receiver.receive(bytes, bytes.size, i * 100000L) }
        assertEquals(1, output.size)
        receiver.decoded()
        packets.clear()
        VideoPacketizer(7, 5).packetize(listOf(ByteArray(4000).apply { this[0] = 0x41 }), 2, packets::add)
        packets.forEachIndexed { i, bytes -> receiver.receive(bytes, bytes.size, 600000 + i * 100000L) }
        assertEquals(1, output.size); assertTrue(receiver.expired > 0)
    }
    @Test fun periodicPacedIdrDoesNotBreakAnAlreadyDecodedPredictionChain() {
        var requests = 0
        val queue = VideoSampleQueue({ requests++ }, { fail("Recovery must not fail") })
        queue.offer(VideoAccessUnit(byteArrayOf(1), 1, true, 0), 1000)
        val first = queue.remove(); queue.reportDecoded(first.epoch, 2000)
        queue.offer(VideoAccessUnit(byteArrayOf(2), 2, true, 2000000), 2250000)
        val idr = queue.peek(2250001)!!
        assertEquals(first.epoch, idr.epoch)
        assertFalse(idr.discontinuity)
        queue.remove(); queue.tick(2250002)
        queue.offer(VideoAccessUnit(byteArrayOf(3), 3, false, 2260000), 2261000)
        assertNotNull(queue.peek(2262000)); assertEquals(0, requests)
    }
}
