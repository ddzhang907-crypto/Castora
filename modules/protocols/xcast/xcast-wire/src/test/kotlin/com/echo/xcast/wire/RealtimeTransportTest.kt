package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.CongestionReception
import com.echo.xcast.wire.adaptive.PacketFeedbackTracker
import com.echo.xcast.wire.adaptive.PacketTiming
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.AudioSampleQueue
import com.echo.xcast.wire.transport.ReceiverFeedback
import com.echo.xcast.wire.transport.RepairBudget
import com.echo.xcast.wire.transport.ShortFecEncoder
import com.echo.xcast.wire.transport.ShortFecReceiver
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class RealtimeTransportTest {
    @Test fun pendingPacketFeedbackCanDrainAtMinimumRateWithoutPerPacketRetries() {
        val config = MediaConfig(1, 9000, VideoConfig(1280, 720, 30, 500_000, 7, 0, "", ""), null,
            adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true, congestionFeedback = true)
        val feedback = ReceiverFeedback(config, 8)
        repeat(400) { feedback.video(VideoRtp(it, 0, 7, false, byteArrayOf(0x61)), 1200, 0) }
        var highest = -1
        for (tick in 0..80) {
            val now = tick * 50_000L
            feedback.congestion(now)?.let { bytes ->
                val packet = requireNotNull(Rtcp.parse(bytes)).filterIsInstance<RtcpPacket.Congestion>().single()
                packet.blocks.forEach { highest = maxOf(highest, it.beginSequence + it.metrics.size - 1) }
            }
            assertNull(feedback.congestion(now + 1))
        }
        assertEquals(399, highest)
    }
    @Test fun shortFeedbackBlocksProgressAndUnsentReportsDoNotConsumeHistory() {
        val history = CongestionReception(8)
        repeat(120) { history.receive((65520 + it) and 65535, it * 1000L) }
        val first = requireNotNull(history.report(200_000, 32, advance = false))
        assertEquals(65520, first.beginSequence)
        assertEquals(first, history.report(200_000, 32, advance = false))
        history.reported(first)
        val next = requireNotNull(history.report(200_000, 32))
        assertEquals(0, next.beginSequence)
        var end = next.beginSequence + next.metrics.size
        repeat(8) { val block = requireNotNull(history.report(200_000, 32)); end = block.beginSequence + block.metrics.size }
        assertEquals(104, end)
    }
    @Test fun packetFeedbackCannotStarveDecoderReportsAtLowMediaRate() {
        val config = MediaConfig(1, 9000, VideoConfig(1280, 720, 30, 500_000, 7, 0, "", ""), null,
            adaptiveBitrate = true, performanceTiers = true, realtimeV2 = true, congestionFeedback = true)
        val feedback = ReceiverFeedback(config, 8)
        var lastReport = 0L
        var reports = 0
        var congestionReports = 0
        // Repeated overlap reports cost more than the fresh packets when the screen is mostly static.
        for (i in 0..2000) {
            val now = i * 10_000L
            feedback.video(VideoRtp(i, i * 900L, 7, true, byteArrayOf(0x61)), 200, now)
            if (feedback.congestion(now) != null) congestionReports++
            if (feedback.report(now, 0, 0, 0, 1, 1, 200) != null) {
                assertTrue("Decoder feedback stalled", now - lastReport <= 400_000)
                lastReport = now; reports++
            }
        }
        assertTrue(reports >= 95)
        assertTrue(congestionReports > 100)
    }

    @Test fun opusIsRawRtpAt48kAndNotAacAuHeaders() {
        val packet = AudioRtp(65535, 480, 9, byteArrayOf(0xfc.toByte(), 1, 2), AudioCodec.OPUS)
        val bytes = packet.bytes()
        assertEquals(15, bytes.size); assertEquals(98, bytes[1].toInt() and 127)
        assertEquals(AudioCodec.OPUS, requireNotNull(AudioRtp.parse(bytes)).codec)
        assertArrayEquals(packet.payload, requireNotNull(AudioRtp.parse(bytes)).payload)
        assertEquals(120, OpusFormat.validate(OpusFormat.header()))
        assertTrue(runCatching { OpusFormat.validate(OpusFormat.header().also { it[9] = 1 }) }.isFailure)
        val queue = AudioSampleQueue(9, AudioCodec.OPUS)
        queue.offer(packet, 0); assertNotNull(queue.peek(0)); queue.remove(requireNotNull(queue.peek(0)))
        queue.offer(packet.copy(sequence = 1), 100)
        assertNull(queue.peek(5_099)); assertTrue(requireNotNull(queue.peek(5_100)).discontinuity)
    }
    @Test fun ccfbGoldenLayoutOddPaddingAndMalformedSuffixAreChecked() {
        val ccfb = RtcpPacket.Congestion(1, listOf(CongestionBlock(2, 65535, listOf(0x8200, 0, 0xa000))), 0x12345678)
        val packet = Rtcp.compound(RtcpPacket.Receiver(1, emptyList()), RtcpPacket.Cname(1, "x"), ccfb)
        val decoded = requireNotNull(Rtcp.parse(packet)).filterIsInstance<RtcpPacket.Congestion>().single()
        assertEquals(ccfb, decoded)
        val offset = packet.indexOfFirst { it.toInt() and 255 == 139 }
        assertTrue(offset > 0)
        assertEquals(205, packet[offset + 1].toInt() and 255)
        assertEquals(3, ByteBuffer.wrap(packet).getShort(offset + 14).toInt())
        assertNull(Rtcp.parse(packet.copyOf().also { it[it.size - 5] = 1 })) // Odd metrics padding.
        assertNull(Rtcp.parse(packet.copyOf().also { it[offset + 14] = 0x7f }))
        assertNull(Rtcp.parse(packet, packet.size - 1))
    }
    @Test fun feedbackHistoryIncludesWrapReorderAndFirstArrivalOnly() {
        val history = CongestionReception(8)
        history.receive(65535, 10_000); history.receive(1, 12_000)
        val first = requireNotNull(history.report(20_000))
        assertEquals(65535, first.beginSequence); assertEquals(3, first.metrics.size); assertEquals(0, first.metrics[1])
        history.receive(0, 22_000); history.receive(65535, 25_000)
        val second = requireNotNull(history.report(30_000))
        assertTrue(second.metrics.all { it and 0x8000 != 0 })
        assertEquals(20, second.metrics[0] and 0x1fff) // The duplicate did not move first arrival.
    }
    @Test fun timingUsesClockDifferencesAndDropsOverlappingOrUnknownAcknowledgements() {
        fun run(offset: Long): PacketTiming {
            val tracker = PacketFeedbackTracker()
            var result: PacketTiming? = null
            for (i in 0..40) {
                val sent = i * 10_000L
                tracker.sent(5, i, 1000, sent)
                val receive = offset + sent + i * 1_000
                val report = (receive + 20_000) * 65536 / 1_000_000
                val packet = RtcpPacket.Congestion(7, listOf(CongestionBlock(5, i, listOf(0x8000 or 20))), report and 0xffff_ffffL)
                result = tracker.feedback(packet, sent + 40_000)
                assertNull(tracker.feedback(packet, sent + 40_001))
            }
            return requireNotNull(result)
        }
        val first = run(1_000_000); val other = run(600_000_000)
        assertEquals(first.trend, other.trend, .005); assertTrue(first.trend > .03)
        // A 0..40ms ramp has a 20ms median; a final-packet spike is no longer the estimate.
        assertTrue(first.excessUs in 18_000..22_000)
        assertTrue(kotlin.math.abs(first.excessUs - other.excessUs) <= 100)
        assertTrue(first.delayGrowthUs in 18_000..23_000)
    }
    @Test fun safeSpsStartsImmediatelyButContinuationStillNeedsProbation() {
        val output = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, {}, output::add).apply { fastStart = true }
        val sps = VideoRtp(10, 100, 7, false, byteArrayOf(0x67, 0x42, 0, 31)).bytes()
        val idr = VideoRtp(11, 100, 7, true, byteArrayOf(0x65, 1)).bytes()
        receiver.receive(sps, sps.size, 0); receiver.receive(idr, idr.size, 1)
        assertEquals(1, output.size)
        val uncertain = VideoReassembler(7, {}, output::add).apply { fastStart = true }
        uncertain.receive(idr, idr.size, 0); assertEquals(1, output.size)
        uncertain.tick(20_000); assertEquals(2, output.size)
    }
    @Test fun xorRepairsOneLossWithoutHoldingSourcesAndNeverRepairsTwoOrStaleLosses() {
        val encoder = ShortFecEncoder(99)
        val source = (0..7).map { VideoRtp((65532 + it) and 65535, 100, 7, it == 7, ByteArray(100 + it) { n -> (n + it).toByte() }).bytes() }
        var parity: ByteArray? = null
        source.forEachIndexed { i, b -> val result = encoder.offer(b, i * 500L); if (i < 7) assertNull(result) else parity = result }
        val repair = requireNotNull(parity)
        val receiver = ShortFecReceiver(7, 99)
        source.forEachIndexed { i, b -> if (i != 3) assertTrue(receiver.source(b, i * 500L).isEmpty()) }
        assertArrayEquals(source[3], receiver.repair(repair, repair.size, 5_000).single())
        assertTrue(receiver.repair(repair, repair.size, 6_000).isEmpty())
        val loss = ShortFecReceiver(7, 99)
        source.drop(2).forEach { loss.source(it, 0) }
        assertTrue(loss.repair(repair, repair.size, 5_000).isEmpty())
        assertArrayEquals(source[1], loss.source(source[0], 6_000).single())
        val stale = ShortFecReceiver(7, 99)
        source.drop(1).forEach { stale.source(it, 0) }
        assertTrue(stale.repair(repair, repair.size, 60_001).isEmpty())
        assertTrue(receiver.repair(repair.copyOf().also { it[8] = 1 }, repair.size, 6_000).isEmpty())
    }
    @Test fun repairBudgetIncludesHeadersAndCannotAccumulateIdleCredit() {
        val budget = RepairBudget()
        var source = 0L; var repair = 0L
        repeat(1000) { i ->
            source += 1228; budget.source(1200, i * 1000L)
            if (budget.allow(1200, i * 1000L)) repair += 1228
            assertTrue(repair.toDouble() / (repair + source) <= .15)
        }
        assertFalse(budget.allow(1, 2_000_000))
    }
    @Test fun fecHistoryOwnsPayloadAndRejectsAliasedRingSlots() {
        val encoder = ShortFecEncoder(99)
        val originals = (0..7).map { VideoRtp(it, 100, 7, it == 7, ByteArray(32 + it) { n -> (n xor it).toByte() }).bytes() }
        var repair: ByteArray? = null
        originals.forEachIndexed { i, bytes -> encoder.offer(bytes, i * 500L)?.let { repair = it } }
        val parity = requireNotNull(repair)
        val receiver = ShortFecReceiver(7, 99)
        originals.drop(1).forEach { bytes ->
            val scratch = bytes.copyOf()
            receiver.source(scratch, 0)
            scratch.fill(0) // Simulates reuse of a UDP receive buffer.
        }
        assertArrayEquals(originals[0], receiver.repair(parity, parity.size, 5000).single())
        val collided = ShortFecReceiver(7, 99)
        originals.drop(1).forEach { collided.source(it, 0) }
        collided.source(VideoRtp(513, 200, 7, true, byteArrayOf(0x41, 9)).bytes(), 1000)
        assertTrue(collided.repair(parity, parity.size, 5000).isEmpty()) // source 1 was evicted, not silently replaced
    }
}
