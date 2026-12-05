package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.int

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Waiting is a ceiling, never a playout delay. Complete frames leave immediately. */
enum class TransportBudget(val assemblyUs: Long, val receiverUs: Long) {
    NORMAL(150_000, 400_000), TOLERANT(400_000, 800_000), WEAK(800_000, 1_500_000);

    fun sendUs(jitterUs: Long) = assemblyUs - jitterUs.coerceIn(5_000, 100_000)
    val repairUs get() = minOf(assemblyUs + 100_000, receiverUs)
}

data class TransportBudgetRequest(val generation: Int, val revision: Int, val budget: TransportBudget) {
    init { require(generation > 0 && revision > 0) }
    fun json() = buildJsonObject {
        put("generation", generation); put("revision", revision); put("profile", budget.ordinal)
    }
    companion object {
        fun parse(body: JsonObject) = TransportBudgetRequest(body.int("generation", 1..Int.MAX_VALUE),
            body.int("revision", 1..Int.MAX_VALUE), TransportBudget.entries[body.int("profile", 0..2)])
    }
}

/** Fixed storage; sampling does not allocate. Sorting happens only at the 200ms control cadence. */
class TransportWindow(private val capacity: Int = 256, private val horizonUs: Long = 2_000_000) {
    private val at = LongArray(capacity) { Long.MIN_VALUE / 2 }
    private val values = LongArray(capacity)
    private val scratch = LongArray(capacity)
    private var cursor = 0
    fun add(nowUs: Long, value: Long) { at[cursor] = nowUs; values[cursor] = value; cursor = (cursor + 1) % capacity }
    fun percentile(nowUs: Long, percentile: Int): Long {
        var count = 0
        for (i in at.indices) if (nowUs - at[i] in 0..horizonUs) scratch[count++] = values[i]
        if (count == 0) return 0
        java.util.Arrays.sort(scratch, 0, count)
        return scratch[((count - 1) * percentile / 100).coerceIn(0, count - 1)]
    }
}

/** Cumulative counters scoped to a CONFIG generation, separate from RTP packet loss. */
data class TransportHealth(val revision: Int, val budget: TransportBudget, val assemblyP95Us: Long,
    val latePackets: Long, val expiredFrames: Long, val gapFrames: Long, val admissionRejects: Long,
    val recoveries: Long, val graceFrames: Long)

class AdaptiveTransportPolicy {
    private var healthySinceUs: Long? = null
    fun select(current: TransportBudget, nowUs: Long, assemblyUs: Long, sendUs: Long,
        jitterUs: Long, healthy: Boolean, pressure: Boolean): TransportBudget {
        val required = maxOf(80_000, assemblyUs + 20_000, sendUs + jitterUs + 20_000)
        val wanted = TransportBudget.entries.firstOrNull { it.assemblyUs >= required } ?: TransportBudget.WEAK
        if (wanted.ordinal > current.ordinal) { healthySinceUs = null; return wanted }
        if (!healthy || pressure || wanted.ordinal >= current.ordinal) { healthySinceUs = null; return current }
        val since = healthySinceUs ?: nowUs.also { healthySinceUs = it }
        if (nowUs - since < 10_000_000) return current
        healthySinceUs = nowUs
        return TransportBudget.entries[current.ordinal - 1]
    }
}
