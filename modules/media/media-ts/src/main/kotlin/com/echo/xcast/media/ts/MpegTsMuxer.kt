package com.echo.xcast.media.ts

import java.io.ByteArrayOutputStream

/** Single program, AVC + AAC-LC or WFD PCM16 stereo. All calls belong to the mux worker. */
class MpegTsMuxer(private val audio: AudioMode, private val originUs: Long,
    private val transform: ((Track, ByteArray) -> PesPayload)? = null,
    private val programDescriptors: ByteArray = byteArrayOf(), private val payloadAlignment: Int = 1) {
    init { require(programDescriptors.size <= 128 && payloadAlignment in listOf(1, 16)) }
    private val continuity = mutableMapOf<Int, Int>()
    private var tableAt = Long.MIN_VALUE
    private var pcrAt = Long.MIN_VALUE
    private var discontinuity = true
    fun discontinuity() { discontinuity = true; tableAt = Long.MIN_VALUE }

    fun mux(unit: EncodedAccessUnit, nowUs: Long): List<ByteArray> = buildList {
        require(unit.bytes.size <= 4 * 1024 * 1024 && unit.ptsUs >= originUs - 1_000_000)
        addAll(tick(nowUs, unit.keyFrame))
        val payload = if (unit.track == Track.VIDEO) {
            val nals = Avc.split(unit.bytes)
            require(nals.isNotEmpty())
            (if (nals.first()[0].toInt() and 31 == 9) byteArrayOf() else byteArrayOf(0, 0, 0, 1, 9, 0xf0.toByte())) + Avc.annexB(nals)
        } else when (audio) {
            AudioMode.AAC -> adts(unit.bytes)
            AudioMode.LPCM -> lpcm(unit.bytes)
            AudioMode.NONE -> return@buildList
        }
        val pts = ((unit.ptsUs - originUs + 200_000) * 90 / 1000 + 90_000).and(0x1ffffffffL)
        val id = if (unit.track == Track.VIDEO) 0xe0 else if (audio == AudioMode.LPCM) 0xbd else 0xc0
        val protected = transform?.invoke(unit.track, payload) ?: PesPayload(payload)
        require(protected.bytes.size == payload.size)
        val extra = protected.privateData?.let { byteArrayOf(0x8e.toByte()) + it } ?: byteArrayOf()
        val length = if (unit.track == Track.VIDEO) 0 else payload.size + 8 + extra.size
        require(length <= 65535)
        val pes = byteArrayOf(0, 0, 1, id.toByte(), (length ushr 8).toByte(), length.toByte(),
            0x80.toByte(), (0x80 or if (extra.isNotEmpty()) 1 else 0).toByte(), (5 + extra.size).toByte()) + encodePts(pts) + extra + protected.bytes
        addAll(packets(if (unit.track == Track.VIDEO) VIDEO_PID else AUDIO_PID, pes, true, unit.keyFrame, 14 + extra.size))
    }

    /** Keeps PCR alive for static screens and PAUSE; callers send only while PLAYING. */
    fun tick(nowUs: Long, forceTables: Boolean = false): List<ByteArray> = buildList {
        if (tableAt == Long.MIN_VALUE || nowUs - tableAt >= 100_000 || forceTables) {
            tableAt = nowUs
            val pat = byteArrayOf(0, 0xb0.toByte(), 13, 0, 1, 0xc1.toByte(), 0, 0, 0, 1,
                (0xe0 or (PMT_PID ushr 8)).toByte(), PMT_PID.toByte())
            addAll(packets(0, byteArrayOf(0) + withCrc(pat), true))
            val tracks = byteArrayOf(0x1b, (0xe0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xf0.toByte(), 0) +
                if (audio == AudioMode.NONE) byteArrayOf() else byteArrayOf(
                    (if (audio == AudioMode.AAC) 0x0f else 0x83).toByte(), (0xe0 or (AUDIO_PID ushr 8)).toByte(), AUDIO_PID.toByte(), 0xf0.toByte(), 0)
            val pmt = byteArrayOf(2, 0xb0.toByte(), (13 + tracks.size + programDescriptors.size).toByte(), 0, 1, 0xc1.toByte(), 0, 0,
                (0xe0 or (VIDEO_PID ushr 8)).toByte(), VIDEO_PID.toByte(), 0xf0.toByte(), programDescriptors.size.toByte()) + programDescriptors + tracks
            addAll(packets(PMT_PID, byteArrayOf(0) + withCrc(pmt), true))
        }
        if (pcrAt == Long.MIN_VALUE || nowUs - pcrAt >= 30_000) {
            pcrAt = nowUs
            val packet = ByteArray(188) { 0xff.toByte() }
            packet[0] = 0x47; packet[1] = (VIDEO_PID ushr 8).toByte(); packet[2] = VIDEO_PID.toByte()
            // Adaptation-only packets do not increment continuity counter.
            packet[3] = (0x20 or (((continuity[VIDEO_PID] ?: 0) - 1) and 15)).toByte()
            packet[4] = 183.toByte(); packet[5] = (0x10 or if (discontinuity) 0x80 else 0).toByte()
            discontinuity = false
            val clock = ((nowUs - originUs).coerceAtLeast(0) * 27 + 27_000_000)
            val base = (clock / 300) and 0x1ffffffffL
            val ext = (clock % 300).toInt()
            packet[6] = (base ushr 25).toByte(); packet[7] = (base ushr 17).toByte()
            packet[8] = (base ushr 9).toByte(); packet[9] = (base ushr 1).toByte()
            packet[10] = (((base and 1).toInt() shl 7) or 0x7e or (ext ushr 8)).toByte(); packet[11] = ext.toByte()
            add(packet)
        }
    }

    private fun packets(pid: Int, payload: ByteArray, start: Boolean, randomAccess: Boolean = false, pesHeader: Int = 0): List<ByteArray> = buildList {
        var offset = 0
        while (offset < payload.size) {
            val first = offset == 0
            val access = first && randomAccess
            val capacity = if (access) 182 else 184
            val header = if (first) pesHeader else 0
            val aligned = if (pesHeader > 0) header + (capacity - header) / payloadAlignment * payloadAlignment else capacity
            val count = minOf(payload.size - offset, aligned)
            val packet = ByteArray(188) { 0xff.toByte() }
            val cc = continuity[pid] ?: 0; continuity[pid] = (cc + 1) and 15
            packet[0] = 0x47; packet[1] = ((pid ushr 8) or if (start && first) 0x40 else 0).toByte(); packet[2] = pid.toByte()
            packet[3] = ((if (count < 184) 0x30 else 0x10) or cc).toByte()
            if (count < 184) {
                packet[4] = (183 - count).toByte()
                if (count < 183) packet[5] = (if (access) 0x40 else 0).toByte()
            }
            payload.copyInto(packet, 188 - count, offset, offset + count)
            offset += count; add(packet)
        }
    }
    companion object {
        const val PMT_PID = 0x100
        const val VIDEO_PID = 0x1011
        const val AUDIO_PID = 0x1100
        fun encodePts(pts: Long) = byteArrayOf(
            (0x21 or (((pts ushr 30) and 7).toInt() shl 1)).toByte(), (pts ushr 22).toByte(),
            ((((pts ushr 15) and 127).toInt() shl 1) or 1).toByte(), (pts ushr 7).toByte(),
            (((pts and 127).toInt() shl 1) or 1).toByte())
        fun crc(bytes: ByteArray): Int {
            var crc = -1
            bytes.forEach { b ->
                crc = crc xor ((b.toInt() and 255) shl 24)
                repeat(8) { crc = (crc shl 1) xor if (crc < 0) 0x04c11db7 else 0 }
            }
            return crc
        }
        private fun withCrc(bytes: ByteArray): ByteArray {
            val crc = crc(bytes)
            return bytes + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
        }
        fun adts(raw: ByteArray): ByteArray {
            val size = raw.size + 7; require(size <= 8191)
            return byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x4c, (0x80 or (size ushr 11)).toByte(),
                (size ushr 3).toByte(), (((size and 7) shl 5) or 0x1f).toByte(), 0xfc.toByte()) + raw
        }
        fun lpcm(littleEndian: ByteArray): ByteArray {
            require(littleEndian.isNotEmpty() && littleEndian.size % 320 == 0 && littleEndian.size / 320 <= 200)
            return ByteArray(littleEndian.size + 4).also {
                it[0] = 0xa0.toByte(); it[1] = (littleEndian.size / 320).toByte(); it[2] = 0; it[3] = 0x11
                for (i in littleEndian.indices step 2) { it[i + 4] = littleEndian[i + 1]; it[i + 5] = littleEndian[i] }
            }
        }
    }
}

