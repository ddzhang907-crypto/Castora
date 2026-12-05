package app.castora.receiver

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.*
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.castora.core.*
import app.castora.receiver.design.*
import kotlinx.coroutines.launch

class MainActivity : BaseActivity() {
    private val host
        get() = (application as CastoraApplication).receiving

    private val permissionPrefs by lazy { getSharedPreferences("receiver", MODE_PRIVATE) }
    private val requestLan =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            host.refreshPermission()
            if (allowed) enableRequested() else toast(R.string.lan_denied)
        }
    private var awaitingSettingsGrant = false

    private val requestNearby = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        host.refreshPermission()
        if (!host.hasNearbyPermission()) toast(R.string.display_permission_needed)
    }

    private fun enableRequested() {
        host.select(host.choice.value.protocols.ifEmpty { host.supported })
        host.mirrors.display?.permission?.takeUnless { host.hasNearbyPermission() }?.let {
            requestNearby.launch(if (it == android.Manifest.permission.ACCESS_FINE_LOCATION)
                arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION, it) else arrayOf(it))
        }
    }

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
        host.refreshPermission()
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
            val localMedia by host.playback.presentation.collectAsStateWithLifecycle()
            val appleMedia by host.airPlayback.presentation.collectAsStateWithLifecycle()
            val mirrors by host.mirrors.tiles.collectAsStateWithLifecycle()
            val webGuide by host.mirrors.guide.collectAsStateWithLifecycle()
            var showWeb by rememberSaveable { mutableStateOf(false) }
            val sources = buildList {
                localMedia?.let { add(WallSource(it.id, it.media.title.ifBlank { "DLNA" }, controller = host.playback, presentation = it)) }
                appleMedia?.let { add(WallSource(it.id, it.media.title.ifBlank { "AirPlay" }, controller = host.airPlayback, presentation = it)) }
                mirrors.forEach { tile ->
                    val title = if (receiver.sessions.any { it.id == tile.id && it.protocol == CastProtocol.Webcast })
                        getString(R.string.web_share) else tile.title
                    add(WallSource(tile.id, title, mirror = tile))
                }
            }.sortedBy { s -> receiver.sessions.indexOfFirst { it.id == s.id } }
            val item = localMedia ?: appleMedia
            val player = if (localMedia != null) host.playback else host.airPlayback
            val scope = rememberCoroutineScope()
            val tv =
                LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                    Configuration.UI_MODE_TYPE_TELEVISION
            DisposableEffect(sources.isNotEmpty()) {
                window.decorView.keepScreenOn = sources.isNotEmpty()
                onDispose { window.decorView.keepScreenOn = false }
            }
            CastoraFrame(tv, isFullscreen) {
                val media = item
                if (sources.size > 1 || mirrors.isNotEmpty()) MirrorWall(sources, receiver, host, tv)
                else if (media != null)
                    key(media.id) {
                        val clock by player.clock.collectAsStateWithLifecycle()
                        val commands =
                            receiver.sessions.firstOrNull { it.id == media.id }?.commands.orEmpty()
                        PlaybackScreen(
                            media,
                            clock,
                            commands,
                            player,
                            tv,
                            { cmd, pos ->
                                scope.launch {
                                    val result = host.receiver.control(media.id, cmd, pos)
                                    if (
                                        result != ControlResult.Accepted &&
                                            player.presentation.value?.id == media.id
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
                        choice.protocols.isNotEmpty() && (allowed || receiver.protocols[CastProtocol.Miracast] == ListenerState.Listening) && status != HomeStatus.Failed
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
                        webCode = if (webGuide.online && !webGuide.busy) webGuide.code else null,
                        displayReady = receiver.protocols[CastProtocol.Miracast] == ListenerState.Listening,
                        display = host.mirrors.display,
                        showWeb = { showWeb = true },
                    )
                    if (showWeb) WebPairing(webGuide, tv) { showWeb = false }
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
