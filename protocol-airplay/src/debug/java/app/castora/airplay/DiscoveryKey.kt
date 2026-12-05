package app.castora.airplay

import android.content.Context
import android.util.Base64
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.integration.android.AndroidKeystore
import com.google.crypto.tink.signature.Ed25519PrivateKeyManager
import com.google.crypto.tink.signature.Ed25519PublicKey
import com.google.crypto.tink.signature.PredefinedSignatureParameters
import java.io.IOException
import java.security.GeneralSecurityException

/** The pairing identity belongs to this installation. Only the public half crosses into discovery. */
@Synchronized
internal fun discoveryPublicKey(context: Context): String {
    val alias = "castora.airplay.identity"
    val prefs = context.getSharedPreferences("airplay_identity", Context.MODE_PRIVATE)
    val aad = alias.encodeToByteArray()
    try {
        Ed25519PrivateKeyManager.registerPair(true)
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
        return publicKey.publicKeyBytes.toByteArray().toHexString()
    } catch (failure: GeneralSecurityException) {
        throw IOException("AirPlay discovery identity unavailable", failure)
    }
}
