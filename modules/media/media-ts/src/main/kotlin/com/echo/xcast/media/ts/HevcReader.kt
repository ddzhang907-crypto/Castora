package com.echo.xcast.media.ts

import java.io.ByteArrayOutputStream

/** Single-layer Main 8-bit HEVC. Transport parsing stays independent of playback policy. */
internal class HevcReader(private val pid: Int, private val emit: (TsEvent) -> Unit) : ElementaryReader {
    private val pending = AnnexBBuffer()
    private val marks = mutableListOf<Pair<Int, Stamp>>()
    private val vps = mutableMapOf<Int, ByteArray>()
    private val sps = mutableMapOf<Int, Header>()
    private val pps = mutableMapOf<Int, Pair<Int, ByteArray>>()
    private val au = ByteArrayOutputStream()
    private var picture = false
    private var key = false
    private var leading = false
    private var stamp = Stamp(null, null, 0)
    private var format: TsFormat? = null

    override fun append(bytes: ByteArray, stamp: Stamp) = appendRange(bytes, 0, bytes.size, stamp)
    override fun appendRange(bytes: ByteArray, offset: Int, length: Int, stamp: Stamp) {
        require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
        require(pending.size + length <= TsDemuxer.MAX_SAMPLE_BYTES)
        marks += pending.size to stamp; pending.append(bytes, offset, length); drain(false)
    }
    private fun start(from: Int) = pending.startCode(from)
    private fun drain(final: Boolean) {
        while (pending.isNotEmpty()) {
            val first = start(0)
            if (first == null) { if (pending.size > 3) consume(pending.size - 3); return }
            if (first.first > 0) { consume(first.first); continue }
            val next = start(first.second)
            if (next == null && !final) return
            val end = next?.first ?: pending.size
            if (end > first.second) nal(pending.copyOfRange(first.second, end),
                marks.lastOrNull { it.first <= first.second }?.second ?: stamp)
            consume(end)
        }
    }
    private fun consume(count: Int) {
        val previous = marks.lastOrNull { it.first < count }?.second
        marks.removeAll { it.first < count }
        for (i in marks.indices) marks[i] = marks[i].first - count to marks[i].second
        if (marks.firstOrNull()?.first != 0 && previous != null) marks.add(0, 0 to previous)
        pending.discard(count)
    }
    private fun nal(bytes: ByteArray, timing: Stamp) {
        require(bytes.size >= 2 && bytes[0].toInt() and 129 == 0 && bytes[1].toInt() and 248 == 0 && bytes[1].toInt() and 7 != 0)
        val type = (bytes[0].toInt() ushr 1) and 63
        if (type in 32..35 || type == 39) flush()
        when (type) {
            32 -> { require(bytes.size <= 65536); vps[Bits(bytes, 2).read(4)] = bytes }
            33 -> { val header = header(bytes); sps[header.id] = header }
            34 -> {
                require(bytes.size <= 65536)
                val bits = Bits(bytes, 2); val id = bits.ue(); val parent = bits.ue()
                require(id <= 63 && parent <= 15); pps[id] = parent to bytes
            }
        }
        if (type <= 31) {
            val bits = Bits(bytes, 2); val first = bits.bit()
            if (first) flush()
            if (type in 16..23) bits.bit()
            val id = bits.ue(); require(id <= 63)
            val p = pps[id]; val s = p?.let { sps[it.first] }; val v = s?.let { vps[it.vps] }
            if (p == null || s == null || v == null || !first && !picture) {
                au.reset(); picture = false; emit(TsEvent.Damage(pid, "HEVC_PARAMETER_SETS_OR_FIRST_SLICE_MISSING")); return
            }
            if (first) {
                val next = TsFormat(pid, "video/hevc", s.width, s.height,
                    csd = listOf(Avc.annexB(listOf(v, s.bytes, p.second))), profile = 1, level = s.level)
                if (format?.csd?.firstOrNull()?.contentEquals(next.csd[0]) != true) { format = next; emit(TsEvent.Format(next)) }
                stamp = timing; picture = true; key = type in 16..21; leading = type in 6..9
            }
        }
        require(au.size() + bytes.size + 4 <= TsDemuxer.MAX_SAMPLE_BYTES)
        au.write(byteArrayOf(0, 0, 0, 1)); au.write(bytes)
        if (type == 36 || type == 37) flush()
    }
    private fun flush() {
        if (picture && !leading) emit(TsEvent.Sample(pid, au.toByteArray(), stamp.pts, stamp.dts, key, stamp.received))
        au.reset(); picture = false
    }
    override fun reset() { pending.clear(); marks.clear(); au.reset(); picture = false; stamp = Stamp(null, null, 0) }
    override fun finish() { drain(true); flush() }

    private data class Header(val id: Int, val vps: Int, val width: Int, val height: Int, val level: Int, val bytes: ByteArray)
    private fun header(bytes: ByteArray): Header {
        require(bytes.size in 4..65536)
        val b = Bits(bytes, 2); val vps = b.read(4); val layers = b.read(3); require(layers <= 6); b.bit()
        require(b.read(2) == 0 && !b.bit() && b.read(5) == 1) { "HEVC Main tier/profile required" }
        b.read(32); b.read(32); b.read(16); val level = b.read(8)
        val profiles = BooleanArray(layers); val levels = BooleanArray(layers)
        repeat(layers) { profiles[it] = b.bit(); levels[it] = b.bit() }
        if (layers > 0) repeat(8 - layers) { require(b.read(2) == 0) }
        repeat(layers) { if (profiles[it]) { b.read(32); b.read(32); b.read(24) }; if (levels[it]) b.read(8) }
        val id = b.ue(); require(id <= 15 && b.ue() == 1)
        val codedWidth = b.ue(); val codedHeight = b.ue()
        require(codedWidth in 1..8192 && codedHeight in 1..8192)
        var cropX = 0; var cropY = 0
        if (b.bit()) {
            val crops = IntArray(4) { b.ue().also { require(it <= 8192) } }
            cropX = (crops[0] + crops[1]) * 2; cropY = (crops[2] + crops[3]) * 2
        }
        require(b.ue() == 0 && b.ue() == 0) { "HEVC 8-bit required" }
        val width = codedWidth - cropX; val height = codedHeight - cropY
        require(width > 0 && height > 0)
        return Header(id, vps, width, height, level, bytes)
    }
}
