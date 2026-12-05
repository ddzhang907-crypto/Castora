package com.echo.xcast.miracast.transport

import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Drain UDP independently of RTP reordering/TS queue locks, as the XCast ingress does. */
internal class AndroidRtpIngress private constructor(
    private val socket: DatagramSocket,
    private val remote: InetAddress,
    nowUs: () -> Long,
) : RtpIngress {
    private class Batch {
        val data: ByteBuffer = ByteBuffer.allocateDirect(BATCH * STRIDE)
        // length (0 = rejected), monotonic arrival, socket read time, drops, timestamp valid, port.
        val metadata = LongArray(BATCH * FIELDS)
        var count = 0
    }
    private val closed = AtomicBoolean()
    private var borrowedDescriptor: ParcelFileDescriptor? = null
    private val native = NativeRtpIngress.openSocket(socket, remote) { borrowedDescriptor = it }
    private val fallback = if (native == 0L) RtpIngress.DATAGRAM.open(socket, remote, nowUs) else null
    private val free = ArrayBlockingQueue<Batch>(POOL)
    private val ready = ArrayBlockingQueue<Batch>(POOL)
    @Volatile private var failure: Throwable? = null
    @Volatile private var socketDrops = 0L
    @Volatile private var batches = 0L
    @Volatile private var packets = 0L
    @Volatile private var rejected = 0L
    private var current: Batch? = null // Consumer only; reader cannot recycle it yet.
    private var index = 0
    private var delivered = 0L
    private var timestamped = 0L
    private var socketAgeMaxUs = 0L
    private var handoffAgeMaxUs = 0L

    init {
        if (native != 0L) try {
            repeat(POOL) { free.add(Batch()) }
            Thread({
                try {
                    while (!closed.get()) {
                        val batch = free.poll(10, TimeUnit.MILLISECONDS) ?: continue
                        batch.count = NativeRtpIngress.receive(native, batch.data, batch.metadata)
                        if (batch.count == 0) { free.add(batch); continue }
                        batches++; packets += batch.count
                        for (i in 0 until batch.count) {
                            val field = i * FIELDS
                            socketDrops = batch.metadata[field + 3]
                            if (batch.metadata[field] == 0L) rejected++
                        }
                        // A batch is in exactly one of free/reader/ready/consumer.
                        check(ready.offer(batch))
                    }
                } catch (error: Throwable) {
                    if (!closed.get()) failure = error
                } finally { NativeRtpIngress.close(native) }
            }, "MiracastUdpReceive").apply { isDaemon = true; start() }
        } catch (error: Throwable) {
            NativeRtpIngress.close(native)
            socket.close(); borrowedDescriptor?.close(); borrowedDescriptor = null
            throw error
        }
    }

    override fun receive(packet: DatagramPacket): Long? {
        if (closed.get()) return null
        fallback?.let { return it.receive(packet) }
        failure?.let { throw IOException("Miracast UDP ingress failed", it) }
        val batch = current ?: (ready.poll(10, TimeUnit.MILLISECONDS) ?: return null).also {
            current = it; index = 0
        }
        while (index < batch.count) {
            val slot = index++
            val field = slot * FIELDS
            val size = batch.metadata[field].toInt()
            if (size !in 1..STRIDE) continue
            check(size <= packet.data.size - packet.offset) { "RTP receive buffer too small" }
            batch.data.position(slot * STRIDE)
            batch.data.get(packet.data, packet.offset, size)
            packet.length = size; packet.address = remote; packet.port = batch.metadata[field + 5].toInt()
            val arrival = batch.metadata[field + 1]
            val read = batch.metadata[field + 2]
            delivered++
            if (batch.metadata[field + 4] == 1L) {
                timestamped++; socketAgeMaxUs = maxOf(socketAgeMaxUs, read - arrival)
            }
            handoffAgeMaxUs = maxOf(handoffAgeMaxUs, System.nanoTime() / 1000 - read)
            if (index == batch.count) recycle(batch)
            return arrival
        }
        recycle(batch)
        return null
    }

    private fun recycle(batch: Batch) { current = null; free.add(batch) }
    override fun pendingArrivalUs(): Long? = current?.let { it.metadata[index * FIELDS + 1] }
        ?: ready.peek()?.metadata?.get(1)
    override fun diagnostics(): String = if (native == 0L) "ingress=datagram" else
        "ingress=recvmmsg batch=$BATCH capacity=${BATCH * POOL} batches=$batches socketPackets=$packets " +
            "socketDrops=$socketDrops rejectedDatagrams=$rejected delivered=$delivered timestamped=$timestamped " +
            "socketAgeMaxUs=$socketAgeMaxUs handoffAgeMaxUs=$handoffAgeMaxUs"

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // API <29 PFD shares Java's descriptor. Invalidate the socket first;
            // the reader alone releases the native dup after its <=10ms poll.
            socket.close()
            borrowedDescriptor?.close(); borrowedDescriptor = null
        }
    }

    companion object {
        const val BATCH = 8
        const val STRIDE = 65535
        const val FIELDS = 6
        private const val POOL = 4 // <2MiB per stream, full-size UDP retained; never wait for a full batch.
        val FACTORY = RtpIngress.Factory { socket, remote, nowUs -> AndroidRtpIngress(socket, remote, nowUs) }
    }
}

internal object NativeRtpIngress {
    private val loaded = runCatching { System.loadLibrary("miracast_udp") }.isSuccess
    fun openSocket(socket: DatagramSocket, remote: InetAddress, retainBorrowed: (ParcelFileDescriptor) -> Unit): Long =
        if (!loaded) 0 else runCatching {
            val descriptor = ParcelFileDescriptor.fromDatagramSocket(socket) ?: return@runCatching 0L
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) descriptor.use { open(it.fd, remote.address) }
            else {
                // Retain even if native open fails so its finalizer cannot close the fallback socket.
                retainBorrowed(descriptor)
                open(descriptor.fd, remote.address)
            }
        }.getOrDefault(0)
    private external fun open(fd: Int, address: ByteArray): Long
    external fun receive(handle: Long, data: ByteBuffer, metadata: LongArray): Int
    external fun close(handle: Long)
}
