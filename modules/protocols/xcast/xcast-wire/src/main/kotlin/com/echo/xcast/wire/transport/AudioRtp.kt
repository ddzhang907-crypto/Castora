package com.echo.xcast.wire.transport

import com.echo.xcast.wire.AudioCodec
import com.echo.xcast.wire.adaptive.LocalOutputDelay
import com.echo.xcast.wire.int

import java.nio.ByteBuffer
import java.util.TreeMap

/** RFC3640 AAC-hbr: one raw AAC AU, sizeLength=13, indexLength=3, no ADTS. */
data class AudioRtp(val sequence: Int, val timestamp: Long, val ssrc: Long, val payload: ByteArray,
    val codec: AudioCodec = AudioCodec.AAC) {
    fun bytes(): ByteArray {
        require(payload.size in 1..MAX_AU)
        return ByteBuffer.allocate((if (codec == AudioCodec.AAC) 16 else 12) + payload.size).apply {
            put(0x80.toByte()); put((0x80 or codec.payloadType).toByte()); putShort(sequence.toShort())
            putInt(timestamp.toInt()); putInt(ssrc.toInt())
            if (codec == AudioCodec.AAC) { putShort(16); putShort((payload.size shl 3).toShort()) }
            put(payload)
        }.array()
    }
    companion object {
        const val MAX_AU = 1184
        fun parse(data: ByteArray, size: Int = data.size): AudioRtp? {
            if (size !in 13..1200 || size > data.size || data[0].toInt() and 255 != 128) return null
            val codec = AudioCodec.entries.firstOrNull { it.payloadType == data[1].toInt() and 127 } ?: return null
            if (codec == AudioCodec.AAC && data[1].toInt() and 128 == 0) return null
            if (codec == AudioCodec.AAC && size < 17 || codec == AudioCodec.OPUS && size - 12 > MAX_AU) return null
            val input = ByteBuffer.wrap(data, 0, size).apply { position(2) }
            val sequence = input.short.toInt() and 65535
            val timestamp = input.int.toLong() and 0xffff_ffffL
            val ssrc = input.int.toLong() and 0xffff_ffffL
            if (codec == AudioCodec.AAC) {
                if (input.short.toInt() != 16) return null
                val header = input.short.toInt() and 65535
                if (header and 7 != 0 || header ushr 3 != size - 16) return null
            }
            return AudioRtp(sequence, timestamp, ssrc, data.copyOfRange(input.position(), size), codec)
        }
    }
}

data class QueuedAudio(val packet: AudioRtp, val sequence: Long, val receivedUs: Long, val discontinuity: Boolean)

/** Independent audio sequence space. Missing AUs never wait for video or request an IDR. */
class AudioSampleQueue(private val ssrc: Long, private val codec: AudioCodec = AudioCodec.AAC,
    private val tolerateBursts: Boolean = false) {
    private val outputDelay = LocalOutputDelay()
    fun setOutputDelayBudgetUs(additionalUs: Long, nowUs: Long) = outputDelay.update(additionalUs, nowUs)
    private val packets = TreeMap<Long, QueuedAudio>()
    private var expected: Long? = null
    private var gap = false
    private var reorderUs = 5_000L
    private var ordered = 0
    var received = 0L; private set
    var dropped = 0L; private set
    val size get() = packets.size
    fun offer(packet: AudioRtp, nowUs: Long) {
        if (packet.ssrc != ssrc || packet.codec != codec) return
        val next = expected ?: packet.sequence.toLong().also { expected = it }
        val sequence = unwrapRtp(packet.sequence.toLong(), next, 16)
        if (sequence < next || packets.containsKey(sequence)) return
        if (codec == AudioCodec.OPUS) {
            val later = packets.firstEntry()?.value
            if (sequence == next && later != null && later.sequence > next) {
                reorderUs = maxOf(reorderUs, nowUs - later.receivedUs + 2_000).coerceIn(5_000, 15_000)
                ordered = 0
            } else if (sequence == next && ++ordered >= 100) {
                reorderUs = (reorderUs - 1_000).coerceAtLeast(5_000); ordered = 0
            }
        }
        received++
        expire(nowUs)
        packets[sequence] = QueuedAudio(packet, sequence, nowUs, false)
        val maxPackets = if (tolerateBursts) 48 else 6 + (outputDelay.value(nowUs) / 5_000).toInt()
        while (packets.size > maxPackets) { packets.pollFirstEntry(); dropped++; gap = true }
    }
    private fun expire(nowUs: Long) {
        val before = packets.size
        val maxAgeUs = (if (tolerateBursts) 300_000 else if (codec == AudioCodec.OPUS) 40_000 else 100_000) + outputDelay.value(nowUs)
        packets.values.removeAll { nowUs - it.receivedUs > maxAgeUs }
        if (packets.size < before) { dropped += before - packets.size; gap = true }
    }
    fun peek(nowUs: Long): QueuedAudio? {
        expire(nowUs)
        val first = packets.firstEntry()?.value ?: return null
        if (first.sequence != expected && nowUs - first.receivedUs < if (codec == AudioCodec.OPUS) reorderUs else 20_000) return null
        return first.copy(discontinuity = gap || first.sequence != expected)
    }
    fun remove(sample: QueuedAudio) {
        check(packets.remove(sample.sequence) != null)
        expected = sample.sequence + 1; gap = false
    }
    fun clear() { packets.clear() }
}
