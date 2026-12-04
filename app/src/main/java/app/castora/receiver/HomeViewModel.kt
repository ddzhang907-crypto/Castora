package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import app.castora.core.ReceiverState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class HomePage { Home, Guide, Settings }

internal class HomeViewModel(
    initialReceiver: ReceiverState,
    val network: Flow<NetworkLink>,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val device = MutableStateFlow(initialReceiver)
    val receiver = device.asStateFlow()
    fun updateDevice(state: ReceiverState) { device.value = state }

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
