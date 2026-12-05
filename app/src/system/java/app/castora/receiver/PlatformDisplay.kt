package app.castora.receiver

import android.Manifest
import android.content.Context
import android.os.Build
import android.util.Log
import app.castora.core.CastProtocol
import com.echo.xcast.api.AudioFocusPort
import com.echo.xcast.api.RenderCapacity
import com.echo.xcast.common.android.AndroidLogSink
import com.echo.xcast.miracast.MiracastPlatformSupport
import com.echo.xcast.miracast.MiracastProtocolAdapter
import com.echo.xcast.realtime.ContainerPlaybackFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

internal fun platformDisplay(app: Context, name: String, scope: CoroutineScope,
    capacity: StateFlow<RenderCapacity>, focus: AudioFocusPort): WirelessDisplay? {
    MiracastPlatformSupport.unsupportedReason(app)?.let { Log.i("CastoraWfd", it); return null }
    val wire = MiracastProtocolAdapter(app, name, capacity, AndroidLogSink)
    val player = ContainerPlaybackFactory(wire.containers, scope, AndroidLogSink, focus)
    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    return WirelessDisplay(MirrorAdapter(CastProtocol.Miracast, wire, player, player), permission, wire.remoteInput)
}
