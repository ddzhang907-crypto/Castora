package com.echo.xcast.media.ts

/** Parsed encoder/file evidence, shared by mux hosts without exposing parser internals. */
data class AvcVideoInfo(val width: Int, val height: Int, val profile: Int, val level: Int, val frameRate: Double?) {
    companion object {
        fun fromSps(bytes: ByteArray): AvcVideoInfo {
            require(bytes.isNotEmpty() && bytes[0].toInt() and 31 == 7) { "Expected AVC SPS" }
            val s = AvcHeaders.sps(bytes)
            return AvcVideoInfo(s.width, s.height, s.profile, s.level, s.fps)
        }
    }
}

/** Read only the header bytes requested; a slice NAL can contain megabytes of video. */
internal class Bits(private val bytes: ByteArray, private val offset: Int = 1) {
    init { require(offset in 0..bytes.size) }
    private var position = offset
    private var current = 0
    private var remaining = 0
    fun read(count: Int): Int {
        require(count in 0..32)
        var result = 0
        repeat(count) {
            if (remaining == 0) {
                if (position >= offset + 2 && position < bytes.size && bytes[position] == 3.toByte() &&
                    bytes[position - 1] == 0.toByte() && bytes[position - 2] == 0.toByte()) position++
                require(position < bytes.size) { "Truncated AVC header" }
                current = bytes[position++].toInt() and 255
                remaining = 8
            }
            result = (result shl 1) or ((current ushr --remaining) and 1)
        }
        return result
    }
    fun bit() = read(1) != 0
    fun ue(): Int {
        var zero = 0
        while (!bit()) { zero++; require(zero <= 30) { "AVC Exp-Golomb overflow" } }
        return ((1L shl zero) - 1 + read(zero)).toInt()
    }
    fun se(): Int { val value = ue(); return if (value and 1 == 1) (value + 1) / 2 else -value / 2 }
}

internal data class Sps(val id: Int, val width: Int, val height: Int, val profile: Int, val level: Int,
    val frameBits: Int, val pocType: Int, val pocBits: Int, val deltaZero: Boolean,
    val frameOnly: Boolean, val separatePlane: Boolean, val fps: Double?, val bytes: ByteArray)
internal data class Pps(val id: Int, val sps: Int, val bottomPoc: Boolean, val bytes: ByteArray)
internal data class Slice(val firstMb: Int, val pps: Int, val frame: Int, val field: Boolean, val bottom: Boolean,
    val reference: Boolean, val idr: Boolean, val idrId: Int, val poc: Int, val deltaBottom: Int, val delta0: Int, val delta1: Int) {
    fun newPicture(previous: Slice): Boolean = frame != previous.frame || pps != previous.pps || field != previous.field ||
        field && bottom != previous.bottom || reference != previous.reference || idr != previous.idr ||
        idr && idrId != previous.idrId || poc != previous.poc || deltaBottom != previous.deltaBottom || delta0 != previous.delta0 || delta1 != previous.delta1
}

internal object AvcHeaders {
    fun sps(nal: ByteArray): Sps {
        require(nal.size in 4..65536)
        val bits = Bits(nal); val profile = bits.read(8); bits.read(8); val level = bits.read(8); val id = bits.ue()
        require(id < 32)
        var chroma = 1; var separate = false
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = bits.ue(); require(chroma <= 3)
            if (chroma == 3) separate = bits.bit()
            require(bits.ue() <= 6 && bits.ue() <= 6); bits.bit()
            if (bits.bit()) repeat(if (chroma == 3) 12 else 8) { index ->
                if (bits.bit()) {
                    var last = 8; var next = 8
                    repeat(if (index < 6) 16 else 64) {
                        if (next != 0) next = (last + bits.se() + 256) % 256
                        if (next != 0) last = next
                    }
                }
            }
        }
        val frameBits = bits.ue() + 4; require(frameBits in 4..16)
        val pocType = bits.ue(); require(pocType in 0..2)
        var pocBits = 0; var deltaZero = false
        if (pocType == 0) { pocBits = bits.ue() + 4; require(pocBits in 4..16) }
        if (pocType == 1) {
            deltaZero = bits.bit(); bits.se(); bits.se()
            val count = bits.ue(); require(count <= 255); repeat(count) { bits.se() }
        }
        bits.ue(); bits.bit()
        val widthMbs = bits.ue() + 1; val heightMap = bits.ue() + 1
        require(widthMbs in 1..512 && heightMap in 1..512)
        val frameOnly = bits.bit(); if (!frameOnly) bits.bit(); bits.bit()
        var left = 0; var right = 0; var top = 0; var bottom = 0
        if (bits.bit()) { left = bits.ue(); right = bits.ue(); top = bits.ue(); bottom = bits.ue() }
        val chromaArray = if (separate) 0 else chroma
        val cropX = if (chromaArray in 1..2) 2 else 1
        val cropY = (if (chromaArray == 1) 2 else 1) * if (frameOnly) 1 else 2
        val width = widthMbs * 16 - (left + right) * cropX
        val height = heightMap * 16 * (if (frameOnly) 1 else 2) - (top + bottom) * cropY
        require(width in 1..8192 && height in 1..8192)
        var fps: Double? = null
        if (bits.bit()) {
            if (bits.bit()) { if (bits.read(8) == 255) { bits.read(16); bits.read(16) } }
            if (bits.bit()) bits.bit()
            if (bits.bit()) { bits.read(3); bits.bit(); if (bits.bit()) { bits.read(8); bits.read(8); bits.read(8) } }
            if (bits.bit()) { bits.ue(); bits.ue() }
            if (bits.bit()) {
                val units = bits.read(32).toLong() and 0xffffffffL; val scale = bits.read(32).toLong() and 0xffffffffL
                bits.bit()
                if (units > 0) fps = (scale.toDouble() / (2 * units)).takeIf { it in 1.0..240.0 }
            }
        }
        return Sps(id, width, height, profile, level, frameBits, pocType, pocBits, deltaZero, frameOnly, separate, fps, nal.copyOf())
    }
    fun pps(nal: ByteArray): Pps {
        require(nal.size <= 65536)
        val bits = Bits(nal); val id = bits.ue(); val sps = bits.ue(); require(id < 256 && sps < 32)
        bits.bit(); return Pps(id, sps, bits.bit(), nal.copyOf())
    }
    fun slice(nal: ByteArray, pps: Map<Int, Pps>, sps: Map<Int, Sps>): Slice? {
        val bits = Bits(nal); val firstMb = bits.ue(); bits.ue(); val id = bits.ue()
        val p = pps[id] ?: return null; val s = sps[p.sps] ?: return null
        if (s.separatePlane) bits.read(2)
        val frame = bits.read(s.frameBits)
        val field = !s.frameOnly && bits.bit(); val bottom = field && bits.bit()
        val idr = nal[0].toInt() and 31 == 5; val idrId = if (idr) bits.ue() else 0
        var poc = 0; var deltaBottom = 0; var delta0 = 0; var delta1 = 0
        if (s.pocType == 0) { poc = bits.read(s.pocBits); if (p.bottomPoc && !field) deltaBottom = bits.se() }
        if (s.pocType == 1 && !s.deltaZero) { delta0 = bits.se(); if (p.bottomPoc && !field) delta1 = bits.se() }
        return Slice(firstMb, id, frame, field, bottom, nal[0].toInt() and 96 != 0, idr, idrId, poc, deltaBottom, delta0, delta1)
    }
}