object Avc {
    fun split(bytes: ByteArray): List<ByteArray> {
        fun prefix(i: Int): Int = when {
            i + 3 <= bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 1.toByte() -> 3
            i + 4 <= bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 1.toByte() -> 4
            else -> 0
        }
        if (prefix(0) != 0) {
            val result = mutableListOf<ByteArray>()
            var start = prefix(0); var i = start
            while (i < bytes.size) {
                val p = prefix(i)
                if (p > 0) { if (i > start) result += bytes.copyOfRange(start, i); start = i + p; i = start } else i++
            }
            if (start < bytes.size) result += bytes.copyOfRange(start, bytes.size)
            return result
        }
        val result = mutableListOf<ByteArray>(); var offset = 0
        while (offset < bytes.size) {
            require(offset + 4 <= bytes.size) { "Expected Annex-B or four-byte AVC lengths" }
            var length = 0L
            repeat(4) { length = (length shl 8) or (bytes[offset++].toLong() and 255) }
            require(length in 1..(bytes.size - offset).toLong()) { "Invalid AVC NAL length" }
            result += bytes.copyOfRange(offset, offset + length.toInt()); offset += length.toInt()
        }
        return result
    }
    fun annexB(nals: List<ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        nals.filter { it.isNotEmpty() }.forEach { write(byteArrayOf(0, 0, 0, 1)); write(it) }
    }.toByteArray()
}
