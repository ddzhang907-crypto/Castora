package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.miracast.transport.*
import com.echo.xcast.miracast.rtsp.IdrRecovery
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

class WeakNetworkTest {
    @Test fun rtpFirstPacketGuardStartsAtPlayAndCloseWakesWaitingReceiver() = runBlocking<Unit> {
        withTimeout(5000) {
            val registry = ContainerRegistry(); val producer = registry.create {}
            val local = java.net.InetAddress.getLoopbackAddress()
            val clock = java.util.concurrent.atomic.AtomicLong(1)
            val receiver = RtpReceiver(local, local, producer, nowUs = clock::get)
            val worker = async(Dispatchers.IO) { runCatching { receiver.receive() }.exceptionOrNull() }
            try {
                clock.set(120_000_000); delay(60); assertTrue(worker.isActive)
                receiver.playStarted(); clock.set(134_999_999); delay(60); assertTrue(worker.isActive)
                clock.set(135_000_000)
                assertEquals("Miracast RTP timed out", worker.await()?.message)
            } finally { receiver.close(); worker.cancelAndJoin(); producer.close() }
            val pending = RtpReceiver(local, local, registry.create {})
            val idle = async(Dispatchers.IO) { pending.receive() }
            delay(30); pending.close(); idle.await()
        }
    }
    @Test fun closedReceiverWorkersReturnWithoutTouchingClosedSocketOptions() {
        val registry = ContainerRegistry(); val producer = registry.create {}
        val local = java.net.InetAddress.getLoopbackAddress()
        val receiver = RtpReceiver(local, local, producer)
        try {
            receiver.close()
            receiver.receive(); receiver.receiveControl()
        } finally { receiver.close(); producer.close() }
    }
    @Test fun sourceResetOverridesEarlierBufferGapBeforeAnyPayload() {
        val registry = ContainerRegistry { 1000L }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        producer.discontinuity(ContainerDiscontinuity.BUFFER_DISCARD)
        producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(1), 1000)
        assertEquals(ContainerDiscontinuity.SOURCE_RESET, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
        producer.close()
    }
    @Test fun unreadSourceResetSurvivesLaterNetworkLossAndLocalQueueDiscard() {
        for (capacity in listOf(false, true)) {
            var now = 1L
            val registry = ContainerRegistry { now }; val producer = registry.create {}
            val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(ContainerRegistry.MAX_CHUNK_BYTES)
            producer.offer(byteArrayOf(0), now); reader.read(buffer, 0)
            producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
            producer.offer(ByteArray(ContainerRegistry.MAX_CHUNK_BYTES), now)
            producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
            if (capacity) {
                repeat(128) { producer.offer(ByteArray(ContainerRegistry.MAX_CHUNK_BYTES), now) }
            } else {
                now += 1_500_001
                assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
                producer.offer(ByteArray(ContainerRegistry.MAX_CHUNK_BYTES), now)
            }
            assertEquals(ContainerReadResult.BufferTooSmall(ContainerRegistry.MAX_CHUNK_BYTES), reader.read(ByteBuffer.allocate(1), 0))
            val reset = reader.read(buffer, 0) as ContainerReadResult.Data
            assertEquals(ContainerDiscontinuity.SOURCE_RESET, reset.reason)
            producer.offer(byteArrayOf(1), now)
            assertFalse((reader.read(buffer, 0) as ContainerReadResult.Data).discontinuity)
            producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
            producer.offer(byteArrayOf(2), now)
            assertEquals(ContainerDiscontinuity.PACKET_LOSS, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
            producer.close()
        }
    }
    @Test fun deliveredSourceResetDoesNotTurnLaterAgeDiscardIntoAnotherReset() {
        var now = 1L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
        producer.offer(byteArrayOf(1), now)
        assertEquals(ContainerDiscontinuity.SOURCE_RESET, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
        producer.offer(byteArrayOf(2), now)
        now = 1_490_000; producer.offer(byteArrayOf(3), now)
        now = 1_501_002
        val next = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(3, buffer.get().toInt()); assertEquals(ContainerDiscontinuity.BUFFER_DISCARD, next.reason)
        producer.close()
    }
    @Test fun ageExpiryKeepsFreshLiveTailAndSignalsExactlyOneBoundary() {
        var now = 1L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        producer.offer(byteArrayOf(0), now)
        val before = reader.read(buffer, 0) as ContainerReadResult.Data
        reader.onVideoFrameDecoded()
        producer.offer(byteArrayOf(1), now)
        now = 1_490_000
        repeat(132) { producer.offer(byteArrayOf(2), now) }
        now = 1_501_758
        repeat(132) { index ->
            val next = reader.read(buffer, 0) as ContainerReadResult.Data
            assertEquals(2, buffer.get().toInt())
            assertEquals(1_490_000L, next.receivedTimeUs)
            assertEquals(before.epoch + 1, next.epoch)
            assertEquals(index == 0, next.discontinuity)
            assertEquals(if (index == 0) ContainerDiscontinuity.BUFFER_DISCARD else null, next.reason)
        }
        assertEquals(1L, producer.discardedChunks)
        assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
        producer.close()
    }
    @Test fun producerAgeTrimDoesNotFlattenRetainedNetworkGap() {
        var now = 1L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        reader.onVideoFrameDecoded() // Exercise live policy; startup retention has its own cases.
        producer.offer(byteArrayOf(1), now)
        now = 1_490_000; producer.offer(byteArrayOf(2), now)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(3), now)
        now = 1_501_001; producer.offer(byteArrayOf(4), now)
        val first = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(2, buffer.get().toInt()); assertEquals(ContainerDiscontinuity.BUFFER_DISCARD, first.reason)
        val second = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(3, buffer.get().toInt()); assertEquals(ContainerDiscontinuity.PACKET_LOSS, second.reason)
        assertTrue(second.epoch > first.epoch)
        val third = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(4, buffer.get().toInt()); assertFalse(third.discontinuity); assertEquals(second.epoch, third.epoch)
        assertEquals(1L, producer.discardedChunks)
        producer.close()
    }
    @Test fun ageGapSurvivesEmptyQueueSmallBufferAndLaterSoftLoss() {
        var now = 1L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        producer.offer(byteArrayOf(1), now)
        now = 3_001_002 // Startup expired without a decoded frame; subsequent data uses live bounds.
        assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(2, 3), now)
        assertEquals(ContainerReadResult.BufferTooSmall(2), reader.read(ByteBuffer.allocate(1), 0))
        assertEquals(ContainerDiscontinuity.BUFFER_DISCARD, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
        producer.offer(byteArrayOf(4), now)
        now += 1_500_001
        assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
        producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(5), now)
        assertEquals(ContainerDiscontinuity.SOURCE_RESET, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
        producer.close()
    }
    @Test fun reorderedArrivalAgeIsCheckedAgainAtDeliveryWithoutRefreshingTimestamps() {
        var now = 1_510_000L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(4)
        reader.onVideoFrameDecoded()
        producer.offer(byteArrayOf(1), 1_500_000)
        producer.offer(byteArrayOf(2), 20_000)
        producer.offer(byteArrayOf(3), 1_500_000)
        now = 1_520_001
        val first = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(1, buffer.get().toInt())
        val last = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(3, buffer.get().toInt()); assertEquals(1_500_000L, last.receivedTimeUs)
        assertTrue(last.epoch > first.epoch); assertEquals(ContainerDiscontinuity.BUFFER_DISCARD, last.reason)
        assertEquals(1L, producer.discardedChunks)
        producer.close()
    }
    @Test fun decodedConsumerUsesLiveAgeBudgetAndReadinessIsRevokedOnClose() {
        var now = 1000L
        val registry = ContainerRegistry { now }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(188)
        assertFalse(producer.consumerReady)
        assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
        assertTrue(producer.consumerReady)
        reader.onVideoFrameDecoded()
        producer.offer(byteArrayOf(1), now)
        now += 1_500_001
        assertEquals(ContainerReadResult.Timeout, reader.read(buffer, 0))
        assertEquals(1L, producer.discardedChunks)
        assertTrue(producer.discardDiagnostics().contains("ageDiscard=1 capacityDiscard=0 resetDiscard=0 discardOldestMaxUs=1500001"))
        reader.close(); assertFalse(producer.consumerReady); producer.close()
    }
    @Test fun localDiscardDiagnosticsSeparateCapacityAndSourceResetFromNetworkLoss() {
        val registry = ContainerRegistry { 1000L }; val producer = registry.create {}
        val payload = ByteArray(ContainerRegistry.MAX_CHUNK_BYTES)
        repeat(129) { producer.offer(payload, 1000) }
        assertEquals(128L, producer.discardedChunks)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        assertEquals(128L, producer.discardedChunks)
        producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
        assertEquals(129L, producer.discardedChunks)
        assertTrue(producer.discardDiagnostics().contains("ageDiscard=0 capacityDiscard=128 resetDiscard=1"))
        producer.close()
    }
    private fun packet(seq: Int, ssrc: Long = 1, size: Int = 188) = RtpPacket(seq, seq * 90L, ssrc, ByteArray(size))
    @Test fun reorderedPacketsPreserveArrivalAndNeverSignalLoss() {
        val delivered = mutableListOf<Pair<Int, Long>>(); var gaps = 0
        val queue = RtpReorder({ p, t -> delivered += p.sequence to t }, { gaps++ })
        queue.accept(packet(65535), 1000); queue.accept(packet(1), 3000); queue.accept(packet(0), 4000)
        queue.accept(packet(0), 5000)
        assertEquals(listOf(65535 to 1000L, 0 to 4000L, 1 to 3000L), delivered)
        assertEquals(0, gaps); assertEquals(1L, queue.duplicates)
    }
    @Test fun laterArrivalsCannotPostponeHoleAndLatePacketCannotReplay() {
        val delivered = mutableListOf<Int>(); var gaps = 0
        val queue = RtpReorder({ p, _ -> delivered += p.sequence }, { gaps++ })
        queue.accept(packet(10), 0); queue.accept(packet(12), 1000)
        queue.accept(packet(14), 20_000); queue.accept(packet(13), 21_000)
        queue.drain(31_001)
        queue.accept(packet(11), 32_000)
        assertEquals(listOf(10, 12, 13, 14), delivered)
        assertEquals(1, gaps); assertEquals(1L, queue.loss); assertEquals(1L, queue.late)
    }
    @Test fun packetAndByteBoundsForceProgressWithoutWaiting() {
        for (size in listOf(188, 65_000)) {
            var gaps = 0; var count = 0
            val queue = RtpReorder({ _, _ -> count++ }, { gaps++ })
            queue.accept(packet(0, size = size), 0)
            val bound = if (size == 188) 64 else 9
            repeat(bound) { queue.accept(packet(it + 2, size = size), 1) }
            assertEquals(1, gaps); assertEquals(bound + 1, count)
        }
    }
    @Test fun sourceSwitchClearsOldQueueAndIgnoresRetiredPackets() {
        val delivered = mutableListOf<Long>(); var resets = 0
        val queue = RtpReorder({ p, _ -> delivered += p.ssrc }, {}, reset = { resets++ })
        queue.accept(packet(10), 0); queue.accept(packet(12), 1)
        queue.accept(packet(100, 2), 2); queue.accept(packet(11), 3)
        assertEquals(listOf(1L, 2L), delivered); assertEquals(1, resets)
        val report = requireNotNull(queue.stats.report(4))
        assertEquals(2L, report.ssrc); assertEquals(0L, report.lost); assertEquals(100L, report.highest)
    }
    @Test fun restartNeedsTwoSequentialPacketsAndCannotCarryOldLossCounters() {
        var resets = 0; val delivered = mutableListOf<Int>()
        val queue = RtpReorder({ p, _ -> delivered += p.sequence }, {}, reset = { resets++ })
        queue.accept(packet(10_000), 0)
        queue.accept(packet(1), 1000)
        assertEquals(0, resets); assertEquals(listOf(10_000), delivered)
        queue.accept(packet(2), 2000)
        assertEquals(1, resets); assertEquals(listOf(10_000, 2), delivered)
        assertEquals(0L, requireNotNull(queue.stats.report(3000)).lost)
    }
    @Test fun waitingForSeveralHolesCannotExtendOldPacketAge() {
        var gaps = 0; val delivered = mutableListOf<Int>()
        val queue = RtpReorder({ p, _ -> delivered += p.sequence }, { gaps++ })
        queue.accept(packet(1), 0); queue.accept(packet(3), 1); queue.accept(packet(5), 2)
        queue.drain(30_003)
        assertEquals(listOf(1, 3, 5), delivered); assertEquals(2, gaps)
    }
    @Test fun softGapPreservesQueuedGoodBytesAndHardReasonSurvivesAnotherGap() {
        val registry = ContainerRegistry { 1000 }; val producer = registry.create {}
        val reader = registry.open(producer.id); val buffer = ByteBuffer.allocate(8)
        producer.offer(byteArrayOf(1), 10)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(2), 20)
        reader.read(buffer, 0); assertEquals(1, buffer.get().toInt())
        val gap = reader.read(buffer, 0) as ContainerReadResult.Data
        assertEquals(2, buffer.get().toInt()); assertEquals(ContainerDiscontinuity.PACKET_LOSS, gap.reason)
        producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
        producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        producer.offer(byteArrayOf(3), 30)
        assertEquals(ContainerDiscontinuity.SOURCE_RESET, (reader.read(buffer, 0) as ContainerReadResult.Data).reason)
        producer.close()
    }
    @Test fun rrContainsNetworkLossWrapJitterAndSenderTiming() {
        val stats = RtpReceptionStats(); stats.reset(7, 65535)
        stats.receive(65535, 0xfffffff0L, 0); stats.receive(65537, 74, 2000)
        stats.senderReport(7, 0x12345678, 1000)
        val report = requireNotNull(stats.report(501000))
        assertEquals(85, report.fractionLost); assertEquals(1L, report.lost)
        assertEquals(65537L, report.highest); assertTrue(report.jitter > 0); assertEquals(32768L, report.dlsr)
        val bytes = ByteBuffer.wrap(RtcpReports.encode(9, report))
        assertEquals(48, bytes.remaining()); assertEquals(0x81, bytes.get().toInt() and 255)
        bytes.position(8); assertEquals(7, bytes.int); assertEquals((85 shl 24) or 1, bytes.int)
        bytes.position(24); assertEquals(0x12345678, bytes.int); assertEquals(32768, bytes.int)
        // A late arrival corrects cumulative network loss, even though playback already skipped it.
        stats.receive(65536, 29, 502000)
        assertEquals(0L, requireNotNull(stats.report(503000)).lost)
    }
    @Test fun compoundSenderReportRejectsForeignOrTruncatedTail() {
        val sr = ByteBuffer.allocate(28).put(0x80.toByte()).put(200.toByte()).putShort(6).putInt(7)
            .putInt(0x11223344).putInt(0x55667788).putInt(0).putInt(0).putInt(0).array()
        assertEquals(0x33445566L, RtcpReports.senderReport(sr, sr.size, 7)?.ntpMiddle)
        assertNull(RtcpReports.senderReport(sr, sr.size, 8))
        val invalid = sr + byteArrayOf(0x80.toByte(), 202.toByte(), 0, 10)
        assertNull(RtcpReports.senderReport(invalid, invalid.size, 7))
    }
    @Test fun idrIntentSurvivesPrePlayTimeoutsAndBacksOffUntilActualRecovery() {
        val controller = IdrRecovery(); var sequence = 0
        fun tick(time: Long, needed: Boolean = true, playing: Boolean = true) = controller.tick(needed, playing, time) { ++sequence }
        tick(0, playing = false); assertEquals(0, sequence)
        tick(10); tick(999); assertEquals(1, sequence)
        tick(1010); tick(2010); assertEquals(3, sequence)
        tick(3010); tick(5009); assertEquals(3, sequence)
        tick(5010); assertEquals(4, sequence)
        assertTrue(controller.response(1, 200)) // very late reply doesn't complete the current request
        tick(5011, needed = false); tick(10_000, needed = false); assertEquals(4, sequence)
        tick(10_001); assertEquals(5, sequence)
    }
    @Test fun rejectionIsNonFatalAndDisablesOnlyItsOwnConnection() {
        val first = IdrRecovery(); val second = IdrRecovery(); var count = 0
        first.tick(true, true, 0) { ++count }
        assertTrue(first.response(1, 405))
        first.tick(true, true, 9000) { ++count }; assertEquals(1, count)
        second.tick(true, true, 9000) { ++count }; assertEquals(2, count)
        assertFalse(first.response(100, 200))
    }
}
