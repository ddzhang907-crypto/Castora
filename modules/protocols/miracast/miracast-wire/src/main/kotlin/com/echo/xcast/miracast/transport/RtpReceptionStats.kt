package com.echo.xcast.miracast.transport

import java.util.TreeMap
import kotlin.math.abs

/** RFC 3550 network counters. Local queue eviction never changes these counters. */
class RtpReceptionStats {
    data class Report(val ssrc: Long, val fractionLost: Int, val lost: Long, val highest: Long,
        val jitter: Long, val lsr: Long, val dlsr: Long)
    private var source: Long? = null
    private var base = 0L
    private var highest = 0L
    private var received = 0L
    private var priorExpected = 0L
    private var priorReceived = 0L
    private var timestamp: Long? = null
    private var arrival = 0L
    private var jitter = 0.0
    private var lsr = 0L
    private var srAt: Long? = null
    @Synchronized fun reset(ssrc: Long, sequence: Long) {
        source = ssrc; base = sequence; highest = sequence; received = 0
        priorExpected = 0; priorReceived = 0; timestamp = null; jitter = 0.0; lsr = 0; srAt = null
    }
    @Synchronized fun receive(sequence: Long, stamp: Long, nowUs: Long) {
        highest = maxOf(highest, sequence); received++
        timestamp?.let { previous ->
            // Signed modular subtraction handles the 32-bit 90 kHz timestamp wrap.
            val delta = (stamp - previous).toInt().toLong()
            val variation = abs((nowUs - arrival) * 0.09 - delta)
            jitter += (variation - jitter) / 16.0
        }
        timestamp = stamp; arrival = nowUs
    }
    @Synchronized fun waitUs(): Long = (10_000 + jitter / 0.09 * 2).toLong().coerceIn(10_000, 30_000)
    @Synchronized fun source(): Long? = source
    @Synchronized fun senderReport(ssrc: Long, ntpMiddle: Long, nowUs: Long) {
        if (source == ssrc) { lsr = ntpMiddle; srAt = nowUs }
    }
    @Synchronized fun report(nowUs: Long): Report? {
        val ssrc = source ?: return null
        val expected = highest - base + 1
        val interval = expected - priorExpected
        val missing = interval - (received - priorReceived)
        val fraction = if (interval > 0 && missing > 0) (missing * 256 / interval).coerceAtMost(255).toInt() else 0
        priorExpected = expected; priorReceived = received
        return Report(ssrc, fraction, (expected - received).coerceIn(-0x800000, 0x7fffff), highest,
            jitter.toLong(), lsr, srAt?.let { ((nowUs - it).coerceAtLeast(0) * 65536 / 1_000_000).coerceAtMost(0xffffffffL) } ?: 0)
    }
}

/** Fixed deadline per hole. Only out-of-order data waits; continuous traffic is immediate. */
