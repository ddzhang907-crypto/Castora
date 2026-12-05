package com.echo.xcast.media.ts

/** Container metadata only. Consumers decide how to interpret registration/private fields. */
data class PesPacket(val pid: Int, val streamType: Int, val ptsUs: Long?, val dtsUs: Long?,
    val receivedUs: Long, val payload: ByteArray, val privateData: ByteArray?, val programDescriptors: ByteArray)
data class PesPayload(val bytes: ByteArray, val privateData: ByteArray? = null) {
    init { require(privateData == null || privateData.size == 16) }
}

/** Optional caller-owned payload processing. A generation change invalidates queued media. */
data class PayloadProcessingState(val generation: Long, val ready: Boolean)
interface PesPayloadProcessor : AutoCloseable {
    val state: PayloadProcessingState
    /** Null discards this PES, e.g. when a generation changes while processing. */
    fun process(packet: PesPacket): ByteArray?
    override fun close() = Unit
}
class PayloadProcessingException(cause: Exception) : RuntimeException("PES payload processing failed", cause)

object PesHeaders {
    fun privateData(bytes: ByteArray, payloadOffset: Int): ByteArray? {
        require(bytes.size >= 9 && payloadOffset in 9..bytes.size)
        val flags = bytes[7].toInt() and 255
        var p = 9 + when (flags ushr 6) { 2 -> 5; 3 -> 10; else -> 0 }
        if (flags and 32 != 0) p += 6
        if (flags and 16 != 0) p += 3
        if (flags and 8 != 0) p++
        if (flags and 4 != 0) p++
        if (flags and 2 != 0) p += 2
        require(p <= payloadOffset)
        if (flags and 1 == 0) return null
        require(p < payloadOffset)
        val extension = bytes[p++].toInt() and 255
        if (extension and 128 == 0) return null
        require(p + 16 <= payloadOffset)
        return bytes.copyOfRange(p, p + 16)
    }
}
