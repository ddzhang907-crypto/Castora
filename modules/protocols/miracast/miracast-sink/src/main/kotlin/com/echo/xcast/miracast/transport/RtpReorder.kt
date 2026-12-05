package com.echo.xcast.miracast.transport

import java.util.TreeMap
import kotlin.math.abs

class RtpReorder(
    private val output: (RtpPacket, Long) -> Unit,
    private val lost: () -> Unit,
    val stats: RtpReceptionStats = RtpReceptionStats(),
    private val reset: () -> Unit = lost,
) {
    private data class Waiting(val packet: RtpPacket, val received: Long, val reordered: Boolean)
    private val pending = TreeMap<Long, Waiting>()
    private val seen = LinkedHashSet<Long>()
    private val retired = linkedMapOf<Long, Long>()
    private var next: Long? = null
    private var ssrc: Long? = null
    private var deadline: Long? = null
    private var bytes = 0
    private var restartSequence: Int? = null
    var highest = 0L; private set
    var received = 0L; private set
    var loss = 0L; private set
    var diagnosticEpoch = 0L; private set
    var duplicates = 0L; private set
    var late = 0L; private set
    var recovered = 0L; private set
    var peak = 0; private set
    var waitedUs = 0L; private set
    var direct = 0L; private set
    var retained = 0L; private set
    fun accept(packet: RtpPacket, nowUs: Long) {
        if (ssrc != packet.ssrc) {
            retired.entries.removeAll { nowUs - it.value >= 2_000_000 }
            if (packet.ssrc in retired) return
            ssrc?.let { retired[it] = nowUs; reset() }
            while (retired.size > 8) retired.remove(retired.keys.first())
            pending.clear(); seen.clear(); bytes = 0; deadline = null; next = null
            highest = packet.sequence.toLong(); received = 0; loss = 0
            duplicates = 0; late = 0; recovered = 0; peak = 0; waitedUs = 0
            direct = 0; retained = 0
            ssrc = packet.ssrc; stats.reset(packet.ssrc, highest)
            diagnosticEpoch++
        }
        if (deadline?.let { nowUs >= it } == true) drain(nowUs)
        val expected = next ?: packet.sequence.toLong().also { next = it }
        val delta = ((packet.sequence - (expected.toInt() and 65535) + 32768) and 65535) - 32768
        var extended = expected + delta
        if (delta !in -2048..3000) {
            // Two sequential packets confirm a sender restart; one stray sequence cannot wipe playback.
            if (restartSequence != packet.sequence) { restartSequence = (packet.sequence + 1) and 65535; return }
            pending.clear(); seen.clear(); bytes = 0; deadline = null
            extended = packet.sequence.toLong(); next = extended; highest = extended
            received = 0; loss = 0; stats.reset(packet.ssrc, extended); reset()
            diagnosticEpoch++
        }
        restartSequence = null
        stats.receive(extended, packet.timestamp, nowUs)
        received++; highest = maxOf(highest, extended)
        if (!seen.add(extended)) { duplicates++; return }
        if (seen.size > 2048) seen.remove(seen.first())
        if (extended < requireNotNull(next)) { late++; return }
        if (extended == next) {
            // The common path never allocates a Waiting/TreeMap node or retains a socket buffer.
            next = extended + 1
            direct++
            output(packet, nowUs)
            if (pending.isEmpty() || pending.firstKey() == next) deadline = null
            drain(nowUs)
            return
        }
        pending[extended] = Waiting(packet.retain(), nowUs, true)
        retained++
        bytes += packet.length; peak = maxOf(peak, pending.size)
        drain(nowUs)
    }
    fun drain(nowUs: Long) {
        while (pending.isNotEmpty()) {
            val expected = requireNotNull(next)
            val first = requireNotNull(pending.firstEntry())
            if (first.key != expected) {
                val expires = deadline ?: (pending.values.minOf { it.received } + stats.waitUs()).also { deadline = it }
                if (pending.size < MAX_PACKETS && bytes < MAX_BYTES && nowUs < expires) return
                loss += first.key - expected; next = first.key; deadline = null; lost()
            }
            val entry = requireNotNull(pending.pollFirstEntry())
            val value = entry.value
            bytes -= value.packet.length; next = entry.key + 1
            if (value.reordered) recovered++
            waitedUs += (nowUs - value.received).coerceAtLeast(0)
            output(value.packet, value.received)
            // A new hole has its own deadline; arrivals never extend an existing hole.
            if (pending.isEmpty() || pending.firstKey() == next) deadline = null
        }
        deadline = null
    }
    companion object { const val MAX_PACKETS = 64; const val MAX_BYTES = 512 * 1024 }
}
