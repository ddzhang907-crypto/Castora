package com.echo.xcast.sender.capture

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.ProjectionService
import com.echo.xcast.sender.R
import com.echo.xcast.sender.session.SenderMediaRuntime
import com.echo.xcast.sender.session.SenderSessionDefaults

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.echo.xcast.sender.api.SenderDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/** Home launches system consent directly. No capture token is retained after delivery. */
internal class MirrorCaptureLauncher(
    private val activity: AppCompatActivity,
    private val runtime: SenderMediaRuntime,
    private val beforeStart: suspend () -> Unit,
    private val notice: (String) -> Unit,
) {
    private var endpoint: String? = null
    private var deviceId: String? = null
    private var withAudio = false
    private var starting = false
    val pending get() = endpoint != null || starting
    private val audioPermission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        withAudio = granted
        if (endpoint != null) requestProjection()
    }
    private val projectionConsent = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = endpoint
        val id = deviceId
        endpoint = null; deviceId = null
        if (result.resultCode == Activity.RESULT_OK && result.data != null && target != null) {
            starting = true
            activity.lifecycleScope.launch {
                try {
                    runtime.modeMutex.withLock {
                        beforeStart()
                        runtime.controller.stop(runtime.controller.state.value.generation)
                        val address = requireNotNull(com.echo.xcast.sender.discovery.ManualEndpoint.parse(target))
                        val receiver = com.echo.xcast.sdk.sender.MirrorTarget(requireNotNull(id), id, address.address, address.port)
                        com.echo.xcast.sdk.sender.XCastSender.start(activity, receiver, result.resultCode, result.data, withAudio)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    AndroidLogSink.w("XCastSender", "Cannot start screen capture", failure)
                    notice(activity.getString(R.string.mirror_failed))
                } finally { starting = false }
            }
        } else {
            AndroidLogSink.i("XCastSender", "event=start_cancelled stage=projection_consent")
            notice(activity.getString(R.string.mirror_permission_denied))
        }
    }

    fun start(device: SenderDevice) {
        if (pending || ProjectionService.state.value.let { it.active && it.deviceId == device.id }) return
        endpoint = "${device.address}:${requireNotNull(device.mirrorPort)}"
        deviceId = device.id
        withAudio = SenderSessionDefaults.WITH_AUDIO &&
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (SenderSessionDefaults.WITH_AUDIO && !withAudio) {
            activity.getSharedPreferences("permission_history", Activity.MODE_PRIVATE).edit().putBoolean("audio_requested", true).apply()
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else requestProjection()
    }

    private fun requestProjection() {
        val manager = activity.getSystemService(MediaProjectionManager::class.java)
        projectionConsent.launch(if (Build.VERSION.SDK_INT >= 34)
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) else manager.createScreenCaptureIntent())
    }

    fun save(state: Bundle) {
        state.putString("capture_endpoint", endpoint); state.putString("capture_device_id", deviceId)
        state.putBoolean("capture_audio", withAudio)
    }

    fun restore(state: Bundle?) {
        endpoint = state?.getString("capture_endpoint"); deviceId = state?.getString("capture_device_id")
        withAudio = state?.getBoolean("capture_audio") ?: false
    }
}
