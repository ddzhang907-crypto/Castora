package app.castora.receiver

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.castora.receiver.design.PassageTheme

class MainActivity : ComponentActivity() {
    private val host get() = (application as CastoraApplication).receiving
    private var requestAir = false
    private val requestLan = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (requestAir) host.enableAir(allowed) else host.enable(allowed)
        if (!allowed) android.widget.Toast.makeText(this, R.string.lan_denied, android.widget.Toast.LENGTH_LONG).show()
    }
    override fun onStart() { super.onStart(); host.enter() }
    override fun onStop() { host.leave(); super.onStop() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestAir = savedInstanceState?.getBoolean("airPermission") ?: false
        val bar = getColor(R.color.passage_background)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(bar), navigationBarStyle = SystemBarStyle.dark(bar))
        val tv = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
        if (tv) WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        setContent {
            val home = viewModel {
                HomeViewModel(deviceIdentity(), host.receiver.state,
                    host.network, createSavedStateHandle())
            }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { home.updateDevice(deviceIdentity()); host.refreshPermission() }
            val device by home.device.collectAsStateWithLifecycle()
            val receiver by home.receiver.collectAsStateWithLifecycle()
            val page by home.page.collectAsStateWithLifecycle()
            val enabled by host.enabled.collectAsStateWithLifecycle()
            val airEnabled by host.airEnabled.collectAsStateWithLifecycle()
            val item by host.playback.presentation.collectAsStateWithLifecycle()
            DisposableEffect(item?.id) {
                window.decorView.keepScreenOn = item != null
                onDispose { window.decorView.keepScreenOn = false }
            }
            val clock by host.playback.clock.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val network by home.network.collectAsStateWithLifecycle(NetworkLink.Unknown)
            val television = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                Configuration.UI_MODE_TYPE_TELEVISION
            PassageTheme {
                val playing = item
                if (playing != null) PlaybackScreen(playing,clock,host.playback,television,
                    { action, position -> scope.launch { host.receiver.control(playing.id,action,position) } },
                    { scope.launch { host.receiver.end(playing.id) } })
                else ReceiverHome(device, receiver.reception, network, television, page, home::open, ::openNetworkSettings,
                    airEnabled && host.hasPermission(), {
                        if (airEnabled && host.hasPermission()) host.enableAir(false)
                        else if (host.hasPermission()) host.enableAir(true)
                        else { requestAir = true; requestLan.launch(LAN_PERMISSION) }
                    }, enabled && host.hasPermission()) {
                    if (enabled && host.hasPermission()) host.enable(false)
                    else if (host.hasPermission()) host.enable(true)
                    else { requestAir = false; requestLan.launch(LAN_PERMISSION) }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("airPermission", requestAir)
        super.onSaveInstanceState(outState)
    }

    private fun openNetworkSettings(): Boolean {
        for (action in listOf(Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try {
                startActivity(Intent(action))
                return true
            } catch (_: ActivityNotFoundException) {
                // TV and touch system images expose different settings activities.
            } catch (_: SecurityException) {
                // A managed device can restrict one of the settings activities.
            }
        }
        return false
    }
}
