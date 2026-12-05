package com.echo.xcast.wire.transport

import com.echo.xcast.wire.uint

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream
import kotlin.io.encoding.Base64

/** Opt-in passive diagnostics. Single transport owner; no IO/logging until that owner exits. */
class TransportTrace(private val side: String, capacity: Int = 262_144) {
    private val records = LongArray(capacity * 8)
    private val crc = CRC32()
    private var count = 0
    private var overflow = 0L
    private var overheadNs = 0L
    private var maximumOverheadNs = 0L
    private val startUs = System.nanoTime() / 1000
    private val wallStartMs = System.currentTimeMillis()

    fun record(kind: Long, a: Long, b: Long, c: Long, d: Long, e: Long, f: Long, g: Long) {
        if (count == records.size / 8) { overflow++; return }
        val i = count++ * 8
        records[i] = kind; records[i + 1] = a; records[i + 2] = b; records[i + 3] = c
        records[i + 4] = d; records[i + 5] = e; records[i + 6] = f; records[i + 7] = g
    }

    /** kind 1=send syscall entry/exit; 4=receive return/processing end. Payload is never changed. */
    fun packet(kind: Long, data: ByteArray, size: Int, firstUs: Long, lastUs: Long) {
        if (size < 12 || data[0].toInt() and 0xc0 != 0x80 || data[1].toInt() and 127 !in 96..100) return
        val began = System.nanoTime()
        fun uint(at: Int): Long = (0..3).fold(0L) { value, n -> (value shl 8) or (data[at + n].toLong() and 255) }
        val sequence = ((data[2].toLong() and 255) shl 8) or (data[3].toLong() and 255)
        val identity = (sequence shl 32) or ((data[1].toLong() and 255) shl 24) or size.toLong()
        crc.reset(); crc.update(data, 0, size)
        record(kind, firstUs, lastUs, uint(8), identity, uint(4), crc.value, 0)
        val cost = System.nanoTime() - began
        overheadNs += cost; maximumOverheadNs = maxOf(maximumOverheadNs, cost)
    }

    /** Gzip and chunk checksums allow the collector to reject incomplete logcat exports. */
    fun dump(archive: ((String, ByteArray) -> Unit)? = null, output: (String) -> Unit) {
        val endUs = System.nanoTime() / 1000
        val wallEndMs = System.currentTimeMillis()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(GZIPOutputStream(bytes)).use { stream ->
            stream.writeInt(0x58435431); stream.writeInt(count)
            for (value in longArrayOf(overflow, overheadNs, maximumOverheadNs, startUs, wallStartMs, endUs, wallEndMs)) stream.writeLong(value)
            for (i in 0 until count * 8) stream.writeLong(records[i])
        }
        val compressed = bytes.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(compressed).joinToString("") { "%02x".format(it) }
        val chunks = Base64.encode(compressed).chunked(3000)
        val id = "$side-$startUs"
        archive?.invoke("transport-$id.bin.gz", compressed)
        output("BEGIN id=$id records=$count overflow=$overflow chunks=${chunks.size} sha256=$digest")
        chunks.forEachIndexed { index, chunk -> output("DATA id=$id index=$index $chunk") }
        output("END id=$id records=$count overflow=$overflow chunks=${chunks.size} sha256=$digest")
    }
}
