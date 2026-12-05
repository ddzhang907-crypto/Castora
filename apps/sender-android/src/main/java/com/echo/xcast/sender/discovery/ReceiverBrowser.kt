package com.echo.xcast.sender.discovery

import com.echo.xcast.common.android.AndroidLogSink

import android.os.Handler
import android.os.Looper
import com.echo.xcast.wire.DiscoveryPacket
import com.echo.xcast.wire.DiscoveryProtocol
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import kotlinx.coroutines.*

/** Each selected LAN owns its socket and directory. Only current-generation UI updates survive. */
internal class ReceiverBrowser(private val changed: (List<ReceiverDevice>) -> Unit, private val failed: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private class Run {
        @Volatile var socket: MulticastSocket? = null
        lateinit var job: Job
    }
    private var active: Run? = null

    fun start(connection: LanConnection): Boolean {
        stop()
        val run = Run()
        active = run
        run.job = CoroutineScope(Dispatchers.IO).launch {
            val directory = DeviceDirectory()
            var shown = emptyList<ReceiverDevice>()
            val group = InetSocketAddress(DiscoveryProtocol.GROUP, DiscoveryProtocol.PORT)
            var iface: NetworkInterface? = null
            var joined = false
            try {
                iface = requireNotNull(NetworkInterface.getByName(connection.interfaceName))
                val socket = MulticastSocket(null)
                run.socket = socket
                ensureActive()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("0.0.0.0", DiscoveryProtocol.PORT))
                connection.network?.bindSocket(socket)
                socket.networkInterface = iface
                socket.timeToLive = 1
                socket.soTimeout = 250
                socket.joinGroup(group, iface)
                joined = true
                AndroidLogSink.i(TAG, "Browsing ${iface.name} group=$group")
                val query = DiscoveryProtocol.encode(DiscoveryPacket.Query)
                val packet = DatagramPacket(ByteArray(DiscoveryProtocol.MAX_BYTES + 1), DiscoveryProtocol.MAX_BYTES + 1)
                var nextQuery = 0L
                while (isActive) {
                    val now = System.nanoTime() / 1_000_000
                    if (now >= nextQuery) {
                        socket.send(DatagramPacket(query, query.size, group))
                        nextQuery = now + DiscoveryProtocol.QUERY_MS
                    }
                    packet.length = packet.data.size
                    try {
                        socket.receive(packet)
                        if (packet.port == DiscoveryProtocol.PORT && packet.address is Inet4Address &&
                            connection.contains(packet.address)) {
                            val message = DiscoveryProtocol.decode(packet.data.copyOf(packet.length))
                            if (message is DiscoveryPacket.Announcement) {
                                directory.update(message, packet.address.hostAddress!!, System.nanoTime() / 1_000_000)
                            }
                        }
                    } catch (_: SocketTimeoutException) { /* Expiry also runs on a silent network. */ }
                    directory.expire(System.nanoTime() / 1_000_000)
                    val devices = directory.devices
                    if (devices != shown) {
                        shown = devices
                        main.post {
                            if (active === run) {
                                AndroidLogSink.i(TAG, "Devices ${devices.joinToString { "${it.name}@${it.address}:${it.port}" }}")
                                changed(devices)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (isActive) main.post {
                    if (active === run) {
                        AndroidLogSink.w(TAG, "Discovery failed", error)
                        stop()
                        failed()
                    }
                }
            } finally {
                if (joined) runCatching { run.socket?.leaveGroup(group, iface) }
                run.socket?.close()
                AndroidLogSink.i(TAG, "Browsing stopped")
            }
        }
        return true
    }

    fun stop() {
        val previous = active
        active = null
        previous?.job?.cancel()
        previous?.socket?.close()
        changed(emptyList())
    }

    private companion object { const val TAG = "XCastDiscovery" }
}
