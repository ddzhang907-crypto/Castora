package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import app.castora.core.DeviceIdentity
import app.castora.core.ReceiverState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class HomePage { Home, Guide, Settings }

internal class HomeViewModel(
    initialDevice: DeviceIdentity,
    val receiver: StateFlow<ReceiverState>,
    val network: Flow<NetworkLink>,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val identity = MutableStateFlow(initialDevice)
    val device = identity.asStateFlow()
    fun updateDevice(value: DeviceIdentity) { identity.value = value }

    // A saved T001 device-information page now lives in Settings.
    private val initialPage = if (savedState.get<Boolean>("showingDeviceInfo") == true) {
        HomePage.Settings
    } else {
        HomePage.Home
    }
    val page = savedState.getStateFlow("page", initialPage)

    fun open(page: HomePage) {
        savedState["page"] = page
    }
}
