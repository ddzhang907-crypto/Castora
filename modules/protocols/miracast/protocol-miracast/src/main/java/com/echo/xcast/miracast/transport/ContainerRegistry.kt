package com.echo.xcast.miracast.transport

import com.echo.xcast.api.*
import com.echo.xcast.miracast.sink.SinkMediaPort
import com.echo.xcast.miracast.sink.SinkDiscontinuity
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A producer owns each resource; at most one reader. Stop revokes even an outstanding lease. */
class ContainerRegistry(private val nowUs: () -> Long = { System.nanoTime() / 1000 }) : ContainerStreamResolver {
    internal var diagnostics: DiagnosticsSink = DiagnosticsSink.NONE
    private data class Chunk(val bytes: ByteArray, val received: Long, val epoch: Long, val reason: ContainerDiscontinuity?)
    private val streams = ConcurrentHashMap<MediaResourceId, Producer>()
    fun create(keyFrame: () -> Unit): Producer = create(keyFrame) { if (it) keyFrame() }
    fun create(keyFrame: () -> Unit, recovery: (Boolean) -> Unit): Producer = create(keyFrame, recovery, {})
    fun create(keyFrame: () -> Unit, recovery: (Boolean) -> Unit, diagnostic: (String) -> Unit): Producer =
        Producer(MediaResourceId("miracast:${UUID.randomUUID()}"), keyFrame, recovery, diagnostic)
        .also { streams[it.id] = it }
    override fun open(resource: MediaResourceId): ContainerStreamLease =
        (streams[resource] ?: error("Expired container stream")).open()

