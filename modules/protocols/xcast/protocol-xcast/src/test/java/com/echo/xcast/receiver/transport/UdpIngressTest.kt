package com.echo.xcast.receiver.transport

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class UdpIngressTest {
    @Test fun pooledIngressPreservesDatagramBoundariesAndBytesAcrossReuse() {
        val local = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, local).use { sender ->
            DatagramSocket(0, local).use { receiver ->
                receiver.connect(local, sender.localPort); receiver.soTimeout = 10
                val ingress = UdpIngress(receiver)
                try {
                    repeat(80) { sequence ->
                        val data = ByteArray(13 + sequence * 13) { (it xor sequence).toByte() }
                        sender.send(DatagramPacket(data, data.size, local, receiver.localPort))
                        val until = System.nanoTime() + 1_000_000_000
                        var batch: UdpIngress.Batch? = null
                        while (batch == null && System.nanoTime() < until) batch = ingress.poll()
                        val received = requireNotNull(batch)
                        try {
                            assertEquals(1, received.count)
                            assertEquals(data.size.toLong(), received.metadata[0])
                            val actual = ByteArray(data.size)
                            received.data.position(0); received.data.get(actual)
                            assertArrayEquals(data, actual)
                        } finally { ingress.release(received) }
                    }
                } finally { ingress.close(); ingress.join() }
            }
        }
    }
}
