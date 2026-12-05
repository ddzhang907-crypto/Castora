package com.echo.xcast.receiver

import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.LanEndpoint
import com.echo.xcast.wire.DiscoveryPacket
import com.echo.xcast.wire.DiscoveryProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

interface XCastRegistration {
    /** Completes after the first announcement has been sent. */
    val registeredName: Deferred<String>
    suspend fun close()
    suspend fun awaitFailure(): Nothing = awaitCancellation()
}

fun interface XCastAdvertiser {
    fun register(endpoint: LanEndpoint, port: Int, deviceId: String, name: String): XCastRegistration
}

/** Owns only discovery IO; restarting this worker never closes the control/media endpoint. */
class UdpXCastAdvertiser(
    private val scope: CoroutineScope,
    private val bindSocket: (LanEndpoint, DatagramSocket) -> Unit,
    private val log: LogSink = LogSink.NONE,
) : XCastAdvertiser {
    override fun register(endpoint: LanEndpoint, port: Int, deviceId: String, name: String): XCastRegistration {
        val ready = CompletableDeferred<String>()
        val failure = CompletableDeferred<Throwable>()
        val activeSocket = AtomicReference<MulticastSocket?>()
        val job = scope.launch(Dispatchers.IO) {
            val group = InetSocketAddress(DiscoveryProtocol.GROUP, DiscoveryProtocol.PORT)
            val instance = UUID.randomUUID().toString()
            var socket: MulticastSocket? = null
            var networkInterface: NetworkInterface? = null
            var joined = false
            var announced = false
            var sequence = 0L
            fun announce(alive: Boolean) {
                val bytes = DiscoveryProtocol.encode(DiscoveryPacket.Announcement(
                    deviceId, name, instance, ++sequence, port, alive))
                socket!!.send(DatagramPacket(bytes, bytes.size, group))
            }
            try {
                val iface = requireNotNull(NetworkInterface.getByName(endpoint.interfaceName))
                networkInterface = iface
                val local = InetAddress.getByName(endpoint.ipv4)
                val prefix = requireNotNull(iface.interfaceAddresses.firstOrNull { it.address == local })
                    .networkPrefixLength.toInt()
                val udp = MulticastSocket(null)
                socket = udp
                activeSocket.set(udp)
                ensureActive()
                udp.reuseAddress = true
                udp.bind(InetSocketAddress("0.0.0.0", DiscoveryProtocol.PORT))
                bindSocket(endpoint, udp)
                udp.networkInterface = iface
                udp.timeToLive = 1
                udp.soTimeout = 250
                udp.joinGroup(group, iface)
                joined = true
                announce(true)
                announced = true
                ready.complete(name)
                log.write("XCastDiscovery", "Announcing ${endpoint.interfaceName} ${endpoint.ipv4}:$port group=$group", null)
                var nextAnnouncement = System.nanoTime() / 1_000_000 + DiscoveryProtocol.ANNOUNCE_MS
                var nextReply = 0L
                val packet = DatagramPacket(ByteArray(DiscoveryProtocol.MAX_BYTES + 1), DiscoveryProtocol.MAX_BYTES + 1)
                while (isActive) {
                    val now = System.nanoTime() / 1_000_000
                    if (now >= nextAnnouncement) {
                        announce(true)
                        nextAnnouncement = now + DiscoveryProtocol.ANNOUNCE_MS
                    }
                    packet.length = packet.data.size
                    try { udp.receive(packet) } catch (_: SocketTimeoutException) { continue }
                    if (packet.port != DiscoveryProtocol.PORT || packet.address !is Inet4Address ||
                        !DiscoveryProtocol.sameSubnet(local.address, prefix, packet.address.address)) continue
                    if (DiscoveryProtocol.decode(packet.data.copyOf(packet.length)) != DiscoveryPacket.Query) continue
                    val receivedAt = System.nanoTime() / 1_000_000
                    // A bounded reply rate avoids amplification from repeated LAN queries.
                    if (receivedAt >= nextReply) {
                        announce(true)
                        nextReply = receivedAt + 250
                        nextAnnouncement = receivedAt + DiscoveryProtocol.ANNOUNCE_MS
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ready.completeExceptionally(error)
                failure.complete(error)
            } finally {
                if (announced) runCatching { announce(false) }
                if (joined) runCatching { socket?.leaveGroup(group, networkInterface) }
                socket?.close()
                activeSocket.set(null)
                log.write("XCastDiscovery", "Announcement stopped on ${endpoint.interfaceName}", null)
            }
        }
        return object : XCastRegistration {
            override val registeredName = ready
            override suspend fun awaitFailure(): Nothing = throw failure.await()
            override suspend fun close() = withContext(NonCancellable) {
                job.cancel()
                if (withTimeoutOrNull(1_000) { job.join(); true } != true) {
                    activeSocket.get()?.close()
                    job.join()
                }
            }
        }
    }
}
