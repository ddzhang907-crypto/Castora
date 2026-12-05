package com.echo.xcast.miracast.wire

/** IIA 2.2 control stream, not HDMI/DDC messages. Sizes include the message ID. */
object HdcpMessages {
    const val AKE_INIT = 2
    const val CERT = 3
    const val NO_STORED_KM = 4
    const val STORED_KM = 5
    const val RRX = 6
    const val H_PRIME = 7
    const val PAIRING = 8
    const val LC_INIT = 9
    const val L_PRIME = 10
    const val SKE = 11
    const val AUTH_STATUS = 18
    const val TX_INFO = 19
    const val RX_INFO = 20
    fun size(id: Int): Int = when (id) {
        AKE_INIT, RRX, LC_INIT -> 9
        CERT -> 524
        NO_STORED_KM -> 129
        STORED_KM, H_PRIME, L_PRIME -> 33
        PAIRING -> 17
        SKE -> 25
        AUTH_STATUS -> 4
        TX_INFO, RX_INFO -> 6
        else -> throw IllegalArgumentException("Unsupported HDCP message $id")
    }
    fun message(id: Int, body: ByteArray): ByteArray = (byteArrayOf(id.toByte()) + body).also {
        require(it.size == size(id)) { "Invalid HDCP message length" }
    }
    fun info(id: Int) = message(id, byteArrayOf(0, 6, 2, 0, 0)) // 2.2, no locality precompute
    fun validate(bytes: ByteArray) {
        require(bytes.isNotEmpty())
        val id = bytes[0].toInt() and 255
        if (id in listOf(TX_INFO, RX_INFO, AUTH_STATUS)) {
            require(bytes.size in size(id)..1024)
            require(((bytes[1].toInt() and 255) shl 8 or (bytes[2].toInt() and 255)) == bytes.size)
        } else {
            require(bytes.size == size(id))
        }
    }
}

/** Bounded incremental framing handles arbitrary TCP segmentation and coalescing. */
class HdcpMessageDecoder {
    private val pending = ByteArray(1024)
    private var used = 0
    private var expected = 0
    val hasPartialMessage: Boolean get() = used != 0
    fun feed(bytes: ByteArray, emit: (ByteArray) -> Unit) {
        for (byte in bytes) {
            if (used == 0) expected = HdcpMessages.size(byte.toInt() and 255)
            pending[used++] = byte
            if (used == 3 && pending[0].toInt() in listOf(HdcpMessages.TX_INFO, HdcpMessages.RX_INFO, HdcpMessages.AUTH_STATUS)) {
                expected = ((pending[1].toInt() and 255) shl 8) or (pending[2].toInt() and 255)
                require(expected in HdcpMessages.size(pending[0].toInt())..pending.size)
            }
            if (used == expected) {
                val message = pending.copyOf(used)
                used = 0
                HdcpMessages.validate(message)
                emit(message)
            }
        }
    }
    fun finish() { require(used == 0) { "Truncated HDCP control message" } }
}
