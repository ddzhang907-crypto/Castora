package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.CongestionBlock
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.transport.unwrapRtp

/** Bounded first-arrival history. Repeats up to 32 entries to cover report-boundary reordering. */
class CongestionReception(private val ssrc: Long) {
    private val sequences = LongArray(8192) { Long.MIN_VALUE }
    private val arrivals = LongArray(8192)
    private var highest: Long? = null
    private var cursor: Long? = null
    private var base: Long? = null
    fun receive(sequence: Int, nowUs: Long) {
        val previous = highest
        val extended = previous?.let { unwrapRtp(sequence.toLong(), it, 16) } ?: sequence.toLong()
        if (previous != null && (extended < previous - 8191 || extended > previous + 8192)) return
        if (cursor == null) { cursor = extended; base = extended }
        highest = maxOf(previous ?: extended, extended)
        val index = (extended and 8191).toInt()
        if (sequences[index] == extended) return
        sequences[index] = extended; arrivals[index] = nowUs
    }
    fun report(nowUs: Long, limit: Int = 400, advance: Boolean = true): CongestionBlock? {
        require(limit in 1..400)
        val high = highest ?: return null
        // Small audio/FEC blocks must leave room for new packets as well as overlap.
        val first = maxOf(requireNotNull(cursor) - minOf(32, limit / 2), high - 8191, requireNotNull(base))
        val end = minOf(high, first + limit - 1)
        val metrics = (first..end).map { seq ->
            val index = (seq and 8191).toInt()
            if (sequences[index] != seq) 0 else {
                val age = nowUs - arrivals[index]
                val offset = if (age < 0) 0x1fff else (age * 1024 / 1_000_000).coerceAtMost(0x1ffe).toInt()
                0x8000 or offset // ECN is unavailable through DatagramSocket; explicitly not-ECT.
            }
        }
        if (advance) cursor = end + 1
        return CongestionBlock(ssrc, (first and 65535).toInt(), metrics)
    }
    fun reported(block: CongestionBlock) {
        require(block.ssrc == ssrc)
        val high = highest ?: return
        val end = unwrapRtp(block.beginSequence.toLong(), high, 16) + block.metrics.size
        cursor = maxOf(cursor ?: end, end)
    }
}

data class PacketTiming(val trend: Double, val excessUs: Long, val acknowledgedBps: Long, val samples: Int,
    val firstSentUs: Long = Long.MIN_VALUE, val lastSentUs: Long = Long.MIN_VALUE,
    val deliveryBps: Long = 0, val deliveryLastSentUs: Long = Long.MIN_VALUE,
    val jitterP95Us: Long = 0, val delayGrowthUs: Long = 0, val windowUs: Long = 0,
    val sentBps: Long = 0)

