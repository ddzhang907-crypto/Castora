package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportHealth

import java.nio.ByteBuffer

data class ReceptionReport(val ssrc: Long, val fractionLost: Int, val cumulativeLost: Int,
    val highestSequence: Long, val jitter: Long, val lastSr: Long, val delaySinceSr: Long)

sealed interface RtcpPacket {
    val ssrc: Long
    data class Sender(override val ssrc: Long, val ntp: Long, val timestamp: Long,
        val packets: Long, val octets: Long) : RtcpPacket
    data class Receiver(override val ssrc: Long, val reports: List<ReceptionReport>) : RtcpPacket
    data class Cname(override val ssrc: Long, val name: String) : RtcpPacket
    data class Nack(override val ssrc: Long, val mediaSsrc: Long, val sequences: List<Int>) : RtcpPacket
    data class Pli(override val ssrc: Long, val mediaSsrc: Long) : RtcpPacket
    data class App(override val ssrc: Long, val stats: NetworkFeedback) : RtcpPacket
    data class Ingress(override val ssrc: Long, val generation: Long, val sequence: Long, val pressure: ReceivePressure) : RtcpPacket
    data class Health(override val ssrc: Long, val generation: Long, val sequence: Long, val health: TransportHealth) : RtcpPacket
    data class Congestion(override val ssrc: Long, val blocks: List<CongestionBlock>, val reportTimestamp: Long) : RtcpPacket
}

/** RFC8888 packet metrics: null = not received, otherwise the complete R/ECN/ATO word. */
data class CongestionBlock(val ssrc: Long, val beginSequence: Int, val metrics: List<Int>)

/** All counters are window deltas. Playback window zero means unavailable, never a stalled decoder. */
data class NetworkFeedback(val generation: Long, val sequence: Long, val intervalMs: Long,
    val videoExpected: Long, val videoReceived: Long, val videoBytes: Long,
    val audioReceived: Long = 0, val audioBytes: Long = 0, val expiredAu: Long = 0,
    val receiveQueueUs: Long = 0, val decodeQueueUs: Long = 0, val decoded: Long = 0,
    val presented: Long = 0, val playbackWindowMs: Long = 0, val ingress: ReceivePressure? = null)

/** A separate, skippable APP packet keeps the original XCST v1 wire layout compatible. */
data class ReceivePressure(val kernelQueueUs: Long, val applicationQueueUs: Long,
    val droppedPackets: Long, val kernelTimestamps: Boolean) {
    val queueUs get() = kernelQueueUs + applicationQueueUs
}

/** RFC3550/4585 compound subset. Parse atomically: a malformed suffix invalidates the datagram. */
object Rtcp {
    fun isRtcp(data: ByteArray, size: Int) = size >= 2 && size <= data.size && (data[1].toInt() and 255) in 192..223
    fun compound(vararg packets: RtcpPacket): ByteArray = compound(packets.toList())
    fun compound(packets: List<RtcpPacket>): ByteArray {
        require(packets.firstOrNull() is RtcpPacket.Sender || packets.firstOrNull() is RtcpPacket.Receiver)
        require(packets.any { it is RtcpPacket.Cname && it.ssrc == packets.first().ssrc })
        val bytes = packets.map(::encode)
        require(bytes.sumOf { it.size } <= 1200)
        return ByteBuffer.allocate(bytes.sumOf { it.size }).apply { bytes.forEach { put(it) } }.array()
    }

