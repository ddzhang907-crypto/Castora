package com.echo.xcast.sender.transport

import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.VideoConfig
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class MirrorMediaSenderLifecycleTest {
    @Test fun retirementKeepsOldEndpointUntilConfigurationAcknowledgesReplacement() {
        val local = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, local).use { peer ->
            DatagramSocket(0, local).use { socket ->
                socket.soTimeout = 1000
                val config = MediaConfig(1, socket.localPort,
                    VideoConfig(1280, 720, 30, 3_000_000, 1, 0, "Z0IAH/QCgC3I", "aM48gA=="))
                val sender = MirrorMediaSender(socket, MediaReady(config, peer.localPort, 2), 1,
                    byteArrayOf(0x67), byteArrayOf(0x68), {})
                val port = socket.localPort
                sender.retire()
                assertFalse(socket.isClosed)
                // The peer can still send its final report during encoder/CONFIG preparation.
                val report = byteArrayOf(1, 2, 3)
                peer.send(DatagramPacket(report, report.size, local, port))
                val received = DatagramPacket(ByteArray(16), 16)
                socket.receive(received)
                assertArrayEquals(report, received.data.copyOf(received.length))
                sender.close()
                sender.close()
                assertTrue(socket.isClosed)
                DatagramSocket(port, local).use { assertEquals(port, it.localPort) }
            }
        }
    }
}
