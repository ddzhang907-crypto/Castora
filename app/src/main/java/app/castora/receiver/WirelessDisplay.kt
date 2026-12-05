package app.castora.receiver

import com.echo.xcast.api.RemoteInputPort

internal class WirelessDisplay(
    val adapter: MirrorAdapter,
    val permission: String,
    val input: RemoteInputPort,
)
