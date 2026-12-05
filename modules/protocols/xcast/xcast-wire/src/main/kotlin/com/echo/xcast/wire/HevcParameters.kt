package com.echo.xcast.wire

import com.echo.xcast.wire.transport.AvcNals
import com.echo.xcast.wire.transport.VideoRtp

/** Bounded Main/8-bit/4:2:0 parameter sets; XCast encoders use no picture reordering. */
object HevcParameters {
    data class Description(val vpsId: Int, val spsId: Int, val width: Int, val height: Int,
        val profile: Int, val level: Int)

    fun type(nal: ByteArray): Int {
        require(nal.size >= 2 && nal[0].toInt() and 128 == 0 && nal[1].toInt() and 7 != 0)
        require(nal[0].toInt() and 1 == 0 && nal[1].toInt() and 0xf8 == 0) { "HEVC multilayer is unsupported" }
        return (nal[0].toInt() ushr 1) and 63
    }
    fun isKey(nal: ByteArray) = type(nal) in 16..21
    fun isLeading(nal: ByteArray) = type(nal) in 6..9

    fun sps(nal: ByteArray): Description {
        require(type(nal) == 33)
        val bits = Bits(nal)
        val vps = bits.read(4); val layers = bits.read(3); require(layers <= 6); bits.read(1)
        require(bits.read(2) == 0 && bits.read(1) == 0) { "HEVC Main tier required" }
        val profile = bits.read(5)
        bits.skip(32); bits.skip(48)
        val level = bits.read(8)
        val profiles = BooleanArray(layers); val levels = BooleanArray(layers)
        repeat(layers) { profiles[it] = bits.read(1) != 0; levels[it] = bits.read(1) != 0 }
        if (layers > 0) repeat(8 - layers) { require(bits.read(2) == 0) }
        repeat(layers) { if (profiles[it]) bits.skip(88); if (levels[it]) bits.skip(8) }
        val id = bits.ue(15)
        require(profile == 1 && bits.ue(3) == 1) { "HEVC Main 4:2:0 required" }
        val codedWidth = bits.ue(3840); val codedHeight = bits.ue(3840)
        var cropX = 0; var cropY = 0
        if (bits.read(1) != 0) {
            cropX = (bits.ue(1920) + bits.ue(1920)) * 2
            cropY = (bits.ue(1920) + bits.ue(1920)) * 2
        }
        require(bits.ue(8) == 0 && bits.ue(8) == 0) { "HEVC 8-bit required" }
        bits.ue(12)
        val allLayers = bits.read(1) != 0
        for (i in (if (allLayers) 0 else layers)..layers) {
            bits.ue(16)
            require(bits.ue(16) == 0) { "XCast HEVC picture reordering is unsupported" }
            bits.ue()
        }
        val width = codedWidth - cropX; val height = codedHeight - cropY
        require(width in 16..3840 && height in 16..3840 && minOf(width, height) <= 2160)
        return Description(vps, id, width, height, profile, level)
    }

    fun validate(config: VideoConfig) {
        val vps = decodeCsd(requireNotNull(config.vps))
        require(type(vps) == 32)
        val description = sps(decodeCsd(config.sps))
        require(Bits(vps).read(4) == description.vpsId)
        require(description.width == config.width && description.height == config.height &&
            description.profile == config.profile && description.level == config.level) { "HEVC SPS differs from CONFIG" }
        val pps = decodeCsd(config.pps); require(type(pps) == 34)
        val bits = Bits(pps); bits.ue(63)
        require(bits.ue(15) == description.spsId) { "HEVC PPS references another SPS" }
    }

    private class Bits(nal: ByteArray) {
        private val bytes: ByteArray
        private var offset = 0
        init {
            require(nal.size in 3..3072)
            val out = ArrayList<Byte>(nal.size)
            var zeros = 0
            for (i in 2 until nal.size) {
                val value = nal[i].toInt() and 255
                if (zeros >= 2 && value == 3) {
                    require(i + 1 < nal.size && nal[i + 1].toInt() and 255 <= 3)
                    zeros = 0; continue
                }
                require(zeros < 2 || value > 2) { "Unescaped HEVC parameter set" }
                out += nal[i]; zeros = if (value == 0) zeros + 1 else 0
            }
            bytes = out.toByteArray()
        }
        fun read(count: Int): Int {
            require(count in 0..32 && offset + count <= bytes.size * 8) { "Truncated HEVC parameter set" }
            var result = 0
            repeat(count) { result = (result shl 1) or ((bytes[offset / 8].toInt() ushr (7 - offset % 8)) and 1); offset++ }
            return result
        }
        fun skip(count: Int) { repeat(count) { read(1) } }
        fun ue(max: Int = 65535): Int {
            var zeros = 0
            while (read(1) == 0) { zeros++; require(zeros <= 16) }
            return ((1 shl zeros) - 1 + read(zeros)).also { require(it <= max) }
        }
    }
}

object VideoNals {
    /** Codec-independent Annex B / four-byte lengths; raw NAL accepted only with a valid header. */
    fun split(bytes: ByteArray, mime: String): List<ByteArray> {
        if (mime == "video/avc") return AvcNals.split(bytes)
        require(mime == "video/hevc" && bytes.size in 2..VideoRtp.MAX_AU)
        if (bytes[0] == 0.toByte()) return AvcNals.split(bytes).also { it.forEach(HevcParameters::type) }
        HevcParameters.type(bytes)
        return listOf(bytes)
    }
    fun type(nal: ByteArray, mime: String) = if (mime == "video/hevc") HevcParameters.type(nal) else nal[0].toInt() and 31
    fun key(nal: ByteArray, mime: String) = if (mime == "video/hevc") HevcParameters.isKey(nal) else type(nal, mime) == 5
}
