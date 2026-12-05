package app.castora.airplay

import android.content.Context
import android.util.Base64
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.aead.internal.InsecureNonceChaCha20Poly1305
import com.google.crypto.tink.integration.android.AndroidKeystore
import com.google.crypto.tink.signature.SignatureConfig
import com.google.crypto.tink.signature.Ed25519PublicKey
import com.google.crypto.tink.signature.PredefinedSignatureParameters
import com.google.crypto.tink.subtle.Ed25519Verify
import com.google.crypto.tink.subtle.X25519
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The signing key stays on Android. The native receiver owns only ephemeral connection state. */
@Synchronized
internal fun loadIdentity(context: Context): InstallationIdentity {
    val alias = "castora.airplay.identity"
    val prefs = context.getSharedPreferences("airplay_identity", Context.MODE_PRIVATE)
    val aad = alias.encodeToByteArray()
    try {
        SignatureConfig.register()
        val config = RegistryConfiguration.get()
        if (!AndroidKeystore.hasKey(alias)) AndroidKeystore.generateNewAes256GcmKey(alias)
        val wrappingKey = AndroidKeystore.getAead(alias)
        val encrypted = prefs.getString("ed25519", null)
        val handle = if (encrypted == null) {
            val keyset = KeysetHandle.generateNew(PredefinedSignatureParameters.ED25519WithRawOutput, config)
            val blob = TinkProtoKeysetFormat.serializeEncryptedKeyset(keyset, wrappingKey, aad, config)
            if (!prefs.edit().putString("ed25519", Base64.encodeToString(blob, Base64.NO_WRAP)).commit())
                throw IOException("Could not persist AirPlay identity")
            keyset
        } else {
            TinkProtoKeysetFormat.parseEncryptedKeyset(Base64.decode(encrypted, Base64.NO_WRAP), wrappingKey, aad, config)
        }
        val publicKey = handle.publicKeysetHandle.primary.key as Ed25519PublicKey
        val signer = handle.getPrimitive(config, PublicKeySign::class.java)
        val random = SecureRandom()
        return InstallationIdentity(publicKey.publicKeyBytes.toByteArray().toHexString()) { op, key, data ->
            try {
                when (op) {
                    0 -> {
                        val ephemeral = X25519.generatePrivateKey()
                        try {
                            X25519.publicFromPrivate(ephemeral) + X25519.computeSharedSecret(ephemeral, key)
                        } finally { ephemeral.fill(0) }
                    }
                    1 -> signer.sign(key)
                    2 -> {
                        Ed25519Verify(key).verify(data.copyOfRange(64, 128), data.copyOfRange(0, 64))
                        byteArrayOf(1)
                    }
                    3 -> MessageDigest.getInstance("SHA-512").digest(key)
                    4 -> Cipher.getInstance("AES/CTR/NoPadding").run {
                        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, 0, 16, "AES"), IvParameterSpec(key, 16, 16))
                        doFinal(data)
                    }
                    11 -> Cipher.getInstance("AES/CBC/NoPadding").run {
                        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, 0, 16, "AES"), IvParameterSpec(key, 16, 16))
                        doFinal(data)
                    }
                    5 -> ByteArray(key.single().toInt().coerceIn(1, 64)).also(random::nextBytes)
                    6, 7 -> srpMath(op, key, data)
                    8 -> Mac.getInstance("HmacSHA512").run {
                        init(SecretKeySpec(key, "HmacSHA512"))
                        doFinal(data)
                    }
                    9, 10 -> {
                        val cipher = InsecureNonceChaCha20Poly1305(key.copyOfRange(0, 32))
                        val nonce = key.copyOfRange(32, 44)
                        val aad = key.copyOfRange(44, key.size)
                        if (op == 9) cipher.encrypt(nonce, data, aad) else cipher.decrypt(nonce, data, aad)
                    }
                    else -> error("Unknown AirPlay cryptographic operation")
                }
            } catch (_: GeneralSecurityException) {
                byteArrayOf()
            } catch (_: IllegalStateException) {
                // Tink rejects low-order X25519 input as an illegal state on some providers.
                byteArrayOf()
            }
        }
    } catch (failure: GeneralSecurityException) {
        throw IOException("AirPlay discovery identity unavailable", failure)
    }
}

/** Platform big-integer arithmetic for SRP-6a. The native session owns inputs, proof checks and keys. */
private fun srpMath(op: Int, secret: ByteArray, input: ByteArray): ByteArray {
    fun number(bytes: ByteArray, start: Int, length: Int) = BigInteger(1, bytes.copyOfRange(start, start + length))
    fun padded(number: BigInteger): ByteArray {
        val bytes = number.toByteArray()
        return ByteArray(384).also {
            bytes.copyInto(it, (384 - bytes.size).coerceAtLeast(0), (bytes.size - 384).coerceAtLeast(0))
        }
    }
    val modulus = number(input, 0, 384)
    if (op == 6) {
        val generator = BigInteger.valueOf(5)
        val verifier = generator.modPow(number(secret, 0, 64), modulus)
        val publicKey = (number(input, 384, 64) * verifier + generator.modPow(number(secret, 64, 32), modulus)).mod(modulus)
        return padded(verifier) + padded(publicKey)
    }
    val senderPublic = number(input, 448, 384)
    if (senderPublic.signum() == 0 || senderPublic >= modulus) return byteArrayOf()
    val verifier = number(secret, 32, 384)
    val base = (senderPublic * verifier.modPow(number(input, 384, 64), modulus)).mod(modulus)
    if (base.signum() == 0) return byteArrayOf()
    return padded(base.modPow(number(secret, 0, 32), modulus))
}
