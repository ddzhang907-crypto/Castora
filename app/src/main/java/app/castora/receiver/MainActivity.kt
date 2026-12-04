package app.castora.receiver

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.Border
import androidx.tv.material3.Button as TvButton
import androidx.tv.material3.ButtonDefaults as TvButtonDefaults
import androidx.tv.material3.Text as TvText
import app.castora.core.ReceiverState
import app.castora.core.Reception

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val home = viewModel {
                HomeViewModel(ReceiverState.initial(Build.MANUFACTURER, Build.MODEL), createSavedStateHandle())
            }
            val details by home.showingDeviceInfo.collectAsStateWithLifecycle()
            BackHandler(enabled = details) { home.showDeviceInfo(false) }
            ReceiverScreen(home.receiver, details, onToggleDetails = { home.showDeviceInfo(!details) })
        }
    }
}

@Composable
private fun ReceiverScreen(receiver: ReceiverState, details: Boolean, onToggleDetails: () -> Unit) {
    val television = LocalConfiguration.current.uiMode and
        Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
    val dark = television || isSystemInDarkTheme()
    val colors = if (dark) DarkColors else LightColors
    MaterialTheme(colorScheme = colors) {
        Box(
            Modifier.fillMaxSize().background(colors.background).safeDrawingPadding()
                .padding(horizontal = if (television) 48.dp else 24.dp),
            contentAlignment = if (television) Alignment.CenterStart else Alignment.Center,
        ) {
            key(details) {
                Column(
                    Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(vertical = if (television) 32.dp else 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(stringResource(R.string.app_name), color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.titleMedium)
                    val title = if (details) R.string.device_info else when (receiver.reception) {
                        Reception.Unavailable -> R.string.reception_unavailable
                    }
                    Text(
                        text = stringResource(title),
                        modifier = Modifier.semantics { heading() },
                        color = colors.onBackground,
                        style = if (television) MaterialTheme.typography.displaySmall else MaterialTheme.typography.headlineLarge,
                    )
                    val deviceName = receiver.deviceName ?: stringResource(R.string.device_unknown)
                    if (details) {
                        DeviceField(stringResource(R.string.device_model), deviceName)
                        DeviceField(stringResource(R.string.android_version), Build.VERSION.RELEASE)
                        DeviceField(stringResource(R.string.app_version), BuildConfig.VERSION_NAME)
                    } else {
                        Text(stringResource(R.string.unavailable_explanation), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge)
                        DeviceField(stringResource(R.string.device_model), deviceName)
                    }
                    Spacer(Modifier.height(4.dp))
                    PageAction(stringResource(if (details) R.string.back else R.string.device_info), television, onToggleDetails)
                }
            }
        }
    }
}

@Composable
private fun PageAction(label: String, television: Boolean, onClick: () -> Unit) {
    if (television) {
        val focus = remember { FocusRequester() }
        var focused by remember { mutableStateOf(false) }
        val colors = MaterialTheme.colorScheme
        val focusRing = Border(BorderStroke(2.dp, colors.onBackground), inset = 3.dp, shape = CircleShape)
        TvButton(
            onClick = onClick,
            modifier = Modifier.focusRequester(focus).onFocusChanged { focused = it.isFocused },
            colors = TvButtonDefaults.colors(
                containerColor = if (focused) colors.onBackground else colors.surfaceVariant,
                contentColor = if (focused) colors.background else colors.onSurfaceVariant,
                focusedContainerColor = colors.onBackground,
                focusedContentColor = colors.background,
            ),
            border = TvButtonDefaults.border(
                border = if (focused) focusRing else Border.None,
                focusedBorder = focusRing,
            ),
        ) { TvText(label) }
        LaunchedEffect(focus) { focus.requestFocus() }
    } else {
        Button(onClick = onClick, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
    }
}

private val LightColors = lightColorScheme(
    background = Color(0xFFF8F9FA),
    onBackground = Color(0xFF191C20),
    primary = Color(0xFF334351),
    onPrimary = Color.White,
)

private val DarkColors = darkColorScheme(
    background = Color(0xFF191C20),
    onBackground = Color(0xFFF2F3F5),
    primary = Color(0xFFD7DFE8),
    onPrimary = Color(0xFF1C2630),
)

@Composable
private fun DeviceField(label: String, value: String) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Text(value, color = MaterialTheme.colorScheme.onBackground, style = MaterialTheme.typography.titleMedium)
    }
}
