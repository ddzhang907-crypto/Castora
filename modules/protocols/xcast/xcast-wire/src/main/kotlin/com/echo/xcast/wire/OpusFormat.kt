package com.echo.xcast.wire

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Mapping family zero, stereo, 48kHz. A live stream never carries an Ogg container. */
object OpusFormat {
    fun header(preSkip: Int = 120): ByteArray {
        require(preSkip in 0..960)
        return ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII)); put(1); put(2)
            putShort(preSkip.toShort()); putInt(48_000); putShort(0); put(0)
        }.array()
    }
    fun validate(header: ByteArray): Int {
        require(header.size == 19 && header.copyOfRange(0, 8).contentEquals("OpusHead".toByteArray(Charsets.US_ASCII)))
        val data = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).apply { position(8) }
        require(data.get().toInt() == 1 && data.get().toInt() == 2)
        val skip = data.short.toInt() and 65535
        require(skip <= 960 && data.int == 48_000 && data.short.toInt() == 0 && data.get().toInt() == 0)
        return skip
    }
}
