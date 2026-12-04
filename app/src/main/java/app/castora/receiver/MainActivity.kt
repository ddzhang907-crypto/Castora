package app.castora.receiver

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.castora.core.DeviceIdentity
import app.castora.receiver.design.PassageTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bar = getColor(R.color.passage_background)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(bar), navigationBarStyle = SystemBarStyle.dark(bar))
        val tv = resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
        if (tv) WindowCompat.getInsetsController(window, window.decorView).hide(WindowInsetsCompat.Type.systemBars())
        setContent {
            val home = viewModel {
                HomeViewModel(currentDevice(), (application as CastoraApplication).receiver.state,
                    observeNetwork(applicationContext), createSavedStateHandle())
            }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { home.updateDevice(currentDevice()) }
            val device by home.device.collectAsStateWithLifecycle()
            val receiver by home.receiver.collectAsStateWithLifecycle()
            val page by home.page.collectAsStateWithLifecycle()
            val network by home.network.collectAsStateWithLifecycle(NetworkLink.Unknown)
            val television = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK ==
                Configuration.UI_MODE_TYPE_TELEVISION
            PassageTheme {
                ReceiverHome(device, receiver.reception, network, television, page, home::open, ::openNetworkSettings)
            }
        }
    }

    private fun currentDevice(): DeviceIdentity {
        val systemName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)
        } else null
        return DeviceIdentity.from(Build.MANUFACTURER, Build.MODEL, systemName)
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
