package app.castora.receiver

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.*
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.castora.core.*
import app.castora.receiver.design.*
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val host
        get() = (application as CastoraApplication).receiving

    private val permissionPrefs by lazy { getSharedPreferences("receiver", MODE_PRIVATE) }
    private val requestLan =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            host.refreshPermission()
            if (allowed) enableRequested() else toast(R.string.lan_denied)
        }
    private var awaitingSettingsGrant = false

    private fun enableRequested() =
        host.select(host.choice.value.protocols.ifEmpty { CastProtocol.entries.toSet() })

    private fun toggleReceiving(checked: Boolean) {
        when {
            checked -> host.select(emptySet())
            host.hasPermission() -> enableRequested()
            permissionPrefs.getBoolean("asked_lan", false) &&
                !shouldShowRequestPermissionRationale(LAN_PERMISSION) -> {
                awaitingSettingsGrant =
                    openSettings(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            "package:$packageName".toUri(),
                        )
                    )
                if (!awaitingSettingsGrant) toast(R.string.cast_check_settings)
            }
            else -> {
                permissionPrefs.edit { putBoolean("asked_lan", true) }
                requestLan.launch(LAN_PERMISSION)
            }
        }
    }

    private fun toast(id: Int) {
        Toast.makeText(this, id, Toast.LENGTH_LONG).show()
    }

    override fun onStart() {
        super.onStart()
        host.enter()
    }

    override fun onStop() {
        host.leave()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (awaitingSettingsGrant) {
            awaitingSettingsGrant = false
            if (host.hasPermission()) enableRequested()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("awaiting_lan_grant", awaitingSettingsGrant)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        awaitingSettingsGrant = savedInstanceState?.getBoolean("awaiting_lan_grant") == true
        val bar = getColor(R.color.passage_background)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(bar),
            navigationBarStyle = SystemBarStyle.dark(bar),
        )
        if (
            resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                Configuration.UI_MODE_TYPE_TELEVISION
        )
            WindowCompat.getInsetsController(window, window.decorView)
                .hide(WindowInsetsCompat.Type.systemBars())
        setContent {
            val home = viewModel {
                HomeViewModel(
                    deviceIdentity(),
                    host.receiver.state,
                    host.network,
                    createSavedStateHandle(),
                )
            }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                home.updateDevice(deviceIdentity())
                host.refreshNetwork()
            }
            val device by home.device.collectAsStateWithLifecycle()
            val receiver by home.receiver.collectAsStateWithLifecycle()
            val page by home.page.collectAsStateWithLifecycle()
            val choice by host.choice.collectAsStateWithLifecycle()
            val allowed by host.permission.collectAsStateWithLifecycle()
            val lan by host.hasLan.collectAsStateWithLifecycle(false)
            val network by home.network.collectAsStateWithLifecycle(NetworkLink.Unknown)
            val item by host.playback.presentation.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val tv =
                LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                    Configuration.UI_MODE_TYPE_TELEVISION
            DisposableEffect(item?.id) {
                window.decorView.keepScreenOn = item != null
                onDispose { window.decorView.keepScreenOn = false }
            }
            CastoraFrame(tv) {
                val media = item
                if (media != null)
                    key(media.id) {
                        val clock by host.playback.clock.collectAsStateWithLifecycle()
                        val commands =
                            receiver.sessions.firstOrNull { it.id == media.id }?.commands.orEmpty()
                        PlaybackScreen(
                            media,
                            clock,
                            commands,
                            host.playback,
                            tv,
                            { cmd, pos ->
                                scope.launch {
                                    val result = host.receiver.control(media.id, cmd, pos)
                                    if (
                                        result != ControlResult.Accepted &&
                                            host.playback.presentation.value?.id == media.id
                                    )
                                        toast(R.string.cast_command_failed)
                                }
                            },
                            { scope.launch { host.receiver.end(media.id) } },
                        )
                    }
                else {
                    val status =
                        homeStatus(
                            choice.protocols,
                            allowed,
                            lan,
                            receiver.reception,
                            receiver.protocols,
                        )
                    val checked =
                        choice.protocols.isNotEmpty() && allowed && status != HomeStatus.Failed
                    var confirmOff by rememberSaveable { mutableStateOf(false) }
                    ReceiverHome(
                        device.deviceName ?: "Castora",
                        status,
                        network,
                        tv,
                        page,
                        home::open,
                        { openNetworkSettings(network) },
                        checked,
                        {
                            if (checked && receiver.sessions.isNotEmpty()) confirmOff = true
                            else toggleReceiving(checked)
                        },
                    )
                    if (confirmOff)
                        ConfirmCast(
                            getString(R.string.cast_disable_title),
                            getString(R.string.cast_disable_body),
                            getString(R.string.cast_cancel),
                            getString(R.string.cast_turn_off),
                            tv,
                            { confirmOff = false },
                            {
                                confirmOff = false
                                toggleReceiving(true)
                            },
                        )
                }
            }
        }
    }

    private fun openSettings(intent: Intent) =
        try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun openNetworkSettings(link: NetworkLink) {
        val actions =
            if (link == NetworkLink.Wifi || link == NetworkLink.Offline)
                listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)
            else listOf(Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_WIFI_SETTINGS)
        if (actions.none { openSettings(Intent(it)) }) toast(R.string.network_settings_unavailable)
    }
}