    inner class Producer internal constructor(val id: MediaResourceId, private val keyFrame: () -> Unit,
        private val recovery: (Boolean) -> Unit, private val diagnostic: (String) -> Unit) : SinkMediaPort {
        private val lock = java.lang.Object()
        @Volatile override var diagnosticEpoch = 0L
        @Volatile override var diagnosticLost = 0L
        override val debugEnabled get() = diagnostics.enabled
        private val diagnosticHandle = diagnostics.transport(id) {
            TransportDiagnosticSample(diagnosticEpoch, null, diagnosticLost, DiagnosticLossScope.TS_RTP)
        }
        private val queue = ArrayDeque<Chunk>()
        private var bytes = 0
        private var epoch = 1L
        private var readEpoch = 0L
        private var deliveryEpoch = 0L
        private var pendingAgeDiscard = false
        private var pendingSourceReset = false
        private var reason: ContainerDiscontinuity? = null
        private var epochHasData = false
        @Volatile var discardedChunks = 0L; private set
        private var ageDiscarded = 0L
        private var capacityDiscarded = 0L
        private var resetDiscarded = 0L
        private var discardOldestMaxUs = 0L
        private var opened = false
        private var closed = false
        private var readerClosed = false
        private var readerStarted = false
        private var firstReceivedUs: Long? = null
        private var startupEnded = false
        private var videoDecoded = false
        private val discardReasons = mutableSetOf<String>()
        private var nextDiscardReportUs = 0L
        // Opening a lease is not enough: TS initialization may still be running.
        override val consumerReady get() = synchronized(lock) { readerStarted && !readerClosed && !closed }
        private var failed: String? = null

        fun offer(payload: ByteArray, receivedUs: Long) = offer(receivedUs, payload.size) { payload.copyOf() }

        /** Ownership moves from RTP to the queue. Reordered packets have already been retained once. */
        override fun offerPacket(packet: RtpPacket, receivedUs: Long) = offer(receivedUs, packet.length) {
            packet.retain().payload
        }

        private inline fun offer(receivedUs: Long, size: Int, ownedPayload: () -> ByteArray) = synchronized(lock) {
            if (closed || readerClosed) return@synchronized
            require(size in 1..MAX_CHUNK_BYTES)
            if (firstReceivedUs == null && !startupEnded) {
                firstReceivedUs = receivedUs
            }
            discardExpiredPrefix()
            if (bytes + size > MAX_QUEUED_BYTES) {
                boundary(ContainerDiscontinuity.BUFFER_DISCARD, capacity = true)
            }
            queue.addLast(Chunk(ownedPayload(), receivedUs, epoch, reason)); bytes += size
            epochHasData = true
            lock.notifyAll()
        }
        fun discontinuity(reason: ContainerDiscontinuity = ContainerDiscontinuity.SOURCE_RESET) = synchronized(lock) {
            if (!closed && !readerClosed) boundary(reason)
            lock.notifyAll()
        }
        override fun discontinuity(reason: SinkDiscontinuity) = discontinuity(ContainerDiscontinuity.valueOf(reason.name))
        override fun discardDiagnostics(): String = synchronized(lock) {
            "localDiscard=$discardedChunks ageDiscard=$ageDiscarded capacityDiscard=$capacityDiscarded " +
                "resetDiscard=$resetDiscarded discardOldestMaxUs=$discardOldestMaxUs"
        }
        private fun discardExpiredPrefix() {
            val now = nowUs()
            val limit = ageLimit(now)
            val queuedBefore = queue.size; val bytesBefore = bytes
            var removed = 0; var oldestAge = 0L
            while (true) {
                val first = queue.peekFirst() ?: break
                val age = now - first.received
                if (age <= limit) break
                queue.removeFirst(); bytes -= first.bytes.size
                discardedChunks++; ageDiscarded++
                removed++; oldestAge = maxOf(oldestAge, age)
                discardOldestMaxUs = maxOf(discardOldestMaxUs, age)
                // Do not re-label retained chunks: they may contain later network gaps.
                // The reader publishes a separate epoch at the next successful delivery.
                pendingAgeDiscard = true
            }
            if (removed > 0) reportDiscard("AGE", removed, oldestAge, limit, queuedBefore, bytesBefore)
        }
        private fun ageLimit(now: Long): Long {
            val first = firstReceivedUs
            if (!startupEnded && first != null) {
                when {
                    now - first > STARTUP_AGE_US -> endStartup("DEADLINE")
                    videoDecoded && queue.all { now - it.received <= ContainerReceivePolicy.SOFT_AGE_US } -> endStartup("CAUGHT_UP")
                }
                if (!startupEnded) return STARTUP_AGE_US
            }
            return MAX_AGE_US
        }
        private fun endStartup(reason: String) {
            if (startupEnded) return
            startupEnded = true
            if (firstReceivedUs != null) diagnostic("TS startup buffer event=end reason=$reason atUs=${nowUs()} " +
                "queued=${queue.size} bytes=$bytes videoDecoded=$videoDecoded")
        }
        private fun reportDiscard(reason: String, count: Int, oldestAge: Long, limit: Long,
            queuedBefore: Int, bytesBefore: Int) {
            val now = nowUs()
            if (!discardReasons.add(reason) && now < nextDiscardReportUs) return
            nextDiscardReportUs = now + 30_000_000
            diagnostic("TS queue discard reason=$reason chunks=$count oldestAgeUs=$oldestAge ageLimitUs=$limit " +
                "queuedBefore=$queuedBefore bytesBefore=$bytesBefore startup=${!startupEnded} ${discardDiagnostics()}")
        }
        private fun boundary(value: ContainerDiscontinuity, capacity: Boolean = false) {
            // A source reset must reach the consumer even if every associated chunk is
            // discarded before delivery. It is consumed only by a successful read.
            if (value == ContainerDiscontinuity.SOURCE_RESET) pendingSourceReset = true
            if (value != ContainerDiscontinuity.PACKET_LOSS) {
                val oldestAge = queue.peekFirst()?.let { nowUs() - it.received } ?: 0
                val limit = ageLimit(nowUs())
                when {
                    value != ContainerDiscontinuity.BUFFER_DISCARD -> resetDiscarded += queue.size
                    capacity -> capacityDiscarded += queue.size
                    else -> ageDiscarded += queue.size
                }
                queue.peekFirst()?.let { discardOldestMaxUs = maxOf(discardOldestMaxUs, nowUs() - it.received) }
                discardedChunks += queue.size
                if (queue.isNotEmpty()) reportDiscard(if (capacity) "CAPACITY" else value.name,
                    queue.size, oldestAge, limit, queue.size, bytes)
                endStartup(if (capacity) "CAPACITY" else value.name)
                queue.clear(); bytes = 0
                pendingAgeDiscard = false // The new producer boundary carries this discard.
            }
            // Preserve local-discard diagnostics when network loss precedes the next payload.
            // Source resets have separate pending state and always take delivery priority.
            reason = if (!epochHasData && reason == ContainerDiscontinuity.BUFFER_DISCARD &&
                value == ContainerDiscontinuity.PACKET_LOSS) reason else value
            epoch++; epochHasData = false
        }
        fun fail(detail: String) = synchronized(lock) { failed = detail; lock.notifyAll() }
        internal fun open(): ContainerStreamLease = synchronized(lock) {
            check(!closed && !opened) { "Container stream already opened or closed" }
            opened = true
            object : ContainerStreamLease {
                private val reading = java.util.concurrent.atomic.AtomicBoolean()
                override fun read(buffer: ByteBuffer, timeoutMs: Int): ContainerReadResult {
                    require(timeoutMs in 0..1000 && !buffer.isReadOnly)
                    check(reading.compareAndSet(false, true)) { "Concurrent stream read" }
                    try { return synchronized(lock) {
                        readerStarted = true
                        if (queue.isEmpty() && !closed && !readerClosed && failed == null && timeoutMs > 0) lock.wait(timeoutMs.toLong())
                        buffer.clear()
                        if (closed || readerClosed) return@synchronized ContainerReadResult.Closed
                        failed?.let { return@synchronized ContainerReadResult.Error(it) }
                        discardExpiredPrefix()
                        val chunk = queue.peekFirst() ?: return@synchronized ContainerReadResult.Timeout
                        if (buffer.remaining() < chunk.bytes.size) return@synchronized ContainerReadResult.BufferTooSmall(chunk.bytes.size)
                        queue.removeFirst(); bytes -= chunk.bytes.size
                        buffer.put(chunk.bytes); buffer.flip()
                        val changed = pendingSourceReset || pendingAgeDiscard || readEpoch != chunk.epoch
                        val gap = when {
                            pendingSourceReset -> ContainerDiscontinuity.SOURCE_RESET
                            pendingAgeDiscard -> ContainerDiscontinuity.BUFFER_DISCARD
                            changed -> chunk.reason
                            else -> null
                        }
                        if (changed) deliveryEpoch++
                        readEpoch = chunk.epoch
                        pendingAgeDiscard = false
                        pendingSourceReset = false
                        ageLimit(nowUs()) // A real decoded frame can finish protection as TS catches up.
                        ContainerReadResult.Data(chunk.bytes.size, deliveryEpoch, chunk.received, changed, gap)
                    } } finally { reading.set(false) }
                }
                override fun requestKeyFrame() {
                    val active = synchronized(lock) { !closed && !readerClosed }
                    if (active) keyFrame()
                }
                override fun setVideoRecoveryNeeded(needed: Boolean) {
                    val active = synchronized(lock) { !closed && !readerClosed }
                    if (active) recovery(needed)
                }
                override fun onVideoFrameDecoded() = synchronized(lock) {
                    if (!closed && !readerClosed) { videoDecoded = true; ageLimit(nowUs()) }
                    Unit
                }
                override fun close() = synchronized(lock) {
                    readerClosed = true; endStartup("READER_CLOSE"); queue.clear(); bytes = 0; recovery(false); lock.notifyAll()
                }
            }
        }
        override fun close() {
            diagnosticHandle.close()
            streams.remove(id, this)
            synchronized(lock) {
                if (!closed) {
                    closed = true; endStartup("CLOSE")
                    diagnostic("TS queue closed ${discardDiagnostics()}")
                    queue.clear(); bytes = 0; lock.notifyAll()
                }
            }
        }
    }
    companion object {
        const val MAX_CHUNK_BYTES = 65535
        const val MAX_QUEUED_BYTES = ContainerReceivePolicy.QUEUE_BYTES
        const val MAX_AGE_US = ContainerReceivePolicy.VIDEO_AGE_US
        const val STARTUP_AGE_US = ContainerReceivePolicy.RECOVERY_US
    }
}
