package com.echo.xcast.sender.session

import com.echo.xcast.sender.discovery.LanConnection

import android.content.Context
import android.net.ConnectivityManager
import com.echo.xcast.sender.api.*
import com.echo.xcast.sender.core.MediaCastSession
import com.echo.xcast.sender.dlna.*
import com.echo.xcast.sender.media.*
import kotlinx.coroutines.*

/** Composition only: receiver modules are deliberately absent from this graph. */
class SenderMediaRuntime(context: Context) {
    private val preferences = context.getSharedPreferences("sender_media", Context.MODE_PRIVATE)
    val preferredDeviceId get() = preferences.getString("selected_device_id", null)
    val modeMutex = kotlinx.coroutines.sync.Mutex()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private fun lan() = LanConnection.current(connectivity)
    val catalog = AndroidMediaCatalog(context)
    val dlna = DlnaClient {
        lan()?.let { network -> network.addresses.firstOrNull()?.let {
            LanRoute(it.address, network.network, it.prefixLength, network.interfaceName)
        } }
    }
    private val publisher = HttpMediaPublisher(context, catalog) { device ->
        requireNotNull(lan()?.addresses?.firstOrNull { it.contains(java.net.InetAddress.getByName(device.address)) }) {
            "设备不在当前局域网"
        }.address
    }
    val controller = MediaCastSession(dlna, publisher, scope)
    var selected: SenderDevice? = null
        set(value) {
            field = value
            value?.let { preferences.edit().putString("selected_device_id", it.id).apply() }
        }
    var pending: (suspend () -> Unit)? = null
}
