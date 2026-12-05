package com.echo.xcast.playback.hdcp

import com.echo.xcast.media.ts.PesPacket
import com.echo.xcast.miracast.hdcp.*
import com.echo.xcast.miracast.wire.HdcpPes
import org.junit.Assert.*
import org.junit.Test

class HdcpPayloadProcessorTest {
    private class Receiver : SoftwareHdcpReceiver {
        override val port = 1
        override var status = HdcpStatus(HdcpState.AUTHENTICATED, "2.2", keyEpoch = 1)
        var count = 0
        var during: () -> Unit = {}
        override fun decrypt(streamCounter: Int, inputCounter: Long, payload: ByteArray, keyEpoch: Long): ByteArray {
            count++; assertEquals(status.keyEpoch, keyEpoch); during(); return byteArrayOf(1, 2, 3)
        }
        override fun close() = error("Player must not close the Sink-owned receiver")
    }
    private fun packet() = PesPacket(256, 27, 1000, 1000, 2000,
        byteArrayOf(5, 6, 7), HdcpPes.encode(0, 0), HdcpPes.registration)
    @Test fun protectedPayloadRequiresRegistrationAndValidMetadata() {
        val receiver = Receiver(); val processor = HdcpPayloadProcessor(receiver)
        assertTrue(processor.state.ready)
        assertArrayEquals(byteArrayOf(1, 2, 3), processor.process(packet()))
        assertTrue(runCatching { processor.process(packet().copy(programDescriptors = byteArrayOf())) }.isFailure)
        assertTrue(runCatching { processor.process(packet().copy(privateData = ByteArray(16))) }.isFailure)
        assertEquals(1, receiver.count)
        assertArrayEquals(packet().payload, processor.process(packet().copy(privateData = null)))
        processor.close()
        assertTrue(runCatching { processor.state }.isFailure)
    }
    @Test fun keyChangesDiscardInFlightPesAndExposeAHardGenerationBoundary() {
        val receiver = Receiver(); val processor = HdcpPayloadProcessor(receiver)
        assertEquals(1, processor.state.generation)
        receiver.status = receiver.status.copy(keyEpoch = 2)
        assertNull(processor.process(packet()))
        assertEquals(0, receiver.count)
        assertEquals(2, processor.state.generation)
        receiver.during = { receiver.status = receiver.status.copy(state = HdcpState.RENEWING) }
        assertNull(processor.process(packet()))
        assertFalse(processor.state.ready)
        receiver.status = receiver.status.copy(state = HdcpState.FAILED)
        assertTrue(runCatching { processor.state }.isFailure)
    }
}
