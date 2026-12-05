package com.echo.xcast.miracast.source

/** Producer threads copy before offer; only complete AUs are discarded before mux/sequence assignment. */
class AccessUnitQueue(private val maxBytes: Int = 8 * 1024 * 1024, private val maxAgeUs: Long = 500_000) {
    private data class Entry(val unit: EncodedAccessUnit, val enqueuedUs: Long)
    private val queue = ArrayDeque<Entry>()
    private var bytes = 0
    private var waitingIdr = true
    @Volatile var dropped = 0L; private set
    @Volatile var needsIdr = false; private set
    @Synchronized fun offer(unit: EncodedAccessUnit, nowUs: Long): Boolean {
        expire(nowUs)
        if (unit.bytes.size > maxBytes) { dropped++; needsIdr = true; waitingIdr = true; return false }
        if (bytes + unit.bytes.size > maxBytes) discardVideo()
        while (bytes + unit.bytes.size > maxBytes && queue.isNotEmpty()) removeFirst()
        if (unit.track == Track.VIDEO) {
            if (waitingIdr && !unit.keyFrame) { dropped++; needsIdr = true; return false }
            if (unit.keyFrame) { waitingIdr = false; needsIdr = false }
        }
        queue.addLast(Entry(unit, nowUs)); bytes += unit.bytes.size
        return true
    }
    @Synchronized fun poll(nowUs: Long): EncodedAccessUnit? {
        expire(nowUs)
        val entry = queue.removeFirstOrNull() ?: return null
        bytes -= entry.unit.bytes.size
        return entry.unit
    }
    @Synchronized fun clear() { queue.clear(); bytes = 0; waitingIdr = true; needsIdr = true }
    @Synchronized fun snapshot(): String = "units=${queue.size} bytes=$bytes dropped=$dropped waitingIdr=$waitingIdr"
    private fun expire(nowUs: Long) {
        if (queue.any { it.unit.track == Track.VIDEO && nowUs - it.enqueuedUs > maxAgeUs }) discardVideo()
        while (queue.firstOrNull()?.let { nowUs - it.enqueuedUs > maxAgeUs } == true) removeFirst()
    }
    private fun discardVideo() {
        val keep = queue.filter { it.unit.track != Track.VIDEO }
        dropped += queue.size - keep.size
        queue.clear(); queue.addAll(keep); bytes = keep.sumOf { it.unit.bytes.size }
        waitingIdr = true; needsIdr = true
    }
    private fun removeFirst() { bytes -= queue.removeFirst().unit.bytes.size; dropped++ }
}
