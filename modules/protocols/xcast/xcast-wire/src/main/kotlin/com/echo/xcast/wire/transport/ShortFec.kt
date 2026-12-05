package com.echo.xcast.wire.transport

import java.nio.ByteBuffer

/** Negotiated XCast XOR8, PT99, separate SSRC. Not advertised as interoperable RFC8627 FlexFEC.
 * Source RTP is sent immediately; only eight same-AU packets arriving within 10ms form a block.
 */
class ShortFecEncoder(private val ssrc: Long) {
    private val block = ArrayList<ByteArray>(8)
    private var began = 0L
    private var stamp = 0L
    private var next = 0
    private var sequence = 0
    fun offer(source: ByteArray, nowUs: Long): ByteArray? {
        val packet = VideoRtp.parse(source) ?: return null
        require(source.size <= SOURCE_MTU)
        if (block.isNotEmpty() && (nowUs - began > 10_000 || packet.timestamp != stamp || packet.sequence != next)) block.clear()
        if (block.isEmpty()) { began = nowUs; stamp = packet.timestamp }
        block += source; next = (packet.sequence + 1) and 65535
        if (block.size != 8) return null
        val length = block.maxOf { it.size }
        val parity = ByteArray(length)
        var sizeXor = 0
        block.forEach { data -> sizeXor = sizeXor xor data.size; data.forEachIndexed { i, b -> parity[i] = (parity[i].toInt() xor b.toInt()).toByte() } }
        val result = ByteBuffer.allocate(28 + length).apply {
            put(0x80.toByte()); put(99); putShort((sequence++ and 65535).toShort()); putInt(stamp.toInt()); putInt(ssrc.toInt())
            putInt(0x58434631); putInt(packet.ssrc.toInt()); putShort(((next - 8) and 65535).toShort())
            put(8); put(0); putShort(sizeXor.toShort()); putShort(length.toShort()); put(parity)
        }.array()
        block.clear(); return result
    }
    fun clear() = block.clear()
    companion object { const val SOURCE_MTU = 1172 }
}

class ShortFecReceiver(private val mediaSsrc: Long, private val fecSsrc: Long) {
    private data class Repair(val begin: Int, val stamp: Long, val lengthXor: Int, val parity: ByteArray, val at: Long)
    private val sources = arrayOfNulls<VideoRtp>(512)
    private val sourceTimes = LongArray(512)
    private val repairs = ArrayDeque<Repair>()
    var recovered = 0L; private set
    fun source(bytes: ByteArray, nowUs: Long): List<ByteArray> {
        val packet = VideoRtp.parse(bytes) ?: return emptyList()
        return source(packet, nowUs)
    }
    /** Retains the already-owned immutable payload, never the reusable UDP buffer. */
    fun source(packet: VideoPacketView, nowUs: Long): List<ByteArray> {
        if (packet.ssrc != mediaSsrc) return emptyList()
        expire(nowUs)
        if (sourceAt(packet.sequence, nowUs) == null) remember(packet.retain(), nowUs)
        return recover(nowUs)
    }
    private fun sourceAt(sequence: Int, nowUs: Long): VideoRtp? = sources[sequence and 511]?.takeIf {
        it.sequence == sequence && nowUs - sourceTimes[sequence and 511] in 0..60_000
    }
    private fun remember(packet: VideoRtp, nowUs: Long) {
        sources[packet.sequence and 511] = packet; sourceTimes[packet.sequence and 511] = nowUs
    }
    fun repair(bytes: ByteArray, size: Int, nowUs: Long): List<ByteArray> {
        if (size !in 41..1200 || size > bytes.size || bytes[0].toInt() and 255 != 128 || bytes[1].toInt() and 255 != 99) return emptyList()
        val b = ByteBuffer.wrap(bytes, 0, size)
        if (b.getInt(8).toLong() and 0xffff_ffffL != fecSsrc || b.getInt(12) != 0x58434631 || b.getInt(16).toLong() and 0xffff_ffffL != mediaSsrc ||
            b.get(22).toInt() != 8 || b.get(23).toInt() != 0 || b.getShort(26).toInt() and 65535 != size - 28) return emptyList()
        expire(nowUs)
        if (repairs.size >= 32) repairs.removeFirst()
        repairs += Repair(b.getShort(20).toInt() and 65535, b.getInt(4).toLong() and 0xffff_ffffL,
            b.getShort(24).toInt() and 65535, bytes.copyOfRange(28, size), nowUs)
        return recover(nowUs)
    }
    private fun recover(nowUs: Long): List<ByteArray> {
        if (repairs.isEmpty()) return emptyList()
        val result = mutableListOf<ByteArray>()
        val iterator = repairs.iterator()
        while (iterator.hasNext()) {
            val repair = iterator.next()
            val sequences = (0..7).map { (repair.begin + it) and 65535 }
            val missing = sequences.filter { sourceAt(it, nowUs) == null }
            if (missing.isEmpty()) { iterator.remove(); continue }
            if (missing.size != 1) continue
            val parity = repair.parity.copyOf()
            var size = repair.lengthXor
            var valid = true
            sequences.filter { it != missing[0] }.forEach { seq ->
                // RTP is a strict, fixed 12-byte header. Reconstruction is byte-exact,
                // and is only needed when a repair actually has one missing source.
                val source = requireNotNull(sourceAt(seq, nowUs)).bytes()
                if (source.size > parity.size) valid = false
                else { size = size xor source.size; source.forEachIndexed { i, byte -> parity[i] = (parity[i].toInt() xor byte.toInt()).toByte() } }
            }
            iterator.remove()
            if (!valid || size !in 13..parity.size) continue
            val bytes = parity.copyOf(size)
            val packet = VideoRtp.parse(bytes) ?: continue
            if (packet.ssrc != mediaSsrc || packet.sequence != missing[0] || packet.timestamp != repair.stamp) continue
            remember(packet, nowUs); recovered++; result += bytes
        }
        return result
    }
    private fun expire(nowUs: Long) {
        // Source slots are bounded and expiry is checked on lookup, with a full sequence
        // check to reject ring collisions. No per-packet map scan or full datagram copy.
        while (repairs.firstOrNull()?.let { nowUs - it.at > 60_000 } == true) repairs.removeFirst()
    }
}

/** Repairs (FEC + NACK) together spend at most 15% of wire bytes; no idle credit accumulation. */
class RepairBudget {
    private var credit = 0.0
    private var at = Long.MIN_VALUE / 2
    fun source(bytes: Int, nowUs: Long) {
        if (nowUs - at > 250_000) credit = 0.0
        at = nowUs; credit = minOf(16_384.0, credit + (bytes + 28) * .15 / .85)
    }
    fun allow(bytes: Int, nowUs: Long): Boolean {
        if (nowUs - at > 250_000 || credit < bytes + 28) return false
        credit -= bytes + 28; return true
    }
}