    fun parse(data: ByteArray, size: Int = data.size): List<RtcpPacket>? = runCatching {
        require(size in 8..1200 && size <= data.size && size % 4 == 0)
        val input = ByteBuffer.wrap(data, 0, size)
        val result = mutableListOf<RtcpPacket>()
        while (input.hasRemaining()) {
            require(input.remaining() >= 4)
            val start = input.position()
            val flags = input.get().toInt() and 255
            require(flags and 0xe0 == 0x80) // V2, no padding in this negotiated subset
            val count = flags and 31
            val type = input.get().toInt() and 255
            val length = ((input.short.toInt() and 65535) + 1) * 4
            require(length >= 8 && start + length <= size)
            if (start == 0) require(type == 200 || type == 201)
            val body = input.slice().apply { limit(length - 4) }
            val ssrc = body.uint()
            require(ssrc != 0L)
            when (type) {
                200 -> {
                    require(count == 0 && length == 28)
                    result += RtcpPacket.Sender(ssrc, body.long, body.uint(), body.uint(), body.uint())
                }
                201 -> {
                    require(length == 8 + count * 24)
                    val reports = List(count) {
                        val source = body.uint(); val lost = body.int
                        ReceptionReport(source, lost ushr 24, (lost shl 8) shr 8,
                            body.uint(), body.uint(), body.uint(), body.uint())
                    }
                    result += RtcpPacket.Receiver(ssrc, reports)
                }
                202 -> {
                    require(count == 1 && body.remaining() >= 4 && body.get().toInt() == 1)
                    val n = body.get().toInt() and 255
                    require(n in 1..255 && body.remaining() > n)
                    val name = ByteArray(n).also { body.get(it) }
                    require(body.get().toInt() == 0)
                    while (body.hasRemaining()) require(body.get().toInt() == 0)
                    result += RtcpPacket.Cname(ssrc, WireCodec.utf8(name))
                }
                205 -> {
                    if (count == 11) {
                        require(length >= 12)
                        val blocks = mutableListOf<CongestionBlock>()
                        while (body.remaining() > 4) {
                            require(body.remaining() >= 12 && blocks.size < 8)
                            val source = body.uint(); require(source != 0L)
                            val begin = body.short.toInt() and 65535
                            val n = body.short.toInt() and 65535
                            require(n <= 16384 && body.remaining() >= n * 2 + (n % 2) * 2 + 4)
                            val metrics = List(n) { body.short.toInt() and 65535 }
                            if (n % 2 != 0) require(body.short.toInt() == 0)
                            blocks += CongestionBlock(source, begin, metrics)
                        }
                        require(body.remaining() == 4)
                        result += RtcpPacket.Congestion(ssrc, blocks, body.uint())
                    } else {
                    require(count == 1 && length >= 16)
                    val media = body.uint()
                    val sequences = mutableListOf<Int>()
                    while (body.hasRemaining()) {
                        val pid = body.short.toInt() and 65535; val mask = body.short.toInt() and 65535
                        sequences += pid
                        for (bit in 0..15) if (mask and (1 shl bit) != 0) sequences += (pid + bit + 1) and 65535
                    }
                    require(sequences.size <= 256)
                    result += RtcpPacket.Nack(ssrc, media, sequences.distinct())
                    }
                }
                206 -> { require(count == 1 && length == 12); result += RtcpPacket.Pli(ssrc, body.uint()) }
                204 -> {
                    require(length >= 12)
                    val name = body.int
                    if (name == 0x58435354 && count == 0 && body.remaining() >= 4) {
                        val version = body.uint()
                        if (version == 1L) {
                            require(length == 72)
                            val v = LongArray(14) { body.uint() }
                            require(v[0] in 1..Int.MAX_VALUE.toLong() && v[2] in 1..10_000 && v[13] <= 10_000)
                            result += RtcpPacket.App(ssrc, NetworkFeedback(v[0], v[1], v[2], v[3], v[4], v[5],
                                v[6], v[7], v[8], v[9], v[10], v[11], v[12], v[13]))
                        }
                    } else if (name == 0x58435448 && count == 0 && body.remaining() >= 4) {
                        if (body.uint() == 1L) {
                            require(length == 60)
                            val v = LongArray(11) { body.uint() }
                            require(v[0] in 1..Int.MAX_VALUE.toLong() && v[2] <= Int.MAX_VALUE && v[3] in 0..2 && v[4] <= 500_000)
                            result += RtcpPacket.Health(ssrc, v[0], v[1], TransportHealth(v[2].toInt(), TransportBudget.entries[v[3].toInt()],
                                v[4], v[5], v[6], v[7], v[8], v[9], v[10]))
                        }
                    } else if (name == 0x58435258 && count == 0 && body.remaining() >= 4) {
                        if (body.uint() == 1L) {
                            require(length == 40)
                            val generation = body.uint(); val sequence = body.uint()
                            val kernel = body.uint(); val application = body.uint(); val drops = body.uint(); val flags = body.uint()
                            require(generation in 1..Int.MAX_VALUE.toLong() && flags in 0..1)
                            result += RtcpPacket.Ingress(ssrc, generation, sequence, ReceivePressure(kernel, application, drops, flags == 1L))
                        }
                    }
                }
                else -> error("Unsupported RTCP packet")
            }
            input.position(start + length)
        }
        require(result.firstOrNull() is RtcpPacket.Sender || result.firstOrNull() is RtcpPacket.Receiver)
        require(result.any { it is RtcpPacket.Cname && it.ssrc == result.first().ssrc })
        result
    }.getOrNull()

