package app.castora.airplay

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryIdentityTest {
    @Test fun discoveryReloadsTheSamePublicKeyFromPrivateStorage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = loadIdentity(context)
        assertTrue(first.publicKey.matches(Regex("[0-9a-f]{64}")))
        val again = loadIdentity(context)
        assertEquals(first.publicKey, again.publicKey)
        val message = ByteArray(64) { it.toByte() }
        val signature = first.compute(1, message, byteArrayOf())
        assertEquals(64, signature.size)
        assertTrue(again.compute(2, again.publicKey.hexToByteArray(), message + signature).contentEquals(byteArrayOf(1)))
    }
}
