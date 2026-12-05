package com.echo.xcast.input

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.*
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

/** TLS authenticates possession; application pairing must finish before an input lease exists. */
interface TlsInputIdentity {
    val fingerprint: String
    fun trusted(peer: String): Boolean
    fun trust(peer: String)
    fun context(): SSLContext
}

class InputIdentity(context: Context) : TlsInputIdentity {
    private val preferences = context.getSharedPreferences("xcast_input_peers", Context.MODE_PRIVATE)
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "xcast-input-tls-rsa-v1"
    init {
        synchronized(InputIdentity::class.java) {
            if (!store.containsAlias(alias)) KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                    // Conscrypt signs TLS transcript digests that it has already calculated.
                    .setKeySize(2048).setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    // BoringSSL supplies the encoded PSS block through RSA/ECB/NoPadding.
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setCertificateSubject(X500Principal("CN=XCast Input"))
                    .setCertificateSerialNumber(BigInteger(128, SecureRandom()).setBit(0))
                    .setCertificateNotBefore(Date(System.currentTimeMillis() - 86400000))
                    .setCertificateNotAfter(Date(System.currentTimeMillis() + 10L * 365 * 86400000)).build())
                generateKeyPair()
            }
        }
    }
    override val fingerprint: String get() = fingerprint(store.getCertificate(alias) as X509Certificate)
    override fun trusted(peer: String) = preferences.getBoolean(peer, false)
    override fun trust(peer: String) { require(peer.matches(Regex("[0-9A-F]{64}"))); preferences.edit().putBoolean(peer, true).apply() }
    fun forgetAll() = preferences.edit().clear().apply()
    override fun context(): SSLContext {
        val keys = object : X509ExtendedKeyManager() {
            private fun rsa(type: String?) = type == "RSA" || type == "RSASSA-PSS"
            override fun getClientAliases(type: String?, issuers: Array<out java.security.Principal>?) = arrayOf(alias).takeIf { rsa(type) }
            override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?) = alias.takeIf { types?.any(::rsa) == true }
            override fun getServerAliases(type: String?, issuers: Array<out java.security.Principal>?) = arrayOf(alias).takeIf { rsa(type) }
            override fun chooseServerAlias(type: String?, issuers: Array<out java.security.Principal>?, socket: java.net.Socket?) = alias.takeIf { rsa(type) }
            override fun getCertificateChain(name: String?) = arrayOf(store.getCertificate(alias) as X509Certificate)
            override fun getPrivateKey(name: String?) = store.getKey(alias, null) as PrivateKey
        }
        val provisional = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<out X509Certificate>, auth: String) = check(chain)
            override fun checkServerTrusted(chain: Array<out X509Certificate>, auth: String) = check(chain)
            private fun check(chain: Array<out X509Certificate>) {
                require(chain.size == 1); chain[0].checkValidity(); chain[0].verify(chain[0].publicKey)
                require((chain[0].publicKey as? java.security.interfaces.RSAPublicKey)?.modulus?.bitLength()?.let { it >= 2048 } == true)
            }
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keys), arrayOf(provisional), SecureRandom()) }
    }
    companion object {
        fun forgetAll(context: Context) { context.getSharedPreferences("xcast_input_peers", Context.MODE_PRIVATE).edit().clear().apply() }
        fun fingerprint(cert: X509Certificate): String = MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded)
            .joinToString("") { "%02X".format(it.toInt() and 255) }
    }
}
