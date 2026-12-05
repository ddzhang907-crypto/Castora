package com.echo.xcast.common.android

import java.util.Locale

/** Video-only classification for APIs without hardware/software flags; no device-model whitelist.
 * Follows the codec-name heuristics in Media3 1.11.1 MediaCodecUtil. A candidate still needs
 * format capability checks and successful initialization/output; this is not proof of hardware.
 */
internal object LegacyVideoDecoderPolicy {
    private val softwarePrefixes = listOf("omx.google.", "omx.ffmpeg.", "c2.android.", "c2.google.")

    fun allowed(codec: String): Boolean {
        val name = codec.lowercase(Locale.ROOT)
        if (softwarePrefixes.any(name::startsWith) ||
            (name.startsWith("omx.sec.") && name.contains(".sw.")) ||
            name == "omx.qcom.video.decoder.hevcswvdec") return false
        return name.startsWith("omx.") || name.startsWith("c2.") || name.startsWith("arc.")
    }
}
