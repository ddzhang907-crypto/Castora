package com.echo.xcast.sdk.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import com.echo.xcast.sender.ProjectionService
import com.echo.xcast.sender.SenderState
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ReceiverBrowser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

data class MirrorTarget(val id: String, val name: String, val address: String, val port: Int)
enum class MirrorPhase { IDLE, CONNECTING, WAITING_FOR_DISPLAY, PRESENTING, FAILED }
data class MirrorStatus(val phase: MirrorPhase, val deviceId: String?, val detail: String)
enum class DiscoveryIssue { PERMISSION_REQUIRED, NETWORK_UNAVAILABLE, FAILED }
fun interface DeviceListener { fun onDevices(targets: List<MirrorTarget>, issue: DiscoveryIssue?) }
fun interface MirrorListener { fun onStatus(status: MirrorStatus) }

/** Scope discovery to a visible page. Closing the subscription leaves an active projection running. */
object XCastSender {
    @JvmStatic fun discover(context: Context, listener: DeviceListener): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper())
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 37 && app.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            listener.onDevices(emptyList(), DiscoveryIssue.PERMISSION_REQUIRED)
            return AutoCloseable {}
        }
        val lan = LanConnection.current(app.getSystemService(ConnectivityManager::class.java))
        if (lan == null) {
            listener.onDevices(emptyList(), DiscoveryIssue.NETWORK_UNAVAILABLE)
            return AutoCloseable {}
        }
        var closed = false
        val lock = app.getSystemService(WifiManager::class.java).createMulticastLock("xcast-sdk-discovery")
        val browser = ReceiverBrowser({ devices ->
            if (!closed) listener.onDevices(devices.map { MirrorTarget(it.id, it.name, it.address, it.port) }, null)
        }, {
            if (!closed) {
                closed = true
                lock.release()
                listener.onDevices(emptyList(), DiscoveryIssue.FAILED)
            }
        })
        lock.acquire()
        try { browser.start(lan) } catch (failure: Exception) { lock.release(); throw failure }
        return AutoCloseable {
            check(Looper.myLooper() == Looper.getMainLooper())
            if (!closed) { closed = true; browser.stop(); lock.release() }
        }
    }

    @JvmStatic fun observe(listener: MirrorListener): AutoCloseable {
        val job = CoroutineScope(Dispatchers.Main.immediate).launch {
            ProjectionService.state.collect { listener.onStatus(status(it)) }
        }
        return AutoCloseable { job.cancel() }
    }
    @JvmStatic fun current(): MirrorStatus = status(ProjectionService.state.value)
    private fun status(value: SenderState) = MirrorStatus(when {
        value.failed -> MirrorPhase.FAILED
        !value.active -> MirrorPhase.IDLE
        value.presented -> MirrorPhase.PRESENTING
        value.sending -> MirrorPhase.WAITING_FOR_DISPLAY
        else -> MirrorPhase.CONNECTING
    }, value.deviceId, value.message)

    @JvmStatic fun pageIntent(context: Context) = Intent(context, SenderMirrorActivity::class.java)
    @JvmStatic fun captureIntent(context: Context): Intent =
        context.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()

    /** Call once with this attempt's Activity result. Cancellation preserves any existing cast. */
    @JvmStatic @JvmOverloads fun start(context: Context, target: MirrorTarget, resultCode: Int,
        consent: Intent?, withAudio: Boolean = false): Boolean {
        if (resultCode != Activity.RESULT_OK || consent == null) {
            com.echo.xcast.common.android.AndroidLogSink.i("XCastSender", "event=start_cancelled stage=projection_consent")
            return false
        }
        require(target.id.isNotBlank() && target.port in 1..65535)
        val attempt = java.util.UUID.randomUUID().toString()
        com.echo.xcast.common.android.AndroidLogSink.i("XCastSender", "event=start_requested attempt=$attempt")
        val service = Intent(context, ProjectionService::class.java)
            .putExtra(ProjectionService.ATTEMPT, attempt)
            .putExtra(ProjectionService.CONSENT, consent)
            .putExtra(ProjectionService.ENDPOINT, "${target.address}:${target.port}")
            .putExtra(ProjectionService.DEVICE_ID, target.id)
            .putExtra(ProjectionService.WITH_AUDIO, withAudio &&
                context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        try {
            context.startForegroundService(service)
        } catch (failure: RuntimeException) {
            com.echo.xcast.common.android.AndroidLogSink.e("XCastSender", "event=start_failed attempt=$attempt stage=foreground_service", failure)
            throw failure
        }
        return true
    }
    @JvmStatic fun stop(context: Context) {
        context.startService(Intent(context, ProjectionService::class.java).setAction(ProjectionService.STOP))
    }
}
