package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.AdaptiveTransportPolicy
import com.echo.xcast.wire.adaptive.FrameSendBudget
import com.echo.xcast.wire.adaptive.PacketTiming
import com.echo.xcast.wire.adaptive.RateDecision
import com.echo.xcast.wire.adaptive.RealtimeRateController
import com.echo.xcast.wire.adaptive.RetransmissionCache
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.adaptive.TransportHealth
import com.echo.xcast.wire.adaptive.VideoLatencyBudget
import com.echo.xcast.wire.transport.AvcNals
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoSampleQueue

import org.junit.Assert.*
import org.junit.Test

class AdaptiveTransportTest {
    @Test fun recordedWeakLinkLargeFramesAndQueuedDependentsFitWithoutSlidingRecovery() {
        for (sendUs in listOf(495_817L, 524_937L, 568_047L, 1_200_000L)) {
            assertNotNull(FrameSendBudget.admit(0, 2_500, 2_500 + sendUs, true, true,
                3_000_000, TransportBudget.WEAK, 100_000))
        }
        for (sendUs in listOf(201_638L, 231_000L, 266_000L, 600_000L)) {
            assertNotNull(FrameSendBudget.admit(0, 2_500, 2_500 + sendUs, false, true,
                transport = TransportBudget.WEAK, jitterUs = 100_000))
        }
        // These references waited behind the slow IDR; TV has not received them yet.
        assertNotNull(FrameSendBudget.admit(100_000, 1_500_000, 1_550_000, false, true,
            3_000_000, TransportBudget.NORMAL))
        assertNull(FrameSendBudget.admit(100_000, 1_500_000, 1_550_000, false, true,
            transport = TransportBudget.NORMAL))
        assertNull(FrameSendBudget.admit(2_900_000, 2_990_000, 3_010_000, true, true,
            3_000_000, TransportBudget.WEAK))
    }

    @Test fun queuedSceneReferencesSurviveOldSixteenFrameLimitAndRemainBounded() {
        val q = VideoSampleQueue({}, { fail("Unexpected fatal") }, false, true, true).apply { transportBudget = TransportBudget.WEAK }
        q.offer(VideoAccessUnit(byteArrayOf(1), 0, true, 0), 0)
        val key = q.remove(); q.reportDecoded(key.epoch, 1)
        repeat(90) { i ->
            val at = (i + 1) * 1000L
            q.offer(VideoAccessUnit(byteArrayOf(i.toByte()), at, false, at), at)
        }
        assertEquals(90, q.size)
        repeat(90) { i ->
            val frame = requireNotNull(q.peek(1_300_000))
            assertEquals(key.epoch, frame.epoch)
            assertArrayEquals(byteArrayOf(i.toByte()), q.remove().unit.bytes)
        }
        assertEquals(0L, q.drops)
        repeat(193) { i -> q.offer(VideoAccessUnit(byteArrayOf(2), i.toLong(), false, 1_400_000), 1_400_000) }
        assertTrue(q.size <= 192); assertTrue(q.needsKeyFrame)
        assertEquals(1L, q.admissionRejects)
    }

    @Test fun weakFrameAssemblyAndSingleRepairUseSameExpandedBudget() {
        val out = mutableListOf<VideoAccessUnit>(); val r = receiver(out); val p = VideoPacketizer(7, 1)
        prime(r, p); r.transportBudget = TransportBudget.WEAK
        val nal = ByteArray(90_000) { (it % 127).toByte() }.also { it[0] = 0x61 }
        val packets = mutableListOf<ByteArray>(); p.packetize(listOf(nal), 2, packets::add)
        r.receive(packets[0], packets[0].size, 1_000)
        packets.drop(2).forEachIndexed { i, packet -> r.receive(packet, packet.size, 2_000L + i * 700_000 / packets.size) }
        r.tick(810_000)
        assertEquals(0L, r.losses)
        r.receive(packets[1], packets[1].size, 850_000)
        assertEquals(2, out.size)
        assertEquals(1L, r.graceFrames)
        assertArrayEquals(AvcNals.annexB(listOf(nal)), out.last().bytes)
        assertEquals(1_501_000L, out.last().admissionDeadlineUs)
        val cache = RetransmissionCache()
        cache.put(1, packets[1], 1_000, 901_000, TransportBudget.WEAK.receiverUs)
        assertArrayEquals(packets[1], cache.take(1, 820_000, 20_000))
        assertNull(cache.take(1, 825_000, 20_000)) // still only one repair
    }

