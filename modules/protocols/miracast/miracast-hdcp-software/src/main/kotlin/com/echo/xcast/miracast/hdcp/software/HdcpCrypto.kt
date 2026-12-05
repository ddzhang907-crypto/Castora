package com.echo.xcast.miracast.hdcp.software

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.Key
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.MGF1ParameterSpec
import java.security.spec.RSAPrivateCrtKeySpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

internal object HdcpCrypto {
    private val random = SecureRandom()
    fun random(size: Int) = ByteArray(size).also(random::nextBytes)
    fun xor(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size)
        return ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }
    }
    fun aes(key: ByteArray, input: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")); doFinal(input)
    }
    fun hmac(key: ByteArray, input: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(input)
    }
    fun oaep(key: Key, input: ByteArray, decrypt: Boolean): ByteArray = Cipher.getInstance("RSA/ECB/OAEPPadding").run {
        // Android providers may otherwise default MGF1 to SHA-1 even with a SHA-256 alias.
        init(if (decrypt) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, key,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        doFinal(input)
    }
    fun dkey(km: ByteArray, rtx: ByteArray, rrx: ByteArray, index: Int, rn: ByteArray = ByteArray(8)): ByteArray {
        val iv = rtx + rrx
        iv[15] = (iv[15].toInt() xor index).toByte()
        val key = xor(km, ByteArray(8) + rn)
        return try { aes(key, iv) } finally { key.fill(0) }
    }
    fun kd(km: ByteArray, rtx: ByteArray, rrx: ByteArray) = dkey(km, rtx, rrx, 0) + dkey(km, rtx, rrx, 1)
    fun h(kd: ByteArray, rtx: ByteArray, rxInfo: ByteArray, txInfo: ByteArray, descriptor: Int) =
        hmac(kd, if (descriptor == 1) rtx + rxInfo + txInfo else rtx)
    fun l(kd: ByteArray, rrx: ByteArray, rn: ByteArray): ByteArray {
        val key = xor(kd, ByteArray(24) + rrx)
        return try { hmac(key, rn) } finally { key.fill(0) }
    }
    fun crypt(key: ByteArray, riv: ByteArray, stream: Int, input: Long, payload: ByteArray): ByteArray {
        val iv = riv.copyOf(16)
        val streamBytes = ByteBuffer.allocate(4).putInt(stream).array()
        repeat(4) { iv[4 + it] = (iv[4 + it].toInt() xor streamBytes[it].toInt()).toByte() }
        ByteBuffer.wrap(iv).putLong(8, input)
        return Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(payload)
        }
    }
    fun verify(trust: PublicKey, body: ByteArray, signature: ByteArray): Boolean = Signature.getInstance("SHA256withRSA").run {
        initVerify(trust); update(body); verify(signature)
    }
    fun publicKey(n: ByteArray, e: ByteArray): PublicKey = KeyFactory.getInstance("RSA").generatePublic(
        RSAPublicKeySpec(BigInteger(1, n), BigInteger(1, e)))
    fun equal(a: ByteArray, b: ByteArray) = MessageDigest.isEqual(a, b)
    fun selfTest() {
        val zero = ByteArray(16)
        check(aes(zero, zero).contentEquals(hex("66e94bd4ef8a2c3b884cfa59ca342b2e")))
        check(hmac(ByteArray(20) { 0x0b }, "Hi There".toByteArray()).contentEquals(
            hex("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")))
    }
    fun hex(value: String) = value.filterNot(Char::isWhitespace).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

internal class ReceiverIdentity(val certificate: ByteArray, val privateKey: PrivateKey, val kh: ByteArray) {
    companion object {
        fun load(encrypted: ByteArray, wrappingKey: ByteArray, trust: PublicKey): ReceiverIdentity {
            require(encrypted.size == 864 && wrappingKey.size == 16)
            val bytes = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(wrappingKey, "AES"), IvParameterSpec(ByteArray(16)))
                doFinal(encrypted)
            }
            try {
                val cert = bytes.copyOfRange(0, 522)
                verifyCertificate(cert, trust)
                fun number(start: Int, size: Int) = BigInteger(1, bytes.copyOfRange(start, start + size))
                val n = number(5, 128); val e = number(133, 3)
                val p = number(522, 64); val q = number(586, 64)
                require(n == p * q) { "HDCP certificate/private key mismatch" }
                val d = e.modInverse((p - BigInteger.ONE) * (q - BigInteger.ONE))
                val dp = number(650, 64); val dq = number(714, 64); val qi = number(778, 64)
                require(dp == d.mod(p - BigInteger.ONE) && dq == d.mod(q - BigInteger.ONE) && qi == q.modInverse(p))
                val key = KeyFactory.getInstance("RSA").generatePrivate(RSAPrivateCrtKeySpec(n, e, d, p, q, dp, dq, qi))
                val encoded = d.toByteArray().takeLast(128).toByteArray()
                val padded = ByteArray(128); encoded.copyInto(padded, 128 - encoded.size)
                val kh = MessageDigest.getInstance("SHA-256").digest(padded).copyOfRange(16, 32)
                padded.fill(0); encoded.fill(0)
                // Exercise OAEP on the actual provider and identity before advertising RX.
                val test = HdcpCrypto.random(16)
                try { require(HdcpCrypto.equal(test, HdcpCrypto.oaep(key,
                    HdcpCrypto.oaep(HdcpCrypto.publicKey(cert.copyOfRange(5, 133), cert.copyOfRange(133, 136)), test, false), true))) }
                finally { test.fill(0) }
                return ReceiverIdentity(cert, key, kh)
            } finally { bytes.fill(0) }
        }
        fun verifyCertificate(cert: ByteArray, trust: PublicKey) {
            require(cert.size == 522 && cert[136].toInt() and 0xff in listOf(0, 16) && cert[137] == 0.toByte())
            require(HdcpCrypto.verify(trust, cert.copyOfRange(0, 138), cert.copyOfRange(138, 522))) { "Invalid HDCP certificate signature" }
        }
    }
}
