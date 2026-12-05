package com.echo.xcast.sender.encode

import com.echo.xcast.sender.session.SenderRecoveryProgress
import com.echo.xcast.wire.adaptive.FrameSendBudget
import com.echo.xcast.wire.adaptive.MediaPacer
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp

import com.echo.xcast.wire.*
import org.junit.Assert.*
import org.junit.Test

class SenderCodecPacingTest {
    @Test fun freshAvcAndHevcFramesKeepWireBytesPacingAndKeyFrameRecovery() {
        for (mime in listOf("video/avc", "video/hevc")) {
            val nal = ByteArray(40_000) { 0x55 }.apply {
                this[0] = if (mime == "video/hevc") 38 else 0x65
                this[1] = if (mime == "video/hevc") 1 else 0x88.toByte()
            }
            val packetizer = VideoPacketizer(7, 65530, mime = mime)
            val wire = packetizer.wireSize(listOf(nal))
            val pacer = MediaPacer(8_000_000, 128_000)
            val predicted = pacer.wireCompletionUs(wire.second, 0)
            val deadline = FrameSendBudget.admit(0, 0, predicted, true, true, 3_000_000, TransportBudget.NORMAL)
            assertNotNull("Fresh $mime key frame", deadline)
            val received = mutableListOf<VideoAccessUnit>()
            val receiver = VideoReassembler(7, { fail("$mime loss") }, received::add).apply { this.mime = mime }
            var now = 0L
            var count = 0
            var bytes = 0
            packetizer.packetize(listOf(nal), 90_000) { packet ->
                now += pacer.waitUs(now)
                assertTrue(now < requireNotNull(deadline))
                pacer.sent(packet.size, now)
                bytes += packet.size + 28; count++
                val rtp = requireNotNull(VideoRtp.parse(packet))
                assertEquals(90_000L, rtp.timestamp)
                assertEquals(if (mime == "video/hevc") 100 else 96, rtp.payloadType)
                receiver.receive(packet, packet.size, now)
            }
            receiver.tick(now + 25_000)
            assertEquals(wire.first, count); assertEquals(wire.second, bytes)
            assertTrue(now + pacer.waitUs(now) <= predicted)
            assertEquals(1, received.size)
            assertTrue(received.single().keyFrame)
            assertArrayEquals(byteArrayOf(0, 0, 0, 1) + nal, received.single().bytes)
            // Per-frame send/assembly budgets survive the local waiting cap.
            val normal = FrameSendBudget.admit(0, 0, predicted, false, true, transport = TransportBudget.NORMAL)
            assertEquals(normal, SenderRecoveryProgress.capLocalDeadline(0, predicted, normal))
        }
    }
}