    @Test fun recordedSceneChangeFramesHaveHeadroomButStillHaveAnAbsoluteDeadline() {
        // Captured 35KB P frame and 0.508ms-over-the-old-limit frame: neither is network loss.
        assertNotNull(FrameSendBudget.admit(0, 1_313, 64_021, false, true, transport = TransportBudget.NORMAL, jitterUs = 3_316))
        assertNotNull(FrameSendBudget.admit(0, 4_506, 60_014, false, true, transport = TransportBudget.NORMAL, jitterUs = 2_694))
        assertNotNull(FrameSendBudget.admit(0, 132_378, 181_192, false, true, 347_502, TransportBudget.NORMAL, 5_408))
        assertNull(FrameSendBudget.admit(0, 390_000, 410_000, false, true, transport = TransportBudget.NORMAL))
        // Old, unnegotiated transport keeps its original limits.
        assertNull(FrameSendBudget.admit(0, 1_313, 64_021, false, true))
    }

    @Test fun largeSceneFrameKeepsEveryByteAndToleratesShortDecoderBacklogWithoutReset() {
        val out = mutableListOf<VideoAccessUnit>(); val r = receiver(out); val p = VideoPacketizer(7, 1)
        prime(r, p)
        val nal = ByteArray(90_000) { (it % 127).toByte() }.also { it[0] = 0x61 }
        val packets = mutableListOf<ByteArray>(); p.packetize(listOf(nal), 2, packets::add)
        packets.forEachIndexed { i, bytes -> r.receive(bytes, bytes.size, 1_000L + i * 220_000 / (packets.size - 1)) }
        assertEquals(2, out.size); assertEquals(0L, r.losses)
        assertArrayEquals(AvcNals.annexB(listOf(nal)), out.last().bytes)
        val q = VideoSampleQueue({}, { fail("Unexpected fatal") }, false, true, true)
        q.offer(out.first(), 0); val key = q.remove(); q.reportDecoded(key.epoch, 1)
        q.offer(out.last(), 221_000)
        assertEquals(key.epoch, q.peek(330_000)!!.epoch)
        assertArrayEquals(out.last().bytes, q.remove().unit.bytes)
        assertEquals(0L, q.drops)
        // An unanswered recovery remains bounded even when another IDR arrives.
        val stalled = VideoSampleQueue({}, {}, false, true, true)
        stalled.offer(VideoAccessUnit(byteArrayOf(1), 1, true, 0), 0)
        stalled.offer(VideoAccessUnit(byteArrayOf(2), 2, true, 2_900_000), 2_900_000)
        assertNotNull(stalled.peek(2_999_999))
        stalled.tick(3_000_000)
        assertTrue(stalled.needsKeyFrame); assertEquals(0, stalled.size)
    }

    @Test fun recordedRecoveryTailFramesFitFixedWindowWithoutRenewingIt() {
        // Actual rejected frames needed only 11ms/8ms more including the completion reserve.
        for ((enqueued, now, completion) in listOf(
            Triple(736_882L, 780_475L, 805_995L),
            Triple(652_180L, 789_646L, 802_617L))) {
            assertNull(FrameSendBudget.admit(enqueued, now, completion, false, true,
                800_000, TransportBudget.NORMAL))
            assertNotNull(FrameSendBudget.admit(enqueued, now, completion, false, true,
                VideoLatencyBudget.recoveryUs(true), TransportBudget.NORMAL))
        }
        // A fresh frame near the fixed deadline cannot restart the recovery clock.
        assertNull(FrameSendBudget.admit(2_970_000, 2_990_000, 3_005_000, false, true,
            VideoLatencyBudget.recoveryUs(true), TransportBudget.NORMAL))
        assertEquals(500_000L, VideoLatencyBudget.recoveryUs(false))
    }