/** Uses differences between sender and receiver intervals; does not claim synchronized one-way delay. */
class PacketFeedbackTracker {
    private data class Sent(val atUs: Long, val bytes: Int, var received: Boolean = false)
    private data class Point(val send: Long, val receive: Long, val bytes: Int)
    private val sent = LinkedHashMap<Pair<Long, Int>, Sent>()
    private val points = ArrayDeque<Point>()
    private val trend = ArrayDeque<Pair<Double, Double>>()
    private val baseline = ArrayDeque<Pair<Long, Long>>()
    private var reportAnchor: Long? = null
    private var previous: Point? = null
    private var accumulated = 0.0
    private var smoothed = 0.0
    private var lastGroupUs = Long.MIN_VALUE / 2
    private var observeAfterUs = Long.MIN_VALUE
    private var trainFirst: Point? = null
    private var trainLast: Point? = null
    private var trainBytes = 0L
    private var trainPackets = 0
    private var deliveryBps = 0L
    private var deliveryLastSentUs = Long.MIN_VALUE
    private var newestAcknowledgedUs = Long.MIN_VALUE
    private var reports = 0L
    private var staleReports = 0L
    private var newAcks = 0L
    private var boundaryAcks = 0L
    private var historyMisses = 0L
    private var emptyReports = 0L
    private var lastAckAtUs: Long? = null
    private val offsets = LongArray(2048)
    private val earlyOffsets = LongArray(2048)
    private val lateOffsets = LongArray(2048)
    /** Keep the clock baseline, but do not judge a new rate with packets sent at the previous rate. */
    fun beginObservation(nowUs: Long) {
        observeAfterUs = nowUs; points.clear(); trend.clear(); previous = null
        accumulated = 0.0; smoothed = 0.0; lastGroupUs = Long.MIN_VALUE / 2
        trainFirst = null; trainLast = null; trainBytes = 0; trainPackets = 0; deliveryBps = 0
        newestAcknowledgedUs = Long.MIN_VALUE; deliveryLastSentUs = Long.MIN_VALUE
    }
    /** Format only at the caller's diagnostic cadence, never for individual packets. */
    fun diagnostic(nowUs: Long) = "ccfbReports=$reports ccfbStale=$staleReports ackNew=$newAcks " +
        "ackBeforeObservation=$boundaryAcks ackHistoryMiss=$historyMisses ccfbEmpty=$emptyReports " +
        "ackAgeUs=${lastAckAtUs?.let { nowUs - it }} timingSamples=${points.size}"

