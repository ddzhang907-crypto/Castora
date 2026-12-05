package com.echo.xcast.common.android

/** Prefer platform AAC implementations to avoid shared vendor audio-decoder instance limits.
 * Candidates must already satisfy MIME/format/security requirements. Video never uses this order.
 */
object AudioDecoderPreference {
    fun <T> order(mime: String, candidates: List<T>, name: (T) -> String): List<T> {
        if (mime != "audio/mp4a-latm") return candidates
        val platform = setOf("OMX.google.aac.decoder", "c2.android.aac.decoder")
        if (candidates.none { name(it) in platform }) return candidates
        return candidates.sortedBy { if (name(it) in platform) 0 else 1 }
    }
}
