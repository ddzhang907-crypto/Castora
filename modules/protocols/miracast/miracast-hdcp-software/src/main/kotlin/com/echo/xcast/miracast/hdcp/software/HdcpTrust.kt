package com.echo.xcast.miracast.hdcp.software

import java.security.PublicKey

internal object HdcpTrust {
    // Public production trust anchor, IIA 2.2 Appendix B (not a device secret).
    val production: PublicKey by lazy { HdcpCrypto.publicKey(HdcpCrypto.hex("""
        B0E9AA45F129BA0A1CBE175728EB2B4E8FD0C06AAD79980F8D438D4704B82BF4
        152156190140013BD09190629E89C2278ECFB6DBCE3F721050938C2329837B80
        64A759E861674CBCD858B8F1D4F82C379816260E4EF94EEE24DECCD14B4BC506
        7AFB4965E6C00083481E8E422A53A0F537292B5AF973C59AA1B5B5747C06DC7B
        7CDC6C6E826B4988D41B25E0EED179BD3985FA4F25EC701923C1B9A6D97E3EDA
        48A958E318141E9F307F4CA8AE5322662BBE24CB4766FC83CF5C2D1E3AABAB06
        BE05AA1A9B2DB7A654F3632B97BF93BEC1AF2139490CE93190CCC2BB3C02C4E2
        BDBD2F84639BD2DD783E90C6C5AC16772E696C77FDED8A4D6A8CA3A9256C21FD
        B2940C84AA07292646F79B3A1987E09FEB30A8F564EB07F1E9DBF9AF2C8B697E
        2E67393FF3A6E5CDDA249BA27872F0A227C3E025B4A1046A598027B5DAB4B453
        973B2899ACF496270F7F300C4AAFCB9ED87128243EBC3515BE13EBAF4301BD61
        2454349F733EB5109FC9FC80E84DE332968F88102325F3D33E6E6DBBDC2966EB
    """), byteArrayOf(3)) }
}

/** First generation SRMs (up to 5116 bytes); reject unsupported/truncated signed formats. */
internal class Revocations(bytes: ByteArray, trust: PublicKey) {
    val version: Int
    private val ids: List<ByteArray>
    init {
        require(bytes.size in 396..5116)
        fun u(i: Int) = bytes[i].toInt() and 255
        require(u(0) == 0x91 && u(1) == 0 && u(4) == 1) { "Unsupported HDCP SRM" }
        version = (u(2) shl 8) or u(3)
        val length = (u(5) shl 16) or (u(6) shl 8) or u(7)
        val count = (u(8) shl 2) or (u(9) ushr 6)
        require(length + 5 == bytes.size && bytes.size == 396 + 5 * count)
        require(u(9) and 63 == 0 && u(10) == 0 && u(11) == 0)
        require(HdcpCrypto.verify(trust, bytes.copyOfRange(0, bytes.size - 384), bytes.takeLast(384).toByteArray())) {
            "Invalid HDCP SRM signature"
        }
        ids = List(count) { bytes.copyOfRange(12 + it * 5, 17 + it * 5) }
    }
    fun check(certificate: ByteArray) {
        require(ids.none { HdcpCrypto.equal(it, certificate.copyOfRange(0, 5)) }) { "Revoked HDCP receiver" }
    }
}
