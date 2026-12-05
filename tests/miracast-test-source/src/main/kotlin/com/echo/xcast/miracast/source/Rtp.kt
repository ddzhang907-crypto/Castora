package com.echo.xcast.miracast.source

import java.util.Random

data class ScheduledPacket(val bytes: ByteArray, val dueUs: Long, val order: Long)
/** Decisions are indexed by original packet, independent of wall-clock scheduling jitter. */
class PacketFaults(private val plan: FaultPlan, private val originUs: Long) {
    private val random = Random(plan.seed)
    private var count = 0L
    private var order = 0L
    private var nextLinkUs = originUs
    var dropped = 0L; private set
    var duplicated = 0L; private set
    fun schedule(packet: ByteArray, nowUs: Long): List<ScheduledPacket> {
        count++
        val elapsedMs = (nowUs - originUs) / 1000
        val randomDrop = random.nextInt(100) < plan.dropPercent
        if (randomDrop || plan.dropEvery > 0 && count % plan.dropEvery == 0L ||
            plan.burstDurationMs > 0 && elapsedMs >= plan.burstAtMs && elapsedMs < plan.burstAtMs + plan.burstDurationMs) {
            dropped++; return emptyList()
        }
        var due = nowUs + plan.delayMs * 1000L
        if (plan.reorderEvery > 0 && count % plan.reorderEvery == 0L) due += 30_000
        fun scheduled(at: Long): ScheduledPacket {
            if (plan.bandwidthKbps > 0) {
                nextLinkUs = maxOf(nextLinkUs, at) + (packet.size + 28) * 8_000L / plan.bandwidthKbps
                return ScheduledPacket(packet, nextLinkUs, order++)
            }
            return ScheduledPacket(packet, at, order++)
        }
        return buildList {
            add(scheduled(due))
            if (plan.duplicateEvery > 0 && count % plan.duplicateEvery == 0L) { duplicated++; add(scheduled(due + 1000)) }
        }
    }
}
