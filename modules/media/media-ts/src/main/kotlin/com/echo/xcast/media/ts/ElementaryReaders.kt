package com.echo.xcast.media.ts

import java.io.ByteArrayOutputStream

internal data class Stamp(val pts: Long?, val dts: Long?, val received: Long)
internal interface ElementaryReader {
    fun append(bytes: ByteArray, stamp: Stamp)
    /** The caller may reuse this range immediately after return. Readers must retain their own bytes. */
    fun appendRange(bytes: ByteArray, offset: Int, length: Int, stamp: Stamp) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        append(bytes.copyOfRange(offset, offset + length), stamp)
    }
    fun reset()
    fun finish() {}
}

/** Incremental Annex B, including start codes and NAL units spanning PES boundaries. */
internal class AvcReader(private val pid: Int, private val emit: (TsEvent) -> Unit) : ElementaryReader {
    private val pending = AnnexBBuffer()
    private val marks = mutableListOf<Pair<Int, Stamp>>()
    private val sps = mutableMapOf<Int, Sps>()
    private val pps = mutableMapOf<Int, Pps>()
    private val au = ByteArrayOutputStream()
    private var previous: Slice? = null
    private var stamp = Stamp(null, null, 0)
    private var anchorPts: Long? = null
    private var anchorDts: Long? = null
    private var framesSinceAnchor = 0L
    private var format: TsFormat? = null
    override fun append(bytes: ByteArray, stamp: Stamp) = appendRange(bytes, 0, bytes.size, stamp)
    override fun appendRange(bytes: ByteArray, offset: Int, length: Int, stamp: Stamp) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        require(pending.size + length <= TsDemuxer.MAX_SAMPLE_BYTES)
        marks += pending.size to stamp; pending.append(bytes, offset, length)
        drain(false)
    }
    private fun start(from: Int) = pending.startCode(from)
    private fun consume(count: Int) {
        val preceding = marks.lastOrNull { it.first < count }?.second
        marks.removeAll { it.first < count }
        for (i in marks.indices) marks[i] = marks[i].first - count to marks[i].second
        if (marks.firstOrNull()?.first != 0 && preceding != null) marks.add(0, 0 to preceding)
        pending.discard(count)
    }
    private fun drain(final: Boolean) {
        while (true) {
            val first = start(0) ?: run { if (pending.size > 3) consume(pending.size - 3); return }
            if (first.first > 0) { consume(first.first); continue }
            val next = start(first.second)
            if (next == null && !final) return
            val end = next?.first ?: pending.size
            if (end > first.second) nal(pending.copyOfRange(first.second, end), marks.lastOrNull { it.first <= first.second }?.second ?: stamp)
            consume(end)
            if (pending.isEmpty()) return
        }
    }
    private fun nal(bytes: ByteArray, timing: Stamp) {
        val type = bytes[0].toInt() and 31
        require(bytes[0].toInt() and 128 == 0) { "Invalid AVC NAL" }
        if ((type in 6..9 || type in 14..18) && previous != null) flush()
        if (type == 7) { val value = AvcHeaders.sps(bytes); sps[value.id] = value }
        if (type == 8) { val value = AvcHeaders.pps(bytes); pps[value.id] = value }
        if (type in 1..5) {
            require(type == 1 || type == 5) { "AVC data partitioning is unsupported" }
            val picture = AvcHeaders.slice(bytes, pps, sps)
            if (picture == null) { reset(); emit(TsEvent.Damage(pid, "AVC_PARAMETER_SETS_MISSING")); return }
            if (previous?.let(picture::newPicture) == true) flush()
            val p = pps.getValue(picture.pps); val s = sps.getValue(p.sps)
            val next = TsFormat(pid, "video/avc", s.width, s.height,
                csd = listOf(Avc.annexB(listOf(s.bytes)), Avc.annexB(listOf(p.bytes))), profile = s.profile, level = s.level, frameRate = s.fps)
            if (format?.csd?.zip(next.csd)?.all { (a, b) -> a.contentEquals(b) } != true) { format = next; emit(TsEvent.Format(next)) }
            if (previous == null) {
                if (timing.pts != null && timing.pts != anchorPts) {
                    anchorPts = timing.pts; anchorDts = timing.dts; framesSinceAnchor = 0
                }
                val offset = if (framesSinceAnchor == 0L) 0L else s.fps?.let { (framesSinceAnchor * 1_000_000 / it).toLong() }
                stamp = timing.copy(pts = offset?.let { delta -> anchorPts?.plus(delta) },
                    dts = offset?.let { delta -> anchorDts?.plus(delta) })
                framesSinceAnchor++
            }
            previous = picture
        }
        require(au.size() + bytes.size + 4 <= TsDemuxer.MAX_SAMPLE_BYTES)
        au.write(byteArrayOf(0, 0, 0, 1)); au.write(bytes)
        if (type == 10 || type == 11) flush()
    }
    private fun flush() {
        previous?.let { emit(TsEvent.Sample(pid, au.toByteArray(), stamp.pts, stamp.dts, it.idr, stamp.received)) }
        au.reset(); previous = null
    }
    override fun reset() {
        pending.clear(); marks.clear(); au.reset(); previous = null; stamp = Stamp(null, null, 0)
        anchorPts = null; anchorDts = null; framesSinceAnchor = 0
    }
    override fun finish() { drain(true); flush() }
}

