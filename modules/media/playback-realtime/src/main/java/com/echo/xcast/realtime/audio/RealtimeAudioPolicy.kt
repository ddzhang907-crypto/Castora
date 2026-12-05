package com.echo.xcast.realtime.audio

import com.echo.xcast.api.MediaTrack

/** Independent of protocol and Android codec selection; only the P4 mirror subset. */
internal object RealtimeAudioPolicy {
    const val MAX_AU_BYTES = 64 * 1024
    // Shared arrival-to-output ceiling with native AirPlay and the PCM ring.
    // This is a capacity/expiry bound, not a fixed prebuffer or a PTS delay.
    const val MAX_AGE_US = 500_000L
    const val BUFFER_MS = 20

    fun supported(track: MediaTrack): Boolean = runCatching {
        if (track.mimeType == "audio/opus") {
            require(track.sampleRate == 48000 && track.channels == 2 && track.bitDepth == 16)
            require(track.codecSpecificData.single().copyBytes().size == 19)
        } else if (track.mimeType == "audio/raw") {
            require(track.sampleRate in listOf(44100, 48000) && track.channels == 2 && track.bitDepth == 16)
        } else profile(track)
    }.isSuccess

    fun profile(track: MediaTrack): Int {
        require(track.mimeType == "audio/mp4a-latm" && track.sampleRate in listOf(44100, 48000) &&
            track.channels == 2 && track.bitDepth == 16) { "Unsupported mirror audio format" }
        val csd = track.codecSpecificData.single().copyBytes()
        require(csd.size >= 2)
        val first = csd[0].toInt() and 255
        val objectType = if (first shr 3 == 31) 32 + ((first and 7) shl 3) + ((csd[1].toInt() and 255) shr 5)
            else first shr 3
        require(objectType == 2 || objectType == 39) { "Unsupported AAC object type: $objectType" }
        // AAC-LC AudioSpecificConfig must agree with the negotiated/output format.
        if (objectType == 2) {
            val frequency = ((first and 7) shl 1) or ((csd[1].toInt() and 255) shr 7)
            require(frequency == if (track.sampleRate == 48000) 3 else 4) { "AAC sample rate differs from CSD" }
            require(((csd[1].toInt() and 0x78) shr 3) == 2) { "AAC must be stereo" }
        }
        return objectType
    }

    fun stale(receivedUs: Long, nowUs: Long, maxAgeUs: Long = MAX_AGE_US) = receivedUs > 0 && nowUs - receivedUs > maxAgeUs

    // AAC may retain one or more AUs awaiting lookahead. A network pause is not
    // a decoder stall: require a full input allowance and age from its newest AU.
    fun decoderStalled(inFlight: Int, newestSubmittedUs: Long?, nowUs: Long, budgetUs: Long) =
        inFlight >= 4 && newestSubmittedUs != null && nowUs - newestSubmittedUs > budgetUs
}
