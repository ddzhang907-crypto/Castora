package com.echo.xcast.wire.transport

import com.echo.xcast.wire.HevcParameters
import com.echo.xcast.wire.int
import com.echo.xcast.wire.uint

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Borrowed views live only for one receive call. Retain before storing across calls. */
interface VideoPacketView {
    val payloadType: Int get() = 96
    val sequence: Int
    val timestamp: Long
    val ssrc: Long
    val marker: Boolean
    val data: ByteArray
    val payloadOffset: Int
    val payloadSize: Int
    fun retain(): VideoRtp
    fun payloadByte(index: Int): Byte = data[payloadOffset + index]
}

private class BorrowedVideoPacket(override val sequence: Int, override val timestamp: Long,
    override val ssrc: Long, override val marker: Boolean, override val data: ByteArray,
    override val payloadSize: Int, override val payloadType: Int) : VideoPacketView {
    override val payloadOffset = 12
    private var retained: VideoRtp? = null
    override fun retain(): VideoRtp = retained ?: VideoRtp(sequence, timestamp, ssrc, marker,
        data.copyOfRange(payloadOffset, payloadOffset + payloadSize), payloadType).also { retained = it }
}

/** RTP headers exclude extensions/padding. HEVC AP is parsed only after extendedVideo negotiation. */
data class VideoRtp(override val sequence: Int, override val timestamp: Long, override val ssrc: Long,
    override val marker: Boolean, val payload: ByteArray, override val payloadType: Int = 96) : VideoPacketView {
    override val data get() = payload
    override val payloadOffset get() = 0
    override val payloadSize get() = payload.size
    override fun retain() = this
    fun bytes(): ByteArray = ByteBuffer.allocate(12 + payload.size).apply {
        put(0x80.toByte()); put((payloadType or if (marker) 128 else 0).toByte()); putShort(sequence.toShort())
        putInt(timestamp.toInt()); putInt(ssrc.toInt()); put(payload)
    }.array()

    companion object {
        const val MAX_DATAGRAM = 1200
        const val MAX_AU = 4 * 1024 * 1024
        fun parse(data: ByteArray, size: Int = data.size): VideoRtp? = parseView(data, size)?.retain()
        fun parseView(data: ByteArray, size: Int = data.size): VideoPacketView? {
            if (size !in 13..MAX_DATAGRAM || size > data.size || data[0].toInt() and 255 != 128 ||
                (data[1].toInt() and 127) != 96 && (data[1].toInt() and 127) != 100) return null
            fun uint(at: Int) = ((data[at].toLong() and 255) shl 24) or
                ((data[at + 1].toLong() and 255) shl 16) or ((data[at + 2].toLong() and 255) shl 8) or (data[at + 3].toLong() and 255)
            return BorrowedVideoPacket(((data[2].toInt() and 255) shl 8) or (data[3].toInt() and 255), uint(4), uint(8),
                data[1].toInt() and 128 != 0, data, size - 12, data[1].toInt() and 127)
        }
    }
}