    fun sent(ssrc: Long, sequence: Int, bytes: Int, nowUs: Long) {
        val key = ssrc to sequence
        // A retry's later send time must not replace the original time.
        if (sent[key]?.let { nowUs - it.atUs < 5_000_000 } != true) sent[key] = Sent(nowUs, bytes + 28)
        while (sent.size > 8192 || sent.values.firstOrNull()?.let { nowUs - it.atUs > 5_000_000 } == true) sent.remove(sent.keys.first())
    }
    fun feedback(packet: RtcpPacket.Congestion, nowUs: Long): PacketTiming? {
        reports++
        val report = reportAnchor?.let { unwrapRtp(packet.reportTimestamp, it, 32) } ?: packet.reportTimestamp
        if (reportAnchor?.let { report < it } == true) { staleReports++; return null }
        reportAnchor = report
        val received = mutableListOf<Point>()
        packet.blocks.forEach { block -> block.metrics.forEachIndexed { index, metric ->
            if (metric and 0x8000 != 0 && metric and 0x1fff < 0x1ffe) {
                val item = sent[block.ssrc to ((block.beginSequence + index) and 65535)]
                if (item == null || nowUs - item.atUs !in 0..5_000_000) historyMisses++
                else if (!item.received) {
                    item.received = true
                    newAcks++; lastAckAtUs = nowUs
                    if (item.atUs < observeAfterUs) boundaryAcks++
                    else received += Point(item.atUs, report * 1_000_000 / 65536 - (metric and 0x1fff) * 1_000_000L / 1024, item.bytes)
                }
            }
        } }
        if (received.isEmpty()) { emptyReports++; return null }
        received.sortBy { it.send }
        newestAcknowledgedUs = maxOf(newestAcknowledgedUs, received.last().send)
        received.forEach { point ->
            points += point
            // A scene-change packet train can verify capacity even when the surrounding
            // desktop is mostly idle. Both send and receive spans must cover at least 50ms;
            // ACK/Wi-Fi compression can never inflate this above the actual offered rate.
            val last = trainLast
            if (last == null || point.send - last.send !in 0..5_000 || point.receive < last.receive - 2_000) {
                trainFirst = point; trainBytes = 0; trainPackets = 1
            } else { trainBytes += point.bytes; trainPackets++ }
            trainLast = point
            val first = requireNotNull(trainFirst)
            val sendSpan = point.send - first.send
            val receiveSpan = point.receive - first.receive
            if (trainPackets >= 32 && sendSpan >= 50_000 && receiveSpan >= 50_000) {
                deliveryBps = trainBytes * 8_000_000 / maxOf(sendSpan, receiveSpan)
                deliveryLastSentUs = point.send
            }
            // Group tightly paced packets; regression should see frame/packet-group timing,
            // not sub-millisecond ATO quantization or Wi-Fi packet compression.
            if (point.send - lastGroupUs >= 5_000) {
                val old = previous
                if (old != null && point.send > old.send && point.receive >= old.receive && point.send - old.send < 500_000) {
                    accumulated += ((point.receive - old.receive) - (point.send - old.send)).coerceIn(-100_000, 100_000) / 1000.0
                    smoothed = .9 * smoothed + .1 * accumulated
                    trend += point.send / 1000.0 to smoothed
                    while (trend.size > 20) trend.removeFirst()
                } else if (old != null) { trend.clear(); accumulated = 0.0; smoothed = 0.0 }
                previous = point; lastGroupUs = point.send
                baseline += nowUs to (point.receive - point.send)
            }
        }
        // Measure 500ms of acknowledged traffic, not its age when feedback arrives.
        // A delayed report can still describe delivery accurately. Reordered acknowledgments
        // may append older points; remove those too without moving the window backwards.
        points.removeAll { newestAcknowledgedUs - it.send > 500_000 }
        while (points.size > 2048) points.removeFirst()
        while (baseline.size > 2048 || baseline.firstOrNull()?.let { nowUs - it.first > 10_000_000 } == true) baseline.removeFirst()
        val meanX = trend.map { it.first }.average()
        val meanY = trend.map { it.second }.average()
        val variance = trend.sumOf { (it.first - meanX) * (it.first - meanX) }
        val slope = if (trend.size < 5 || variance < .001) 0.0 else trend.sumOf { (it.first - meanX) * (it.second - meanY) } / variance
        val span = if (points.size > 1) points.maxOf { it.receive } - points.minOf { it.receive } else 0
        val rate = if (span >= 50_000) (points.sumOf { it.bytes.toLong() } - points.first().bytes) * 8_000_000 / span else 0
        val firstSend = points.minOfOrNull { it.send } ?: 0
        val lastSend = points.maxOfOrNull { it.send } ?: firstSend
        val sendSpan = lastSend - firstSend
        val offered = if (sendSpan >= 50_000 && sent.values.firstOrNull()?.let { firstSend >= it.atUs } == true) {
            val bytes = sent.values.sumOf { if (it.atUs in firstSend..lastSend) it.bytes.toLong() else 0L }
            (bytes - points.first().bytes).coerceAtLeast(0) * 8_000_000 / sendSpan
        } else 0L
        val midpoint = firstSend + (lastSend - firstSend) / 2
        var count = 0; var early = 0; var late = 0
        points.forEach {
            val offset = it.receive - it.send
            offsets[count++] = offset
            if (it.send <= midpoint) earlyOffsets[early++] = offset else lateOffsets[late++] = offset
        }
        fun percentile(values: LongArray, size: Int, p: Int): Long {
            if (size == 0) return 0
            java.util.Arrays.sort(values, 0, size)
            return values[(size - 1) * p / 100]
        }
        val current = percentile(offsets, count, 50)
        val jitter = (percentile(offsets, count, 95) - current).coerceAtLeast(0)
        val growth = if (early > 0 && late > 0) percentile(lateOffsets, late, 50) - percentile(earlyOffsets, early, 50) else 0
        return PacketTiming(slope, (current - (baseline.minOfOrNull { it.second } ?: current)).coerceAtLeast(0), rate, points.size,
            points.minOfOrNull { it.send } ?: Long.MIN_VALUE, received.maxOf { it.send },
            if (deliveryLastSentUs != Long.MIN_VALUE && newestAcknowledgedUs - deliveryLastSentUs < 500_000) deliveryBps else 0,
            deliveryLastSentUs, jitter, growth, sendSpan, offered)
    }
}
