package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import app.castora.core.ReceiverState
import app.castora.core.Reception
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeViewModelTest {
    private val receiver = ReceiverState.initial("Acme", "TV")

    @Test fun openingAndLeavingDetailsKeepsReceptionUnavailable() {
        val home = HomeViewModel(receiver, SavedStateHandle())
        assertFalse(home.showingDeviceInfo.value)
        home.showDeviceInfo(true)
        assertTrue(home.showingDeviceInfo.value)
        home.showDeviceInfo(false)
        assertFalse(home.showingDeviceInfo.value)
        assertEquals(Reception.Unavailable, home.receiver.reception)
    }

    @Test fun restoredNavigationUsesNewDeviceMetadata() {
        val savedState = SavedStateHandle()
        HomeViewModel(receiver, savedState).showDeviceInfo(true)
        val restoredState = SavedStateHandle(savedState.keys().associateWith { savedState.get<Any?>(it) })
        val restored = HomeViewModel(ReceiverState.initial(null, "Tablet"), restoredState)
        assertTrue(restored.showingDeviceInfo.value)
        assertEquals("Tablet", restored.receiver.deviceName)
        assertEquals(Reception.Unavailable, restored.receiver.reception)
    }
}
