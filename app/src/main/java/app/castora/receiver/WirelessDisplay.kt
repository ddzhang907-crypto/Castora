package app.castora.receiver

import com.echo.xcast.api.RemoteInputPort
import kotlinx.coroutines.flow.StateFlow

internal data class DisplayOptions(val input: Boolean, val protection: Boolean)

internal class WirelessDisplay(
    val adapter: MirrorAdapter,
    val permission: String,
    val input: RemoteInputPort,
    val protectionAvailable: Boolean,
    val options: StateFlow<DisplayOptions>,
    val configure: (DisplayOptions) -> Unit,
)
