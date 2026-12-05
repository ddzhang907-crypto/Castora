package app.castora.airplay

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryIdentityTest {
    @Test fun discoveryReloadsTheSamePublicKeyFromPrivateStorage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = discoveryPublicKey(context)
        assertTrue(first.matches(Regex("[0-9a-f]{64}")))
        assertEquals(first, discoveryPublicKey(context))
    }
}