    private fun encode(packet: RtcpPacket): ByteArray {
        fun buffer(type: Int, count: Int, length: Int) = ByteBuffer.allocate(length).apply {
            put((128 or count).toByte()); put(type.toByte()); putShort((length / 4 - 1).toShort()); putInt(packet.ssrc.toInt())
        }
        return when (packet) {
            is RtcpPacket.Sender -> buffer(200, 0, 28).apply {
                putLong(packet.ntp); putInt(packet.timestamp.toInt()); putInt(packet.packets.toInt()); putInt(packet.octets.toInt())
            }
            is RtcpPacket.Receiver -> {
                require(packet.reports.size <= 2)
                buffer(201, packet.reports.size, 8 + packet.reports.size * 24).apply {
                    packet.reports.forEach {
                        putInt(it.ssrc.toInt()); putInt((it.fractionLost shl 24) or (it.cumulativeLost and 0xffffff))
                        putInt(it.highestSequence.toInt()); putInt(it.jitter.toInt()); putInt(it.lastSr.toInt()); putInt(it.delaySinceSr.toInt())
                    }
                }
            }
            is RtcpPacket.Cname -> {
                val name = packet.name.toByteArray(Charsets.UTF_8); require(name.size in 1..255)
                buffer(202, 1, (11 + name.size + 3) / 4 * 4).apply { put(1); put(name.size.toByte()); put(name); put(0) }
            }
            is RtcpPacket.Pli -> buffer(206, 1, 12).apply { putInt(packet.mediaSsrc.toInt()) }
            is RtcpPacket.Nack -> {
                require(packet.sequences.isNotEmpty() && packet.sequences.size <= 256)
                val pending = packet.sequences.distinct().toMutableSet()
                val entries = mutableListOf<Pair<Int, Int>>()
                while (pending.isNotEmpty()) {
                    val pid = pending.first(); require(pid in 0..65535); pending.remove(pid)
                    var mask = 0
                    for (bit in 0..15) if (pending.remove((pid + bit + 1) and 65535)) mask = mask or (1 shl bit)
                    entries += pid to mask
                }
                buffer(205, 1, 12 + entries.size * 4).apply {
                    putInt(packet.mediaSsrc.toInt()); entries.forEach { putShort(it.first.toShort()); putShort(it.second.toShort()) }
                }
            }
            is RtcpPacket.App -> buffer(204, 0, 72).apply {
                putInt(0x58435354); putInt(1)
                with(packet.stats) {
                    listOf(generation, sequence, intervalMs, videoExpected, videoReceived, videoBytes, audioReceived,
                        audioBytes, expiredAu, receiveQueueUs, decodeQueueUs, decoded, presented, playbackWindowMs)
                        .forEach { require(it in 0..0xffff_ffffL); putInt(it.toInt()) }
                }
            }
            is RtcpPacket.Congestion -> {
                require(packet.blocks.size <= 8 && packet.reportTimestamp in 0..0xffff_ffffL)
                val size = 12 + packet.blocks.sumOf { 8 + (it.metrics.size + 1) / 2 * 4 }
                require(size <= 1200)
                buffer(205, 11, size).apply {
                    packet.blocks.forEach {
                        require(it.ssrc in 1..0xffff_ffffL && it.beginSequence in 0..65535 && it.metrics.size <= 16384)
                        putInt(it.ssrc.toInt()); putShort(it.beginSequence.toShort()); putShort(it.metrics.size.toShort())
                        it.metrics.forEach { metric -> require(metric in 0..65535); putShort(metric.toShort()) }
                        if (it.metrics.size % 2 != 0) putShort(0)
                    }
                    putInt(packet.reportTimestamp.toInt())
                }
            }
            is RtcpPacket.Ingress -> buffer(204, 0, 40).apply {
                putInt(0x58435258); putInt(1)
                with(packet) {
                    listOf(generation, sequence, pressure.kernelQueueUs, pressure.applicationQueueUs,
                        pressure.droppedPackets, if (pressure.kernelTimestamps) 1L else 0L)
                        .forEach { require(it in 0..0xffff_ffffL); putInt(it.toInt()) }
                }
            }
            is RtcpPacket.Health -> buffer(204, 0, 60).apply {
                putInt(0x58435448); putInt(1)
                with(packet) {
                    listOf(generation, sequence, health.revision.toLong(), health.budget.ordinal.toLong(), health.assemblyP95Us,
                        health.latePackets, health.expiredFrames, health.gapFrames, health.admissionRejects, health.recoveries, health.graceFrames)
                        .forEach { require(it in 0..0xffff_ffffL); putInt(it.toInt()) }
                }
            }
        }.array()
    }
    private fun ByteBuffer.uint() = int.toLong() and 0xffff_ffffL
}

/** Wall time is anchored once; all subsequent NTP values advance on the injected monotonic clock. */
class SenderClock(private val originUs: Long, wallTimeMs: Long) {
    private val seconds = wallTimeMs / 1000 + 2_208_988_800L
    private val micros = wallTimeMs % 1000 * 1000
    fun ntp(nowUs: Long): Long {
        val elapsed = micros + (nowUs - originUs).coerceAtLeast(0)
        return ((seconds + elapsed / 1_000_000) shl 32) or ((elapsed % 1_000_000 shl 32) / 1_000_000)
    }
}

class RttTracker {
    private val sent = LinkedHashMap<Long, Long>()
    fun sent(ntp: Long, nowUs: Long) { sent[(ntp ushr 16) and 0xffff_ffffL] = nowUs; while (sent.size > 32) sent.remove(sent.keys.first()) }
    fun receive(report: ReceptionReport, nowUs: Long): Long? {
        if (report.lastSr == 0L) return null
        val at = sent[report.lastSr] ?: return null
        val result = nowUs - at - report.delaySinceSr * 1_000_000 / 65536
        return result.takeIf { it in 0..2_000_000 && nowUs - at <= 10_000_000 }
    }
}
