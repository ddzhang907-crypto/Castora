package com.echo.xcast.miracast.wire

/** WFD 2.1 §6.1.22 and MS-WFDPE §2.7.1.1 use distinct grammars and CEA/VESA tables. */
data class WfdVideoMode(val mime: String, val profile: Int, val width: Int, val height: Int, val fps: Int) {
    val hevc get() = mime == "video/hevc"
}

class ExtendedVideoFormats(val modes: List<WfdVideoMode>) {
    private fun table(mode: WfdVideoMode): Int = if (mode.width == 2560 && mode.height == 1440) 1 else 0
    private fun index(mode: WfdVideoMode, r2: Boolean): Int = when (mode.width to mode.height) {
        640 to 480 -> 0
        1280 to 720 -> if (mode.fps == 60) 6 else 5
        1920 to 1080 -> if (mode.fps == 60) 8 else 7
        2560 to 1440 -> if (r2) { if (mode.fps == 60) 31 else 30 } else { if (mode.fps == 60) 30 else 29 }
        3840 to 2160 -> if (r2) { if (mode.fps == 60) 21 else 19 } else { if (mode.fps == 60) 18 else 17 }
        else -> error("Unsupported WFD mode")
    }
    private fun level(mode: WfdVideoMode, r2: Boolean): Int = if (mode.hevc) {
        if (r2) when { mode.width > 1920 -> if (mode.fps == 60) 4 else 3; mode.fps == 60 -> 2; else -> 1 }
        else when { mode.width > 1920 -> if (mode.fps == 60) 6 else 5; mode.fps == 60 -> 3; else -> 2 }
    } else when { mode.width > 2560 -> if (mode.fps == 60) 7 else 6; mode.width > 1920 -> if (mode.fps == 60) 7 else 5; mode.width > 1280 -> if (mode.fps == 60) 4 else 2; mode.fps == 60 -> 1; else -> 0 }
    private fun hex(value: Long, size: Int) = value.toString(16).padStart(size, '0')
    fun encode(r2: Boolean): String? {
        if (modes.isEmpty()) return null
        // Prefer a timing available in every advertised codec; keep each codec's full mode list.
        val nativeModes = if (r2) {
            val codecs = modes.map { it.mime }.toSet()
            modes.groupBy { Triple(it.width, it.height, it.fps) }.values
                .filter { group -> group.map { it.mime }.toSet() == codecs }.flatten()
        } else modes
        // Keep the interoperable FHD60 native timing when available, without limiting UHD support.
        val preferred = (if (r2) nativeModes.firstOrNull {
            it.width == 1920 && it.height == 1080 && it.fps == 60
        } else null) ?: nativeModes.ifEmpty { modes }.maxBy { it.width.toLong() * it.height * it.fps }
        // WFD 2.1 Table 74 uses bits 1:0 for the table and bits 7:2 for its index.
        // The Microsoft extension retains the older three-bit table field.
        val native = (index(preferred, r2) shl (if (r2) 2 else 3)) or table(preferred)
        val tuples = modes.groupBy { it.mime to it.profile }.values.map { group ->
            val mode = group.first()
            fun mask(kind: Int) = group.filter { table(it) == kind }.fold(0L) { bits, m -> bits or (1L shl index(m, r2)) }
            val prefix = if (r2) "${if (mode.hevc) "02" else "01"} ${hex(mode.profile.toLong(), 2)}"
                else hex((if (mode.hevc) 4 else mode.profile).toLong(), 4)
            "$prefix ${hex(1L shl group.maxOf { level(it, r2) }, 4)} " +
                "${hex(mask(0), if (r2) 12 else 10)} ${hex(mask(1), if (r2) 12 else 10)} ${"0".repeat(if (r2) 12 else 8)} 00 0000 0000 00" +
                if (r2) "" else " none none"
        }
        return if (r2) "${hex(native.toLong(), 2)} ${tuples.joinToString(", ")} 00"
            else "${hex(native.toLong(), 4)} 00 ${tuples.joinToString(", ")}"
    }
    fun select(value: String, r2: Boolean): WfdVideoMode {
        require(value.length <= 1024 && ',' !in value)
        val f = value.trim().split(Regex("\\s+"))
        require(f.size == if (r2) 12 else 13) { "Malformed extended WFD video selection" }
        fun number(at: Int, size: Int): Long {
            require(f[at].matches(Regex("[0-9a-fA-F]{$size}")))
            return f[at].toLong(16)
        }
        number(0, if (r2) 2 else 4)
        val hevc: Boolean
        val profile: Int
        if (r2) { val codec = number(1, 2); require(codec == 1L || codec == 2L); hevc = codec == 2L; profile = number(2, 2).toInt() }
        else { require(number(1, 2) == 0L); val p = number(2, 4).toInt(); hevc = p == 4; profile = if (hevc) 1 else p }
        val selectedLevel = number(3, 4)
        require(selectedLevel != 0L && selectedLevel.countOneBits() == 1)
        val cea = number(4, if (r2) 12 else 10)
        val vesa = number(5, if (r2) 12 else 10)
        require(cea.countOneBits() + vesa.countOneBits() == 1 && number(6, if (r2) 12 else 8) == 0L)
        number(7, 2); require(number(8, 4) == 0L); number(9, 4); require(number(10, 2) == 0L)
        if (r2) require(number(11, 2) == 0L) else require(f[11] == "none" && f[12] == "none")
        val candidate = requireNotNull(modes.singleOrNull {
            it.hevc == hevc && it.profile == profile && (if (table(it) == 0) cea else vesa) == 1L shl index(it, r2)
        }) { "Unadvertised WFD video mode" }
        val maxLevel = modes.filter { it.mime == candidate.mime && it.profile == profile }.maxOf { level(it, r2) }
        require(selectedLevel >= 1L shl level(candidate, r2) && selectedLevel <= 1L shl maxLevel)
        return candidate
    }
}