/** A packet is emitted synchronously; callers can pace without materializing a second AU. */
class VideoPacketizer(private val ssrc: Long, sequence: Int, private val mtu: Int = VideoRtp.MAX_DATAGRAM,
    private val mime: String = "video/avc") {
    init { require(mtu in 256..VideoRtp.MAX_DATAGRAM) }
    var sequence = sequence and 65535
        private set
    /** Exact datagram count/bytes, including FU headers, RTP and IPv4/UDP headers. */
    fun wireSize(nals: List<ByteArray>): Pair<Int, Int> {
        var packets = 0
        var bytes = 0
        for (nal in nals) {
            if (nal.size <= mtu - 12) { packets++; bytes += nal.size + 12 + 28 }
            else {
                val header = if (mime == "video/hevc") 2 else 1
                val overhead = if (mime == "video/hevc") 15 else 14
                val count = (nal.size - header + mtu - overhead - 1) / (mtu - overhead)
                packets += count; bytes += nal.size - header + count * (overhead + 28)
            }
        }
        return packets to bytes
    }
    fun packetize(nals: List<ByteArray>, timestamp: Long, send: (ByteArray) -> Unit) {
        require(nals.isNotEmpty() && nals.sumOf { it.size.toLong() + 4 } <= VideoRtp.MAX_AU)
        nals.forEachIndexed { index, nal ->
            if (mime == "video/hevc") require(HevcParameters.type(nal) in 0..47)
            else require(nal.isNotEmpty() && nal[0].toInt() and 0x80 == 0 && nal[0].toInt() and 31 in 1..23)
            val lastNal = index == nals.lastIndex
            if (nal.size <= mtu - 12) emit(timestamp, lastNal, nal, send)
            else if (mime == "video/hevc") {
                var offset = 2
                while (offset < nal.size) {
                    val end = minOf(offset + mtu - 15, nal.size)
                    val fragment = ByteArray(3 + end - offset)
                    fragment[0] = ((nal[0].toInt() and 0x81) or (49 shl 1)).toByte()
                    fragment[1] = nal[1]
                    fragment[2] = (HevcParameters.type(nal) or (if (offset == 2) 128 else 0) or
                        (if (end == nal.size) 64 else 0)).toByte()
                    nal.copyInto(fragment, 3, offset, end)
                    emit(timestamp, lastNal && end == nal.size, fragment, send)
                    offset = end
                }
            } else {
                var offset = 1
                while (offset < nal.size) {
                    val end = minOf(offset + mtu - 14, nal.size)
                    val fragment = ByteArray(2 + end - offset)
                    fragment[0] = ((nal[0].toInt() and 0xe0) or 28).toByte()
                    fragment[1] = ((nal[0].toInt() and 31) or (if (offset == 1) 128 else 0) or
                        (if (end == nal.size) 64 else 0)).toByte()
                    nal.copyInto(fragment, 2, offset, end)
                    emit(timestamp, lastNal && end == nal.size, fragment, send)
                    offset = end
                }
            }
        }
    }
    private fun emit(timestamp: Long, marker: Boolean, data: ByteArray, send: (ByteArray) -> Unit) {
        send(VideoRtp(sequence, timestamp, ssrc, marker, data, if (mime == "video/hevc") 100 else 96).bytes())
        sequence = (sequence + 1) and 65535
    }
}

object AvcNals {
    /** Android output is Annex B or four-byte length prefixed. Raw SPS/PPS is also accepted. */
    fun split(bytes: ByteArray): List<ByteArray> {
        require(bytes.isNotEmpty() && bytes.size <= VideoRtp.MAX_AU)
        fun prefix(at: Int): Int = when {
            at + 3 <= bytes.size && bytes[at] == 0.toByte() && bytes[at + 1] == 0.toByte() && bytes[at + 2] == 1.toByte() -> 3
            at + 4 <= bytes.size && bytes[at] == 0.toByte() && bytes[at + 1] == 0.toByte() && bytes[at + 2] == 0.toByte() && bytes[at + 3] == 1.toByte() -> 4
            else -> 0
        }
        if (prefix(0) != 0) {
            val result = mutableListOf<ByteArray>()
            var start = prefix(0)
            var at = start
            while (at < bytes.size) {
                val length = prefix(at)
                if (length > 0) {
                    require(at > start); result += bytes.copyOfRange(start, at)
                    at += length; start = at
                } else at++
            }
            require(start < bytes.size); result += bytes.copyOfRange(start, bytes.size)
            return result
        }
        if (bytes[0].toInt() and 31 in 1..23) return listOf(bytes)
        val result = mutableListOf<ByteArray>()
        val input = ByteBuffer.wrap(bytes)
        while (input.hasRemaining()) {
            require(input.remaining() >= 4)
            val size = input.int
            require(size in 1..input.remaining())
            result += ByteArray(size).also { input.get(it) }
        }
        return result
    }
    fun annexB(nals: List<ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        nals.forEach { write(byteArrayOf(0, 0, 0, 1)); write(it) }
    }.toByteArray()
}

object PictureLoss {
    fun encode(feedbackSsrc: Long, mediaSsrc: Long): ByteArray = ByteBuffer.allocate(12).apply {
        put(0x81.toByte()); put(206.toByte()); putShort(2); putInt(feedbackSsrc.toInt()); putInt(mediaSsrc.toInt())
    }.array()
    fun matches(bytes: ByteArray, size: Int, feedbackSsrc: Long, mediaSsrc: Long): Boolean =
        size == 12 && bytes.size >= size && ByteBuffer.wrap(bytes, 0, size).let {
            it.get().toInt() and 255 == 0x81 && it.get().toInt() and 255 == 206 && it.short.toInt() == 2 &&
                it.int.toLong() and 0xffff_ffffL == feedbackSsrc && it.int.toLong() and 0xffff_ffffL == mediaSsrc
        }
}

/** Differences are unwrapped near the most recent value, including sequence/timestamp rollover. */
fun unwrapRtp(value: Long, near: Long, bits: Int): Long {
    val modulus = 1L shl bits
    var delta = (value - near) and (modulus - 1)
    if (delta >= modulus / 2) delta -= modulus
    return near + delta
}