internal class AacReader(private val pid: Int, private val emit: (TsEvent) -> Unit) : ElementaryReader {
    private var pending = byteArrayOf()
    private var nextPts: Long? = null
    private var received = 0L
    private var config = -1
    private val marks = mutableListOf<Pair<Int, Stamp>>()
    private var applied: Stamp? = null
    private var anchorPts: Long? = null
    private var frameSamples = 0L
    override fun append(bytes: ByteArray, stamp: Stamp) {
        require(pending.size + bytes.size <= TsDemuxer.MAX_SAMPLE_BYTES)
        marks += pending.size to stamp
        pending += bytes
        var offset = 0
        while (pending.size - offset >= 7) {
            fun u(i: Int) = pending[offset + i].toInt() and 255
            if (u(0) != 255 || u(1) and 0xf6 != 0xf0) { offset++; emit(TsEvent.Damage(pid, "ADTS_SYNC")); continue }
            val profile = (u(2) ushr 6) + 1; val rateIndex = (u(2) ushr 2) and 15
            val rate = rates.getOrNull(rateIndex) ?: error("Invalid AAC sample rate")
            val channels = ((u(2) and 1) shl 2) or (u(3) ushr 6)
            require(profile == 2 && channels in 1..2 && u(6) and 3 == 0) { "Expected AAC-LC mono/stereo, one block" }
            val length = ((u(3) and 3) shl 11) or (u(4) shl 3) or (u(5) ushr 5)
            val header = if (u(1) and 1 == 1) 7 else 9
            require(length in header..8191)
            if (pending.size - offset < length) break
            val timing = marks.lastOrNull { it.first <= offset }?.second
            if (timing != null && timing !== applied) {
                applied = timing; received = timing.received
                if (timing.pts != null) { anchorPts = timing.pts; frameSamples = 0; nextPts = anchorPts }
            }
            val asc = (profile shl 11) or (rateIndex shl 7) or (channels shl 3)
            if (config != asc) {
                config = asc
                emit(TsEvent.Format(TsFormat(pid, "audio/mp4a-latm", sampleRate = rate, channels = channels,
                    csd = listOf(byteArrayOf((asc ushr 8).toByte(), asc.toByte())))))
            }
            emit(TsEvent.Sample(pid, pending.copyOfRange(offset + header, offset + length), nextPts, null, true, received))
            frameSamples += 1024
            nextPts = anchorPts?.plus(frameSamples * 1_000_000L / rate); offset += length
        }
        val preceding = marks.lastOrNull { it.first < offset }?.second
        marks.removeAll { it.first < offset }
        for (i in marks.indices) marks[i] = marks[i].first - offset to marks[i].second
        if (marks.firstOrNull()?.first != 0 && preceding != null) marks.add(0, 0 to preceding)
        pending = pending.copyOfRange(offset, pending.size)
    }
    override fun reset() { pending = byteArrayOf(); nextPts = null; marks.clear(); applied = null; anchorPts = null; frameSamples = 0 }
    override fun finish() { if (pending.isNotEmpty()) emit(TsEvent.Damage(pid, "TRUNCATED_ADTS")); pending = byteArrayOf() }
    companion object { val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350) }
}

internal class LpcmReader(private val pid: Int, private val emit: (TsEvent) -> Unit) : ElementaryReader {
    private var rate = 0
    override fun append(bytes: ByteArray, stamp: Stamp) {
        if (WfdLpcm.isTruncated(bytes, bytes.size)) { emit(TsEvent.Damage(pid, "TRUNCATED_LPCM")); return }
        val pcm = WfdLpcm.decode(bytes)
        if (rate != pcm.sampleRate) { rate = pcm.sampleRate; emit(TsEvent.Format(TsFormat(pid, "audio/raw", sampleRate = rate, channels = 2))) }
        var offset = 0
        while (offset < pcm.pcm.size) {
            val end = minOf(offset + 3840, pcm.pcm.size)
            emit(TsEvent.Sample(pid, pcm.pcm.copyOfRange(offset, end), stamp.pts?.plus(offset / 4 * 1_000_000L / rate), null, true, stamp.received))
            offset = end
        }
    }
    override fun reset() {}
}
