package com.echo.xcast.media.ts

/** Bytes are owned by the event recipient. No Android format, player or clock types cross this API. */
data class TsFormat(val pid: Int, val mime: String, val width: Int = 0, val height: Int = 0,
    val sampleRate: Int = 0, val channels: Int = 0, val csd: List<ByteArray> = emptyList(),
    val profile: Int = 0, val level: Int = 0, val frameRate: Double? = null)

sealed interface TsEvent {
    data class Format(val value: TsFormat) : TsEvent
    data class Sample(val pid: Int, val bytes: ByteArray, val ptsUs: Long?, val dtsUs: Long?,
        val keyFrame: Boolean, val receivedUs: Long) : TsEvent
    data class Damage(val pid: Int?, val reason: String) : TsEvent
}

/** 33-bit timestamps are unwrapped against one program reference, not separately per track. */
internal class TsClock {
    private var reference: Long? = null
    fun reset() { reference = null }
    fun ticks(raw: Long, advance: Boolean = true): Long {
        val last = reference
        val value = if (last == null) raw else last + ((raw - last + (1L shl 32)) and ((1L shl 33) - 1)) - (1L shl 32)
        if (advance && (last == null || value > last)) reference = value
        return value
    }
}

data class PcrPoint(val pid: Int, val ticks27Mhz: Long)
object TsPackets {
    fun pcr(packet: ByteArray, offset: Int = 0): PcrPoint? {
        require(offset >= 0 && offset + 188 <= packet.size && packet[offset] == 0x47.toByte())
        fun u(i: Int) = packet[offset + i].toInt() and 255
        if (u(3) and 32 == 0 || u(4) < 7 || u(4) > 183 || u(5) and 16 == 0) return null
        val base = (u(6).toLong() shl 25) or (u(7).toLong() shl 17) or (u(8).toLong() shl 9) or (u(9).toLong() shl 1) or (u(10).toLong() ushr 7)
        return PcrPoint(((u(1) and 31) shl 8) or u(2), base * 300 + ((u(10) and 1) shl 8) + u(11))
    }
}