    @Test fun delayedRecoveryIdrIsDeliveredIntactAndImmediatelyWithinFixedDeadline() {
        val out = mutableListOf<VideoAccessUnit>(); val r = receiver(out); val p = VideoPacketizer(7, 1)
        val nals = listOf(byteArrayOf(0x67, 1, 2, 3), ByteArray(6_000) { (it % 127).toByte() }.also { it[0] = 0x65 })
        val packets = mutableListOf<ByteArray>(); p.packetize(nals, 1, packets::add)
        packets.forEachIndexed { i, bytes -> r.receive(bytes, bytes.size, i * 1_200_000L / (packets.size - 1)) }
        assertEquals(1, out.size); assertEquals(0L, r.losses)
        assertArrayEquals(AvcNals.annexB(nals), out.single().bytes)
        val q = VideoSampleQueue({}, { fail("Unexpected fatal") }, false, true, true)
        q.offer(out.single(), 1_200_000)
        val delivered = q.peek(1_200_000)!!
        assertEquals(3_000_000L, delivered.deadlineUs)
        assertArrayEquals(AvcNals.annexB(nals), q.remove().unit.bytes)
        q.reportDecoded(delivered.epoch, 1_200_001)
        q.tick(3_000_001)
        assertTrue(q.hasDecoded); assertEquals(0L, q.drops)
    }

    private fun receiver(out: MutableList<VideoAccessUnit>, loss: () -> Unit = { fail("Unexpected reference loss") }) =
        VideoReassembler(7, loss, out::add).apply { fastStart = true; recoveryEnabled = true; adaptiveTransport = true }
    private fun prime(receiver: VideoReassembler, packetizer: VideoPacketizer) {
        packetizer.packetize(listOf(byteArrayOf(0x67, 1, 2, 3), byteArrayOf(0x65, 9)), 1) { receiver.receive(it, it.size, 0) }
        receiver.decoded()
    }
    private fun fragmented(packetizer: VideoPacketizer, timestamp: Long) = mutableListOf<ByteArray>().also { out ->
        packetizer.packetize(listOf(ByteArray(3000) { 9 }.also { it[0] = 0x61 }), timestamp, out::add)
    }

    @Test fun normalCompletesImmediatelyAndFirstJitterBurstGetsOneGrace() {
        val out = mutableListOf<VideoAccessUnit>(); val r = receiver(out); val p = VideoPacketizer(7, 1)
        prime(r, p)
        p.packetize(listOf(byteArrayOf(0x61, 2)), 2) { r.receive(it, it.size, 1_000) }
        assertEquals(2, out.size)
        val packets = fragmented(p, 3)
        r.receive(packets.first(), packets.first().size, 10_000)
        r.tick(160_001)
        assertEquals(0L, r.losses)
        packets.drop(1).forEach { r.receive(it, it.size, 230_000) }
        assertEquals(3, out.size); assertEquals(1L, r.graceFrames)
        assertArrayEquals(AvcNals.annexB(listOf(ByteArray(3000) { 9 }.also { it[0] = 0x61 })), out.last().bytes)
    }

    @Test fun expiredAuCountsOnceAndLateFragmentsCannotRebuildOrRenewIt() {
        val out = mutableListOf<VideoAccessUnit>(); var losses = 0
        val r = receiver(out) { losses++ }; val p = VideoPacketizer(7, 1)
        prime(r, p)
        val packets = fragmented(p, 3)
        r.receive(packets.first(), packets.first().size, 1_000)
        r.tick(151_000); r.tick(251_000)
        r.transportBudget = TransportBudget.WEAK
        packets.drop(1).forEach { r.receive(it, it.size, 280_000) }
        r.tick(800_000)
        assertEquals(1, losses); assertEquals(1L, r.expired); assertEquals(1, out.size)
        assertEquals((packets.size - 1).toLong(), r.latePackets)
    }

