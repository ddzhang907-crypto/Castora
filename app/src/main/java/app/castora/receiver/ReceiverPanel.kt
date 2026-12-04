package app.castora.receiver

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.castora.core.DeviceIdentity
import app.castora.receiver.design.*

@Composable
internal fun ReceiverPanel(
    page: HomePage, device: DeviceIdentity, network: NetworkLink, television: Boolean,
    dismiss: () -> Unit, openNetworkSettings: () -> Boolean, enabled: Boolean, toggle: () -> Unit,
    airEnabled: Boolean, toggleAir: () -> Unit,
) {
    val guide = page == HomePage.Guide
    val initial = remember { FocusRequester() }
    var systemSettingsUnavailable by remember { mutableStateOf(false) }
    val title = stringResource(if (guide) R.string.guide else R.string.settings)
    val surface: @Composable () -> Unit = {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()
            .semantics { paneTitle = title }
            .padding(horizontal = if (television) 38.dp else 16.dp, vertical = if (television) 22.dp else 12.dp),
            contentAlignment = Alignment.Center) {
            val short = maxHeight < 420.dp
            val wideSettings = !guide && maxWidth >= 780.dp && !short && LocalDensity.current.fontScale <= 1.35f
            val reading = rememberScrollState()
            val shape = RoundedCornerShape(16.dp)
            val panelWidth = when {
                wideSettings -> 812.dp
                television -> 552.dp
                else -> 520.dp
            }
            Column(Modifier.widthIn(max = panelWidth).fillMaxWidth()
                .then(if (television) Modifier.remoteScroll(reading) else Modifier)
                .background(Passage.panel, shape).border(1.dp, Passage.line, shape)
                .padding(horizontal = if (television) 30.dp else 20.dp, vertical = if (short) 12.dp else 20.dp)) {
                Column(Modifier.weight(1f, fill = false).verticalScroll(reading)) {
                    if (guide) {
                        GuideContents(television)
                    } else {
                        PanelTitle(R.string.settings, R.drawable.passage_settings)
                        if (wideSettings) {
                            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                                Column(Modifier.weight(1f)) { ReceiverSwitches(television, enabled, toggle, airEnabled, toggleAir) }
                                Column(Modifier.weight(1f)) { DeviceDetails(device, network) }
                            }
                        } else {
                            ReceiverSwitches(television, enabled, toggle, airEnabled, toggleAir)
                            DeviceDetails(device, network)
                        }
                        if (systemSettingsUnavailable) {
                            Text(stringResource(R.string.network_settings_unavailable), color = Passage.warning,
                                style = Passage.small)
                        }
                    }
                }
                Spacer(Modifier.height(if (short) 8.dp else 16.dp))
                val sideBySide = this@BoxWithConstraints.maxWidth >= 460.dp
                val systemAction: @Composable (Modifier) -> Unit = { mod ->
                    PassageButton(stringResource(R.string.network_settings), R.drawable.passage_external,
                        { systemSettingsUnavailable = !openNetworkSettings() }, mod, television, trailing = false)
                }
                val backAction: @Composable (Modifier) -> Unit = { mod ->
                    PassageButton(stringResource(R.string.back), R.drawable.passage_back, dismiss,
                        mod.focusRequester(initial), television, primary = true, trailing = false)
                }
                if (sideBySide) {
                    val backWidth = if (television) {
                        tvActionWidth(stringResource(R.string.back), 142.dp, trailing = false)
                    } else 142.dp
                    Row(horizontalArrangement = Arrangement.spacedBy(Passage.gap)) {
                        if (!guide) systemAction(Modifier.weight(1.5f))
                        backAction(if (guide) Modifier.width(backWidth) else Modifier.weight(1f))
                    }
                } else {
                    if (!guide) {
                        systemAction(Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                    }
                    backAction(Modifier.fillMaxWidth())
                }
            }
            val activeWindow = LocalWindowInfo.current.isWindowFocused
            LaunchedEffect(television, activeWindow) {
                if (television && activeWindow) initial.requestFocus()
            }
        }
    }
    if (television) {
        // Keep the D-pad in one Android window across opening and closing the panel.
        BackHandler(onBack = dismiss)
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .73f))) {
            Spacer(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } })
            surface()
        }
    } else {
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) { surface() }
    }
}

@Composable
private fun ReceiverSwitches(
    television: Boolean, dlnaEnabled: Boolean, toggleDlna: () -> Unit,
    airEnabled: Boolean, toggleAir: () -> Unit,
) {
    val button = Modifier.fillMaxWidth().padding(vertical = 5.dp)
    PassageButton(stringResource(if (dlnaEnabled) R.string.dlna_disable else R.string.dlna_enable),
        R.drawable.passage_link, toggleDlna, button, television, trailing = false)
    PassageButton(stringResource(if (airEnabled) R.string.air_disable else R.string.air_enable),
        R.drawable.passage_link, toggleAir, button, television, trailing = false)
    Text(stringResource(R.string.air_scope), Modifier.padding(top = 4.dp, bottom = 9.dp),
        color = Passage.secondary, style = Passage.small)
}

@Composable
private fun DeviceDetails(device: DeviceIdentity, network: NetworkLink) {
    Detail(R.string.device_name, device.deviceName ?: stringResource(R.string.device_unknown))
    Detail(R.string.device_model, device.deviceModel ?: stringResource(R.string.model_unknown))
    Detail(R.string.network_label, stringResource(network.label))
    Detail(R.string.android_version, Build.VERSION.RELEASE)
    Detail(R.string.app_version, BuildConfig.VERSION_NAME)
}

@Composable
private fun PanelTitle(title: Int, icon: Int, spacious: Boolean = false) {
    Glyph(icon, if (spacious) 34.dp else 26.dp, Passage.accent)
    Spacer(Modifier.height(7.dp))
    Text(stringResource(title), Modifier.semantics { heading() }, color = Passage.ink,
        style = if (spacious) Passage.text(42f, true, 1.18f, -.032f) else Passage.section)
    Spacer(Modifier.height(if (spacious) 20.dp else 10.dp))
}

@Composable
internal fun GuideContents(television: Boolean, spacious: Boolean = false) {
    PanelTitle(R.string.guide, R.drawable.passage_guide, spacious)
    GuideStep("01", R.string.guide_network_title, R.string.guide_network_body, television, spacious)
    GuideStep("02", R.string.guide_source_title, R.string.guide_source_body, television, spacious)
    GuideStep("03", R.string.guide_receiver_title, R.string.guide_receiver_body, television, spacious)
}

@Composable
private fun GuideStep(number: String, title: Int, message: Int, television: Boolean, spacious: Boolean) {
    HorizontalDivider(color = Passage.line.copy(alpha = .65f))
    Row(Modifier.padding(vertical = if (spacious) 16.dp else if (television) 8.dp else 10.dp)
        .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(number, color = Passage.accent, style = Passage.small)
        Column {
            Text(stringResource(title), color = Passage.ink, style = if (spacious) Passage.text(22f, true) else Passage.label)
            Spacer(Modifier.height(2.dp))
            Text(stringResource(message), color = Passage.secondary,
                style = Passage.text(if (spacious) 18f else if (television) 15.5f else 15f))
        }
    }
}

@Composable
private fun Detail(label: Int, value: String) {
    HorizontalDivider(color = Passage.line.copy(alpha = .65f))
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(.92f), color = Passage.secondary, style = Passage.small)
        Text(value, Modifier.weight(1.25f), color = Passage.ink, style = Passage.label)
    }
}
