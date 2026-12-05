package com.echo.xcast.receiver.transport

import com.echo.xcast.receiver.NativeUdp

import android.os.ParcelFileDescriptor
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Owns socket shutdown and its sole reader. Batches stay owned until the consumer releases them. */
internal class UdpIngress(private val socket: DatagramSocket) : AutoCloseable {
    class Batch {
        val data: ByteBuffer = ByteBuffer.allocateDirect(BATCH * STRIDE)
        // length, kernel arrival (monotonic us), read time, cumulative socket drops, timestamp valid.
        val metadata = LongArray(BATCH * FIELDS)
        var count = 0
    }
    private val free = ArrayBlockingQueue<Batch>(32).apply { repeat(32) { add(Batch()) } }
    private val ready = ArrayBlockingQueue<Batch>(32)
    private val closed = AtomicBoolean()
    @Volatile private var failure: Throwable? = null
    // Before API 29 the PFD shares the socket's FileDescriptor object. Keep it alive
    // even if native open fails: its finalizer must not close the Java fallback socket.
    private var borrowedDescriptor: ParcelFileDescriptor? = null
    private val native = NativeUdp.openSocket(socket) { borrowedDescriptor = it }
    val mode = if (native != 0L) "recvmmsg" else "datagram"
    private val reader = Thread({
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val bytes = if (native == 0L) ByteArray(STRIDE) else null
        val packet = bytes?.let { DatagramPacket(it, it.size) }
        try {
            while (!closed.get()) {
                val batch = free.poll(10, TimeUnit.MILLISECONDS) ?: continue
                try {
                    batch.count = if (native != 0L) NativeUdp.receive(native, batch.data, batch.metadata) else {
                        requireNotNull(packet).length = STRIDE
                        socket.receive(packet)
                        val now = System.nanoTime() / 1000
                        batch.data.clear(); batch.data.put(requireNotNull(bytes), 0, packet.length)
                        batch.metadata[0] = packet.length.toLong()
                        batch.metadata[1] = now; batch.metadata[2] = now
                        batch.metadata[3] = 0; batch.metadata[4] = 0
                        1
                    }
                    if (batch.count > 0) check(ready.offer(batch)) else free.add(batch)
                } catch (_: SocketTimeoutException) { free.add(batch) }
            }
        } catch (error: Throwable) { if (!closed.get()) failure = error }
        finally { if (native != 0L) NativeUdp.close(native) }
    }, "XCastUdpReceive").apply { isDaemon = true; start() }

    fun poll(): Batch? {
        failure?.let { throw java.io.IOException("UDP ingress failed", it) }
        return ready.poll(5, TimeUnit.MILLISECONDS)
    }
    fun release(batch: Batch) { free.add(batch) }
    fun oldestArrivalUs(): Long? = ready.peek()?.metadata?.get(1)
    val pendingPackets get() = ready.sumOf { it.count }
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            // Socket.close invalidates the shared FileDescriptor before the legacy
            // wrapper is closed/released. detachFd would invalidate the live socket too.
            socket.close()
            borrowedDescriptor?.close()
            borrowedDescriptor = null
        }
    }
    fun join() { reader.join() }

    companion object {
        const val BATCH = 16
        const val STRIDE = 1216
        const val FIELDS = 5
    }
}
