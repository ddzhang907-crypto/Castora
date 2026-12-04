package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import app.castora.core.ReceiverState
import app.castora.core.Reception
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeViewModelTest {
    private val receiver = ReceiverState.initial("Acme", "TV", "Meeting room")
    private val link = MutableStateFlow(NetworkLink.Wifi)

    @Test fun openingGuideAndReturningCannotEnableReception() {
        val home = HomeViewModel(receiver, link, SavedStateHandle())
        assertEquals(HomePage.Home, home.page.value)
        home.open(HomePage.Guide)
        assertEquals(HomePage.Guide, home.page.value)
        home.open(HomePage.Home)
        assertEquals(HomePage.Home, home.page.value)
        assertEquals(Reception.Unavailable, home.receiver.value.reception)
    }

    @Test fun restoredSettingsKeepCurrentHardware() {
        val saved = SavedStateHandle()
        HomeViewModel(receiver, link, saved).open(HomePage.Settings)
        val restored = HomeViewModel(ReceiverState.initial(null, "Tablet"), link,
            SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }))
        assertEquals(HomePage.Settings, restored.page.value)
        assertEquals("Tablet", restored.receiver.value.deviceName)
    }

    @Test fun returningFromSystemSettingsRefreshesTheDeviceNameAndPreservesNavigation() {
        val home = HomeViewModel(receiver, link, SavedStateHandle())
        home.open(HomePage.Settings)
        home.updateDevice(ReceiverState.initial("Acme", "TV", "Upstairs"))
        assertEquals("Upstairs", home.receiver.value.deviceName)
        assertEquals("Acme TV", home.receiver.value.deviceModel)
        assertEquals(Reception.Unavailable, home.receiver.value.reception)
        assertEquals(HomePage.Settings, home.page.value)
    }

    @Test fun t001DeviceInformationRestoresToSettingsOnlyOnce() {
        val saved = SavedStateHandle(mapOf("showingDeviceInfo" to true))
        val home = HomeViewModel(receiver, link, saved)
        assertEquals(HomePage.Settings, home.page.value)
        home.open(HomePage.Home)
        assertEquals(HomePage.Home, HomeViewModel(receiver, link, saved).page.value)
    }
}
