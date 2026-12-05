package com.echo.xcast.media.ts

import java.io.ByteArrayOutputStream

/** Single-program incremental TS extractor. Caller owns threading, clocks, buffering and recovery policy. */
class TsDemuxer(private val pesOutput: ((PesPacket) -> Unit)?,
    private val payloadTransform: ((PesPacket) -> ByteArray?)? = null, private val emit: (TsEvent) -> Unit) {
    constructor(emit: (TsEvent) -> Unit) : this(null, null, emit)
    private var pending = byteArrayOf()
    private var pmtPid = -1
    private var pcrPid = -1
    private var programDescriptors = byteArrayOf()
    private val clock = TsClock()
    private val sections = mutableMapOf<Int, ByteArray>()
    private val streams = mutableMapOf<Int, Pes>()
    private class Continuity(var counter: Int, val packet: ByteArray = ByteArray(188))
    private val continuity = mutableMapOf<Int, Continuity>()
    private val types = mutableMapOf<Int, Int>()
    fun feed(bytes: ByteArray, receivedUs: Long = 0, offset: Int = 0, length: Int = bytes.size - offset) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        // Process arbitrary caller chunks with bounded working memory.
        var cursor = offset
        val end = offset + length
        while (cursor < end) {
            val count = minOf(end - cursor, 65536)
            // Aligned RTP payloads can be parsed in the caller's buffer. Only an
            // incomplete tail crosses feed calls; emitted PES/AUs remain owned.
            val work: ByteArray
            val begin: Int
            val limit: Int
            if (pending.isEmpty()) {
                work = bytes; begin = cursor; limit = cursor + count
            } else {
                work = ByteArray(pending.size + count)
                pending.copyInto(work)
                bytes.copyInto(work, pending.size, cursor, cursor + count)
                begin = 0; limit = work.size
            }
            cursor += count
            var position = begin
            while (limit - position >= 188) {
                if (work[position] != 0x47.toByte()) {
                    val next = (position + 1 until limit).firstOrNull {
                        work[it] == 0x47.toByte() && (it + 188 >= limit || work[it + 188] == 0x47.toByte())
                    } ?: limit
                    sections.clear(); continuity.clear(); streams.values.forEach { it.reset() }
                    emit(TsEvent.Damage(null, "TS_SYNC")); position = next; continue
                }
                packet(work, position, receivedUs); position += 188
            }
            pending = if (position == limit) EMPTY else work.copyOfRange(position, limit)
        }
    }
    /** Network gaps preserve track configuration; a new source also retires tables and timestamps. */
    fun discontinuity(sourceReset: Boolean = false) {
        pending = byteArrayOf(); sections.clear(); continuity.clear(); streams.values.forEach { it.reset() }
        if (sourceReset) { streams.clear(); types.clear(); programDescriptors = byteArrayOf(); pmtPid = -1; pcrPid = -1; clock.reset() }
        emit(TsEvent.Damage(null, if (sourceReset) "SOURCE_RESET" else "TRANSPORT_GAP"))
    }
    fun finish() {
        streams.values.forEach {
            try { it.complete(); it.reader.finish() }
            catch (failure: IllegalArgumentException) { damage(it.pid, failure.message ?: "MALFORMED_EOF") }
            catch (failure: IllegalStateException) { damage(it.pid, failure.message ?: "MALFORMED_EOF") }
        }
        if (pending.isNotEmpty()) emit(TsEvent.Damage(null, "TRUNCATED_TS"))
        pending = byteArrayOf()
    }
    private fun damage(pid: Int, reason: String) { streams[pid]?.reset(); sections.remove(pid); emit(TsEvent.Damage(pid, reason)) }
    private fun packet(data: ByteArray, offset: Int, receivedUs: Long) {
        fun u(i: Int) = data[offset + i].toInt() and 255
        val pid = ((u(1) and 31) shl 8) or u(2)
        if (pid != 0 && pid != pmtPid && pid !in streams && pid != pcrPid) return
        if (u(1) and 128 != 0 || u(3) and 192 != 0) { damage(pid, "TEI_OR_SCRAMBLED"); return }
        val control = (u(3) ushr 4) and 3
        if (control == 0) { damage(pid, "INVALID_ADAPTATION_CONTROL"); return }
        var start = 4
        if (control and 2 != 0) {
            val size = u(4)
            if (size > 183 || control == 2 && size != 183) { damage(pid, "INVALID_ADAPTATION_LENGTH"); return }
            if (size > 0 && u(5) and 128 != 0) { continuity.remove(pid); damage(pid, "TS_DISCONTINUITY") }
            if (pid == pcrPid) TsPackets.pcr(data, offset)?.let { clock.ticks(it.ticks27Mhz / 300) }
            start += size + 1
        }
        if (control and 1 == 0 || start == 188) return
        if (start > 188) { damage(pid, "INVALID_PAYLOAD_OFFSET"); return }
        val cc = u(3) and 15
        val previous = continuity[pid]
        if (previous != null) {
            if (previous.counter == cc && previous.packet.indices.all { previous.packet[it] == data[offset + it] }) return
            if (cc != (previous.counter + 1) and 15) damage(pid, "PID_CONTINUITY")
        }
        // Keep one owned packet per PID for duplicate validation, not one new
        // packet and Pair per TS packet. The receive buffer is reused by callers.
        val current = previous ?: Continuity(cc).also { continuity[pid] = it }
        current.counter = cc
        data.copyInto(current.packet, 0, offset, offset + 188)
        val beginning = u(1) and 64 != 0
        try {
            if (pid == 0 || pid == pmtPid) psi(pid, data.copyOfRange(offset + start, offset + 188), beginning)
            else streams[pid]?.append(data, offset + start, 188 - start, beginning, receivedUs)
        } catch (failure: IllegalArgumentException) { damage(pid, failure.message ?: "MALFORMED_TS") }
        catch (failure: IllegalStateException) { damage(pid, failure.message ?: "MALFORMED_ES") }
    }
    private fun psi(pid: Int, payload: ByteArray, beginning: Boolean) {
        if (beginning) {
            val pointer = payload[0].toInt() and 255
            require(pointer + 1 <= payload.size)
            if (pointer > 0 && sections.containsKey(pid)) sectionBytes(pid, payload.copyOfRange(1, 1 + pointer))
            sections[pid] = byteArrayOf()
            sectionBytes(pid, payload.copyOfRange(1 + pointer, payload.size))
        } else if (sections.containsKey(pid)) sectionBytes(pid, payload)
    }
    private fun sectionBytes(pid: Int, payload: ByteArray) {
        var data = (sections[pid] ?: byteArrayOf()) + payload
        while (data.size >= 3) {
            if (data[0] == 0xff.toByte()) { data = byteArrayOf(); break }
            val size = 3 + (((data[1].toInt() and 15) shl 8) or (data[2].toInt() and 255))
            require(size in 8..1024)
            if (data.size < size) break
            val section = data.copyOfRange(0, size)
            if (MpegTsMuxer.crc(section) == 0 && section[5].toInt() and 1 != 0) table(pid, section)
            else emit(TsEvent.Damage(pid, "PSI_CRC_OR_NOT_CURRENT"))
            data = data.copyOfRange(size, data.size)
        }
        require(data.size <= 1024); sections[pid] = data
    }
    private fun table(pid: Int, data: ByteArray) {
        fun u(i: Int) = data[i].toInt() and 255
        if (pid == 0 && u(0) == 0) {
            require(data.size >= 12)
            var offset = 8
            while (offset + 4 <= data.size - 4) {
                if (u(offset) != 0 || u(offset + 1) != 0) {
                    val next = ((u(offset + 2) and 31) shl 8) or u(offset + 3)
                    if (pmtPid != next) { sections.remove(pmtPid); pmtPid = next }
                    break
                }
                offset += 4
            }
        } else if (pid == pmtPid && u(0) == 2) {
            require(data.size >= 16)
            pcrPid = ((u(8) and 31) shl 8) or u(9)
            var offset = 12 + (((u(10) and 15) shl 8) or u(11))
            require(offset <= data.size - 4)
            programDescriptors = data.copyOfRange(12, offset)
            val found = linkedMapOf<Int, Int>()
            while (offset + 5 <= data.size - 4) {
                val type = u(offset); val id = ((u(offset + 1) and 31) shl 8) or u(offset + 2)
                val descriptors = ((u(offset + 3) and 15) shl 8) or u(offset + 4)
                require(offset + 5 + descriptors <= data.size - 4)
                if (type in setOf(0x1b, 0x24, 0x0f, 0x83)) found[id] = type
                offset += 5 + descriptors
            }
            require(found.size <= 2 && found.values.count { it in setOf(0x1b, 0x24) } <= 1 && found.values.count { it !in setOf(0x1b, 0x24) } <= 1)
            (streams.keys - found.keys).forEach { damage(it, "PMT_REMOVED_TRACK"); streams.remove(it); types.remove(it) }
            found.forEach { (id, type) ->
                if (types[id] != type) {
                    streams[id]?.let { damage(id, "PMT_CHANGED_TRACK") }
                    val reader = when (type) { 0x1b -> AvcReader(id, emit); 0x24 -> HevcReader(id, emit); 0x0f -> AacReader(id, emit); else -> LpcmReader(id, emit) }
                    streams[id] = Pes(id, reader); types[id] = type
                }
            }
        }
    }
    /** The synchronous parser/readers may borrow a range; external payload events receive a copy. */
    private class PesBuffer : ByteArrayOutputStream() {
        fun array(): ByteArray = buf
    }
    private inner class Pes(val pid: Int, val reader: ElementaryReader) {
        private val data = PesBuffer()
        private var active = false
        private var expected = -1
        private var receivedUs = 0L
        fun reset() { data.reset(); active = false; expected = -1; reader.reset() }
        fun append(payload: ByteArray, offset: Int, length: Int, beginning: Boolean, received: Long) {
            if (beginning) { complete(); active = true; expected = -1; receivedUs = received }
            if (!active) return
            require(data.size() + length <= MAX_SAMPLE_BYTES)
            data.write(payload, offset, length)
            if (expected < 0 && data.size() >= 6) {
                val bytes = data.array()
                require(bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte()) { "PES_START_CODE" }
                val size = ((bytes[4].toInt() and 255) shl 8) or (bytes[5].toInt() and 255)
                expected = if (size == 0) 0 else size + 6
            }
            if (expected > 0 && data.size() >= expected) complete()
        }
        fun complete() {
            if (!active) return
            active = false
            val size = data.size()
            val bytes = data.array(); data.reset()
            if (size < 9) { damage(pid, "TRUNCATED_PES"); return }
            fun u(i: Int) = bytes[i].toInt() and 255
            val declared = (u(4) shl 8) or u(5)
            val length = if (declared == 0) size else declared + 6
            if (size < length) { damage(pid, "TRUNCATED_PES"); return }
            val start = 9 + u(8)
            require(u(6) and 0xc0 == 0x80 && u(6) and 0x30 == 0 && start <= length)
            val flags = u(7) ushr 6; require(flags != 1)
            require(u(8) >= when (flags) { 2 -> 5; 3 -> 10; else -> 0 })
            fun timestamp(at: Int, prefix: Int): Long {
                require(u(at) ushr 4 == prefix && u(at) and 1 == 1 && u(at + 2) and 1 == 1 && u(at + 4) and 1 == 1)
                return ((u(at).toLong() and 14) shl 29) or (u(at + 1).toLong() shl 22) or
                    ((u(at + 2).toLong() and 254) shl 14) or (u(at + 3).toLong() shl 7) or (u(at + 4).toLong() ushr 1)
            }
            val dts = if (flags == 3) clock.ticks(timestamp(14, 1)) * 1_000_000 / 90_000 else null
            val pts = if (flags >= 2) clock.ticks(timestamp(9, flags)) * 1_000_000 / 90_000 else null
            val private = PesHeaders.privateData(bytes, start)
            if (pesOutput == null && payloadTransform == null) {
                // AVC/HEVC copy straight into their owned Annex B storage. Avoid a
                // temporary full payload; the PES array is reused on the next append.
                reader.appendRange(bytes, start, length - start, Stamp(pts, dts, receivedUs))
                return
            }
            val payload = bytes.copyOfRange(start, length)
            if (pesOutput != null) pesOutput.invoke(PesPacket(pid, types.getValue(pid), pts, dts, receivedUs,
                payload, private, programDescriptors.copyOf()))
            else {
                // Generic private data does not imply encryption. Protection policy belongs
                // to the caller's explicit raw-PES or payload-transform path.
                val transformed = if (payloadTransform == null) payload else try {
                    payloadTransform.invoke(PesPacket(pid, types.getValue(pid), pts, dts, receivedUs,
                        payload, private, programDescriptors.copyOf())).also { require(it == null || it.size == payload.size) }
                } catch (failure: Exception) { throw PayloadProcessingException(failure) }
                if (transformed == null) { reader.reset(); return }
                reader.append(transformed, Stamp(pts, dts, receivedUs))
            }
        }
    }
    companion object {
        const val MAX_SAMPLE_BYTES = 4 * 1024 * 1024
        private val EMPTY = byteArrayOf()
    }
}
