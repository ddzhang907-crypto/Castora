package app.castora.receiver

import android.content.Context
import com.echo.xcast.api.AudioFocusPort
import com.echo.xcast.api.RenderCapacity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

@Suppress("UNUSED_PARAMETER")
internal fun platformDisplay(app: Context, name: String, scope: CoroutineScope,
    capacity: StateFlow<RenderCapacity>, focus: AudioFocusPort): WirelessDisplay? = null
