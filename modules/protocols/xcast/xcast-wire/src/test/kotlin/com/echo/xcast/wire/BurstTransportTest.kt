package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.FrameSendBudget
import com.echo.xcast.wire.transport.AvcNals
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp
import com.echo.xcast.wire.transport.VideoSampleQueue

import org.junit.Assert.*
import org.junit.Test

class BurstTransportTest {
    private fun frame(at: Long, key: Boolean = false) = VideoAccessUnit(byteArrayOf(1, 2, 3), at, key, at)
    private fun playing(onIdr: () -> Unit = {}): VideoSampleQueue = VideoSampleQueue(onIdr, { fail("Unexpected fatal") }, false, true).apply {
        offer(frame(0, true), 0)
        val first = remove()
        reportDecoded(first.epoch, 1)
    }

    @Test fun eightFrameBurstDrainsWithoutResettingEpochOrRequestingIdr() {
        val queue = playing { fail("Burst must preserve references") }
        val epoch = queue.currentEpoch
        repeat(8) { queue.offer(frame(1_000L + it * 1_000), 10_000) }
        assertEquals(8, queue.size)
        queue.tick(150_000)
        repeat(8) {
            val next = requireNotNull(queue.peek(150_000)); assertEquals(epoch, next.epoch)
            assertFalse(queue.remove().discontinuity)
        }
        assertEquals(0L, queue.drops)
    }

    @Test fun hardAgeAndActualReferenceLossStillRecover() {
        var requests = 0
        val queue = playing { requests++ }
        queue.offer(frame(1_000), 1_000)
        queue.tick(201_001)
        assertEquals(0, queue.size); assertTrue(queue.needsKeyFrame); assertEquals(1, requests)
        queue.offer(frame(202_000, true), 202_000)
        queue.discontinuity(203_000)
        queue.offer(frame(204_000), 204_000)
        assertEquals(0, queue.size)
    }

    @Test fun capacityRecoveryKeepsNewestCompleteIdrSuffix() {
        val queue = playing { fail("A complete queued IDR is available") }
        val epoch = queue.currentEpoch
        repeat(17) { queue.offer(frame((it + 1) * 1_000L, key = it == 10), 20_000) }
        assertEquals(7, queue.size)
        val key = queue.remove()
        assertTrue(key.unit.keyFrame && key.discontinuity); assertTrue(key.epoch > epoch)
        repeat(6) { assertEquals(key.epoch, queue.remove().epoch) }
    }

    @Test fun laterIdrCannotRenewFixedRecoveryWindow() {
        var requests = 0
        val queue = VideoSampleQueue({ requests++ }, {}, false, true)
        queue.offer(frame(0, true), 0)
        queue.offer(frame(400_000, true), 400_000)
        queue.tick(500_000)
        assertEquals(0, queue.size); assertEquals(1, requests)
    }

    @Test fun admissionSharesRecoveryButKeepsPerFrameAssemblyLimitAndLegacyPolicy() {
        assertNotNull(FrameSendBudget.admit(0, 110_000, 130_000, false, true))
        assertNotNull(FrameSendBudget.admit(16_000, 250_000, 260_000, false, true, 500_000))
        assertNull(FrameSendBudget.admit(16_000, 250_000, 260_000, false))
        assertNull(FrameSendBudget.admit(16_000, 250_000, 310_000, false, true, 500_000))
        assertNull(FrameSendBudget.admit(400_000, 490_000, 505_000, true, true, 500_000))
    }

    @Test fun packetizerEstimateMatchesActualDatagramBytes() {
        for (mtu in listOf(1172, 1200)) {
            val packetizer = VideoPacketizer(7, 65530, mtu)
            val nals = listOf(byteArrayOf(0x67, 1, 2, 3), ByteArray(90_000) { 1 }.also { it[0] = 0x65 })
            val packets = mutableListOf<ByteArray>()
            packetizer.packetize(nals, 10, packets::add)
            assertEquals(packets.size to packets.sumOf { it.size + 28 }, packetizer.wireSize(nals))
        }
    }

    @Test fun borrowedPacketRetainsOnceAndSurvivesSourceReuse() {
        val source = VideoRtp(1, 20, 7, true, byteArrayOf(0x61, 2, 3)).bytes()
        val view = requireNotNull(VideoRtp.parseView(source))
        val owned = view.retain()
        assertSame(owned, view.retain())
        source.fill(0)
        assertArrayEquals(byteArrayOf(0x61, 2, 3), owned.payload)
    }

    @Test fun reorderedBorrowedPacketsAndReusedAssemblyBlocksPreserveBytes() {
        val frames = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, { fail("No loss expected") }, frames::add).apply { fastStart = true; recoveryEnabled = true }
        val nals = listOf(byteArrayOf(0x67, 1, 2, 3), ByteArray(90_000) { 3 }.also { it[0] = 0x65 })
        val packets = mutableListOf<ByteArray>()
        val packetizer = VideoPacketizer(7, 1)
        packetizer.packetize(nals, 10, packets::add)
        val scratch = ByteArray(1200)
        val order = listOf(0, 2, 1) + (3 until packets.size)
        for (index in order) {
            packets[index].copyInto(scratch)
            receiver.receive(requireNotNull(VideoRtp.parseView(scratch, packets[index].size)), 1_000)
            scratch.fill(0)
        }
        val first = frames.single().bytes
        packetizer.packetize(listOf(byteArrayOf(0x61, 9)), 20) { receiver.receive(it, it.size, 2_000) }
        assertEquals(2, frames.size)
        assertArrayEquals(AvcNals.annexB(nals), first)
        assertArrayEquals(AvcNals.annexB(listOf(byteArrayOf(0x61, 9))), frames.last().bytes)
        receiver.close()
    }
}