    @Test fun weakAssemblyAndDecoderShareOriginalDeadlineAndKeepCompletePrefix() {
        val q = VideoSampleQueue({}, { fail("Unexpected fatal") }, false, true, true).apply { transportBudget = TransportBudget.WEAK }
        fun au(at: Long, key: Boolean = false) = VideoAccessUnit(byteArrayOf(1), at, key, at)
        q.offer(au(0, true), 0); val key = q.remove(); q.reportDecoded(key.epoch, 1)
        q.offer(au(10_000), 190_000)
        q.discontinuity(195_000, preservePrefix = true)
        assertEquals(key.epoch, q.peek(200_000)!!.epoch)
        q.offer(au(201_000), 201_000) // dependent suffix must be rejected
        assertEquals(1, q.size)
        q.offer(au(210_000, true), 210_000)
        assertEquals(key.epoch, q.remove().epoch)
        assertTrue(q.remove().epoch > key.epoch)
        q.offer(au(220_000), 440_000)
        q.tick(1_720_001)
        assertNull(q.peek(1_720_001)); assertTrue(q.needsKeyFrame)
    }

    @Test fun budgetShrinkingOnlyAffectsNewFramesAndRepairIsBounded() {
        val q = VideoSampleQueue({}, {}, false, true, true).apply { transportBudget = TransportBudget.WEAK }
        q.offer(VideoAccessUnit(byteArrayOf(1), 0, true, 0), 0)
        val key = q.remove(); q.reportDecoded(key.epoch, 1)
        q.offer(VideoAccessUnit(byteArrayOf(2), 1, false, 10_000), 200_000)
        q.transportBudget = TransportBudget.NORMAL
        assertNotNull(q.peek(500_000)); assertNull(q.peek(1_510_001))
        val cache = RetransmissionCache()
        cache.put(1, byteArrayOf(1, 2), 0, 220_000, 500_000)
        assertNotNull(cache.take(1, 160_000, 20_000)); assertNull(cache.take(1, 170_000, 20_000))
        cache.put(2, byteArrayOf(1), 0, 220_000, 500_000)
        assertNull(cache.take(2, 215_000, 20_000))
        assertNotNull(FrameSendBudget.admit(0, 50_000, 180_000, false, true, transport = TransportBudget.WEAK, jitterUs = 10_000))
        assertNotNull(FrameSendBudget.admit(0, 200_000, 260_000, false, true, 500_000, TransportBudget.WEAK))
        assertNull(FrameSendBudget.admit(0, 450_000, 510_000, false, true, 500_000, TransportBudget.WEAK))
    }

    @Test fun realGapRequestsOnlyOneRepairAndRecoversWithoutCorruptingBytes() {
        val out = mutableListOf<VideoAccessUnit>(); val r = receiver(out); val p = VideoPacketizer(7, 65530)
        prime(r, p)
        r.transportBudget = TransportBudget.WEAK
        val requested = mutableListOf<Int>(); r.nack = { requested.addAll(it) }
        val packets = fragmented(p, 3)
        r.receive(packets[0], packets[0].size, 1_000)
        r.receive(packets[2], packets[2].size, 2_000)
        r.tick(8_000); r.tick(12_000)
        assertEquals(1, requested.size)
        r.tick(100_000); r.tick(170_000)
        r.transportBudget = TransportBudget.NORMAL // tightening cannot shorten an AU already in assembly
        assertEquals(1, requested.size); assertEquals(0L, r.losses)
        r.receive(packets[1], packets[1].size, 180_000)
        assertEquals(2, out.size); assertEquals(0L, r.gaps)
        assertEquals(1_501_000L, out.last().admissionDeadlineUs)
        assertArrayEquals(AvcNals.annexB(listOf(ByteArray(3000) { 9 }.also { it[0] = 0x61 })), out.last().bytes)
    }

