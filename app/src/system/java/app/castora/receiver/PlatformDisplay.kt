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
import com.echo.xcast.miracast.hdcp.HdcpProvider
import com.echo.xcast.miracast.hdcp.HdcpRole
import com.echo.xcast.miracast.hdcp.software.SoftwareHdcpProvider
import com.echo.xcast.miracast.sink.SinkExtensions
import com.echo.xcast.playback.hdcp.SoftwareHdcpPlaybackFactory
import com.echo.xcast.realtime.ContainerPlaybackFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.DataInputStream

internal fun platformDisplay(app: Context, name: String, scope: CoroutineScope,
    capacity: StateFlow<RenderCapacity>, focus: AudioFocusPort): WirelessDisplay? {
    MiracastPlatformSupport.unsupportedReason(app)?.let { Log.i("CastoraWfd", it); return null }
    val hdcp = provisionedReceiver(app)
    val available = hdcp.capability(HdcpRole.RX).available
    val prefs = app.getSharedPreferences("miracast_extensions", Context.MODE_PRIVATE)
    val options = MutableStateFlow(DisplayOptions(prefs.getBoolean("uibc", false), available && prefs.getBoolean("hdcp", false)))
    val wire = MiracastProtocolAdapter(app, name, capacity, AndroidLogSink, hdcpProvider = hdcp,
        extensions = { options.value.let { SinkExtensions(uibc = it.input, hdcp = it.protection) } })
    val player = ContainerPlaybackFactory(wire.containers, scope, AndroidLogSink, focus)
    val secured = if (available) SoftwareHdcpPlaybackFactory(wire.containers, wire.protectedSessions::get, scope, focus, AndroidLogSink) else null
    val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION
    return WirelessDisplay(MirrorAdapter(CastProtocol.Miracast, wire, player, player,
        protectedMirror = secured?.let { ProtectedMirror(it, it) }), permission, wire.remoteInput, available, options) { next ->
        options.value = next.copy(protection = next.protection && available)
        if (!next.input) wire.disableInput()
        prefs.edit().putBoolean("uibc", next.input).putBoolean("hdcp", options.value.protection).apply()
    }
}

/** OEM provisions a receiver-specific credential into app-private storage, independently of APK signing. */
private fun provisionedReceiver(app: Context): HdcpProvider {
    if (Build.VERSION.SDK_INT < 26) return HdcpProvider.NONE
    val file = app.noBackupFilesDir.resolve("miracast/receiver.identity")
    if (!file.isFile) return HdcpProvider.NONE
    val bytes = ByteArray(900)
    return try {
        DataInputStream(file.inputStream()).use { it.readFully(bytes); require(it.read() == -1) }
        SoftwareHdcpProvider.fromBundle(bytes)
    } catch (_: Exception) {
        Log.w("CastoraWfd", "Provisioned HDCP receiver identity did not pass validation")
        HdcpProvider.NONE
    } finally { bytes.fill(0) }
}
