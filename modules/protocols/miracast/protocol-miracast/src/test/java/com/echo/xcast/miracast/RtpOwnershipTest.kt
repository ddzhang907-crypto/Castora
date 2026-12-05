package com.echo.xcast.miracast

import com.echo.xcast.api.ContainerReadResult
import com.echo.xcast.miracast.transport.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class RtpOwnershipTest {
    private fun datagram(sequence: Int, value: Int): ByteArray = ByteBuffer.allocate(200)
        .put(0x80.toByte()).put(33).putShort(sequence.toShort()).putInt(sequence * 90).putInt(1)
        .put(0x47).put(ByteArray(187) { value.toByte() }).array()

    @Test fun directAndReorderedPacketsSurviveReceiveBufferReuseWithoutRefreshingArrival() {
        var now = 1L
        val registry = ContainerRegistry { now }
        val producer = registry.create {}
        val reader = registry.open(producer.id)
        var gaps = 0
        val reorder = RtpReorder({ packet, received -> producer.offerPacket(packet, received) }, { gaps++ })
        val socket = ByteArray(65535)
        fun receive(sequence: Int, value: Int) {
            datagram(sequence, value).copyInto(socket)
            reorder.accept(requireNotNull(RtpPacket.parseView(socket, 200)), now++)
            socket.fill(0) // A subsequent receive can overwrite every borrowed byte.
        }
        receive(65535, 10)
        receive(1, 12)
        receive(0, 11)
        receive(0, 99) // Duplicate must not replace retained TS data.
        val output = ByteBuffer.allocate(188)
        for ((value, received) in listOf(10 to 1L, 11 to 3L, 12 to 2L)) {
            val result = reader.read(output, 0) as ContainerReadResult.Data
            assertEquals(received, result.receivedTimeUs)
            assertEquals(188, result.size)
            assertEquals(0x47, output.get().toInt())
            repeat(187) { assertEquals(value.toByte(), output.get()) }
        }
        assertEquals(0, gaps)
        assertEquals(2L, reorder.direct)
        assertEquals(1L, reorder.retained)
        assertEquals(1L, reorder.duplicates)
        producer.close()
    }
}
