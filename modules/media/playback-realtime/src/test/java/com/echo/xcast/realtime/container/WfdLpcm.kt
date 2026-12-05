package com.echo.xcast.realtime.container

object WfdLpcm {
    data class Decoded(val sampleRate: Int, val pcm: ByteArray)
    fun isTruncated(packet: ByteArray, size: Int): Boolean {
        require(size in 0..packet.size)
        if (size < 4) return true
        validateHeader(packet)
        return size < 4 + (packet[1].toInt() and 255) * 80 * 4
    }
    private fun validateHeader(packet: ByteArray): Int {
        require(packet[0].toInt() and 255 == 0xa0) { "Invalid WFD LPCM header" }
        val count = packet[1].toInt() and 255
        val config = packet[3].toInt() and 255
        require(count > 0 && config ushr 6 == 0 && config and 7 == 1) { "WFD LPCM requires PCM16 stereo" }
        return when (config shr 3 and 7) { 1 -> 44100; 2 -> 48000; else -> error("Unsupported LPCM sample rate") }
    }
    fun decode(packet: ByteArray, size: Int = packet.size): Decoded {
        require(size in 4..packet.size) { "Invalid WFD LPCM header" }
        val count = packet[1].toInt() and 255
        val rate = validateHeader(packet)
        require(size == 4 + count * 80 * 4) { "Incomplete WFD LPCM access units" }
        val pcm = ByteArray(size - 4)
        for (index in pcm.indices step 2) { pcm[index] = packet[index + 5]; pcm[index + 1] = packet[index + 4] }
        return Decoded(rate, pcm)
    }
}