    @Test fun healthIsAnIndependentCompatibleAppAndBudgetsAreValidated() {
        val health = RtcpPacket.Health(9, 1, 2, TransportHealth(3, TransportBudget.WEAK, 180_000, 2, 1, 0, 4, 3, 1))
        val stats = RtcpPacket.App(9, NetworkFeedback(1, 2, 200, 10, 10, 12000))
        val bytes = Rtcp.compound(RtcpPacket.Receiver(9, emptyList()), RtcpPacket.Cname(9, "tv"), stats, health)
        assertEquals(health, Rtcp.parse(bytes)!!.last()); assertEquals(stats, Rtcp.parse(bytes)!![2])
        val request = TransportBudgetRequest(1, 2, TransportBudget.TOLERANT)
        assertEquals(request, TransportBudgetRequest.parse(request.json()))
        assertThrows(IllegalArgumentException::class.java) { TransportBudgetRequest(1, 0, TransportBudget.NORMAL) }
        val policy = AdaptiveTransportPolicy()
        assertEquals(TransportBudget.NORMAL, policy.select(TransportBudget.NORMAL, 0, 10_000, 30_000, 2_000, true, false))
        assertEquals(TransportBudget.WEAK, policy.select(TransportBudget.NORMAL, 1, 500_000, 50_000, 70_000, false, false))
        for (i in 0..99) assertEquals(TransportBudget.WEAK, policy.select(TransportBudget.WEAK, i * 100_000L, 10_000, 30_000, 2_000, true, false))
        assertEquals(TransportBudget.TOLERANT, policy.select(TransportBudget.WEAK, 10_000_000, 10_000, 30_000, 2_000, true, false))
    }

    @Test fun missingFuStartIsOneFrameLossAndNeverPassedToDecoder() {
        val out = mutableListOf<VideoAccessUnit>(); var losses = 0
        val r = receiver(out) { losses++ }; val p = VideoPacketizer(7, 1)
        prime(r, p); r.transportBudget = TransportBudget.WEAK
        val packets = fragmented(p, 3)
        packets.drop(1).forEach { r.receive(it, it.size, 1_000) }
        r.tick(221_000); r.tick(950_000)
        assertEquals(1, losses); assertEquals(1L, r.gaps); assertEquals(1, out.size)
    }

    @Test fun jitterOrRttAloneCannotCutRateButSustainedDeliveryDeficitCan() {
        val c = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0, adaptiveTransport = true)
        fun step(ms: Long, deficit: Boolean = false): RateDecision? {
            val now = ms * 1000
            c.feedback(NetworkFeedback(1, ms, 100, 100, 100, 100000), now, if (ms < 2000) 8_000 else 50_000)
            c.timing(PacketTiming(.1, if (deficit) 120_000 else if (ms > 2000) 50_000 else 0, if (deficit) 6_000_000 else 10_160_000,
                60, now - 450_000, now - 1_000, jitterP95Us = 80_000, delayGrowthUs = if (deficit) 20_000 else 0,
                windowUs = 450_000, sentBps = 10_160_000), now)
            return c.tick(now, 0, 60, 8_000_000)
        }
        for (ms in 100L..4000L step 100) {
            assertNull(step(ms))
            if (ms > 2000) assertFalse("Old healthy state must not permit a shrink/upgrade during jitter", c.networkHealthy)
        }
        assertEquals(8_000_000, c.bitrate)
        for (ms in 4100L..9000L step 100) assertNull(step(ms, true))
        assertEquals(8_000_000, c.bitrate)
        assertEquals(7_200_000, step(9100, true)!!.bitrate)
        for (ms in 9200L..10000L step 100) assertNull(step(ms, true))
    }
}
