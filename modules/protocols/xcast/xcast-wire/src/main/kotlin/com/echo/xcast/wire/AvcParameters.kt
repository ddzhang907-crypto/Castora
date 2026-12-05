package com.echo.xcast.wire

/** Bounded Baseline SPS/PPS inspection: CONFIG dimensions must describe the actual bitstream. */
internal object AvcParameters {
    fun validate(config: VideoConfig) {
        val sps = bits(config.sps, 7)
        require(sps.read(8) == config.profile)
        sps.read(8) // constraint flags
        require(sps.read(8) == config.level)
        val spsId = sps.ue(31)
        sps.ue(12) // log2_max_frame_num_minus4
        when (sps.ue(2)) {
            0 -> sps.ue(12)
            1 -> {
                sps.read(1); sps.ue(); sps.ue() // signed offsets have the same bounded code length
                repeat(sps.ue(255)) { sps.ue() }
            }
        }
        sps.ue(16); sps.read(1)
        val width = (sps.ue(239) + 1) * 16
        val height = (sps.ue(239) + 1) * 16
        require(sps.read(1) == 1) { "Interlaced video is unsupported" }
        sps.read(1)
        var cropX = 0
        var cropY = 0
        if (sps.read(1) == 1) {
            cropX = (sps.ue(1920) + sps.ue(1920)) * 2
            cropY = (sps.ue(1920) + sps.ue(1920)) * 2
        }
        sps.read(1) // vui_parameters_present_flag
        require(width - cropX == config.width && height - cropY == config.height) { "SPS size differs from CONFIG" }
        val pps = bits(config.pps, 8)
        pps.ue(255)
        require(pps.ue(31) == spsId && pps.read(1) == 0) { "PPS must reference Baseline SPS" }
        pps.read(1)
        require(pps.ue(7) == 0) { "Slice groups are unsupported" }
    }

    private fun bits(encoded: String, type: Int): Bits {
        val nal = decodeCsd(encoded)
        require(nal.size in 2..3072 && nal[0].toInt() and 0x9f == type)
        val rbsp = ArrayList<Byte>(nal.size)
        var zeros = 0
        for (i in 1 until nal.size) {
            val byte = nal[i].toInt() and 255
            if (zeros >= 2 && byte == 3) {
                require(i + 1 < nal.size && (nal[i + 1].toInt() and 255) <= 3)
                zeros = 0
                continue
            }
            require(zeros < 2 || byte > 2) { "Unescaped NAL or Annex-B start code" }
            rbsp.add(nal[i])
            zeros = if (byte == 0) zeros + 1 else 0
        }
        return Bits(rbsp.toByteArray())
    }

    private class Bits(private val bytes: ByteArray) {
        private var offset = 0
        fun read(count: Int): Int {
            require(offset + count <= bytes.size * 8) { "Truncated CSD" }
            var result = 0
            repeat(count) {
                result = (result shl 1) or ((bytes[offset / 8].toInt() ushr (7 - offset % 8)) and 1)
                offset++
            }
            return result
        }
        fun ue(max: Int = 65535): Int {
            var zeros = 0
            while (read(1) == 0) { zeros++; require(zeros <= 16) }
            return ((1 shl zeros) - 1 + read(zeros)).also { require(it <= max) }
        }
    }
}
