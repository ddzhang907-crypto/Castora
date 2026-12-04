package app.castora.receiver

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import app.castora.core.ReceiverState

internal class HomeViewModel(
    val receiver: ReceiverState,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    val showingDeviceInfo = savedState.getStateFlow(DEVICE_INFO, false)

    fun showDeviceInfo(show: Boolean) {
        savedState[DEVICE_INFO] = show
    }

    private companion object { const val DEVICE_INFO = "showingDeviceInfo" }
}
