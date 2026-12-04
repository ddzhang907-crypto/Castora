package app.castora.receiver

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.castora.core.DeviceIdentity
import app.castora.core.Reception
import app.castora.receiver.design.*

@Composable
internal fun ReceiverHome(
    device: DeviceIdentity, reception: Reception, network: NetworkLink, television: Boolean, page: HomePage,
    open: (HomePage) -> Unit, openNetworkSettings: () -> Boolean, airEnabled: Boolean, toggleAir: () -> Unit,
    enabled: Boolean, toggle: () -> Unit,
) {
    val guide = remember { FocusRequester() }
    val settings = remember { FocusRequester() }
    var origin by rememberSaveable { mutableStateOf(HomePage.Guide) }
    val navigate: (HomePage) -> Unit = { destination -> origin = destination; open(destination) }
    val activeWindow = LocalWindowInfo.current.isWindowFocused
    val inputMode = LocalInputModeManager.current
    LaunchedEffect(page, television, activeWindow) {
        if (television && page == HomePage.Home && activeWindow) {
            inputMode.requestInputMode(InputMode.Keyboard)
            withFrameNanos { }
            (if (origin == HomePage.Settings) settings else guide).requestFocus()
        }
    }
    Box(Modifier.fillMaxSize()) {
        val behindPanel = television && page != HomePage.Home
        BoxWithConstraints(Modifier.fillMaxSize().background(Passage.background).safeDrawingPadding()
            .then(if (behindPanel) Modifier.clearAndSetSemantics {} else Modifier)) {
            val name = device.deviceName ?: stringResource(R.string.device_unknown)
            val wideTouch = !television && maxWidth >= 680.dp && maxWidth > maxHeight
            when {
                television -> {
                    val reading = rememberScrollState()
                    val margin = maxWidth * .058f
                    val ratio = minOf(maxWidth.value / 960, maxHeight.value / 540).coerceIn(.78f, 1.45f)
                    val guideWidth = tvActionWidth(stringResource(R.string.guide), 190.dp * ratio).coerceAtMost(maxWidth * .47f)
                    val settingsWidth = tvActionWidth(stringResource(R.string.settings), 145.dp * ratio).coerceAtMost(maxWidth * .38f)
                    PassageArtwork(Modifier.align(Alignment.TopEnd).fillMaxWidth(.615f).fillMaxHeight(.83f))
                    Column(Modifier.fillMaxSize().remoteScroll(reading).padding(horizontal = margin, vertical = maxHeight * .065f)) {
                        BrandSignature(182.dp * ratio)
                        Box(Modifier.weight(1f).fillMaxWidth(.455f), contentAlignment = Alignment.CenterStart) {
                            Column(Modifier.verticalScroll(reading).padding(vertical = 8.dp)) {
                                Identity(reception, name, network, television = true, scale = ratio)
                            }
                        }
                        HorizontalDivider(color = Passage.line)
                        Spacer(Modifier.height(16.dp * ratio))
                        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            PassageButton(stringResource(R.string.guide), R.drawable.passage_guide,
                                { navigate(HomePage.Guide) }, Modifier.width(guideWidth).focusRequester(guide)
                                    .focusProperties { canFocus = !behindPanel },
                                television = true)
                            PassageButton(stringResource(R.string.settings), R.drawable.passage_settings,
                                { navigate(HomePage.Settings) }, Modifier.width(settingsWidth).focusRequester(settings)
                                    .focusProperties { canFocus = !behindPanel },
                                television = true)
                        }
                    }
                }
                wideTouch -> {
                    val gutter = (maxWidth * .036f).coerceIn(24.dp, 54.dp)
                    val spacious = maxWidth >= 980.dp && maxHeight >= 510.dp
                    Column(Modifier.fillMaxSize().padding(horizontal = gutter, vertical = 20.dp)) {
                        BrandSignature(if (spacious) 176.dp else 158.dp)
                        Spacer(Modifier.height(24.dp))
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gutter)) {
                            val shape = RoundedCornerShape(14.dp)
                            BoxWithConstraints(Modifier.weight(1f).fillMaxHeight().clip(shape)
                                .border(1.dp, Passage.line.copy(alpha = .52f), shape)) {
                                val cardHeight = maxHeight
                                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                                    .heightIn(min = cardHeight).padding(bottom = if (spacious) 30.dp else 18.dp)) {
                                    PassageArtwork(Modifier.fillMaxWidth().height(cardHeight * .60f), closeCrop = true)
                                    Spacer(Modifier.weight(1f))
                                    Column(Modifier.padding(horizontal = if (spacious) 30.dp else 18.dp)) {
                                        Identity(reception, name, network, compact = !spacious,
                                            showExplanation = false, scale = if (spacious) 1.22f else 1f)
                                    }
                                }
                            }
                            Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(4.dp)) {
                                GuideContents(television = false, spacious = spacious)
                                Spacer(Modifier.height(15.dp))
                                PassageButton(stringResource(R.string.settings), R.drawable.passage_settings,
                                    { navigate(HomePage.Settings) }, Modifier.widthIn(max = 240.dp).fillMaxWidth())
                            }
                        }
                    }
                }
                maxWidth > maxHeight && maxWidth >= 480.dp -> {
                    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 10.dp)) {
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            Column(Modifier.weight(.82f).fillMaxHeight()) {
                                BrandSignature(128.dp)
                                PassageArtwork(Modifier.weight(1f).fillMaxWidth(), closeCrop = true)
                            }
                            Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(4.dp)) {
                                Identity(reception, name, network, compact = true)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(Passage.gap)) {
                            PassageButton(stringResource(R.string.guide), R.drawable.passage_guide,
                                { navigate(HomePage.Guide) }, Modifier.weight(1.2f), primary = true)
                            PassageButton(stringResource(R.string.settings), R.drawable.passage_settings,
                                { navigate(HomePage.Settings) }, Modifier.weight(1f))
                        }
                    }
                }
                else -> {
                    val gutter = if (maxWidth >= 600.dp) 40.dp else 24.dp
                    val compact = maxWidth < 600.dp
                    val artHeight = (maxHeight * if (maxHeight < 650.dp) .225f else .28f).coerceIn(86.dp, 284.dp)
                    val pinActions = maxHeight.value / LocalDensity.current.fontScale >= 335
                    Column(Modifier.fillMaxSize().padding(horizontal = gutter, vertical = 12.dp)
                        .then(if (pinActions) Modifier else Modifier.verticalScroll(rememberScrollState()))) {
                        Column(if (pinActions) Modifier.weight(1f).verticalScroll(rememberScrollState()) else Modifier) {
                            BrandSignature(144.dp)
                            Spacer(Modifier.height(8.dp))
                            PassageArtwork(Modifier.fillMaxWidth().height(artHeight), closeCrop = true)
                            Spacer(Modifier.height(6.dp))
                            Identity(reception, name, network, compact = compact)
                        }
                        Spacer(Modifier.height(14.dp))
                        TouchActions(navigate)
                    }
                }
            }
        }
        if (page != HomePage.Home) {
            ReceiverPanel(page, device, network, television, { open(HomePage.Home) }, openNetworkSettings, enabled, toggle, airEnabled, toggleAir)
        }
    }
}

@Composable
private fun TouchActions(navigate: (HomePage) -> Unit) {
    PassageButton(stringResource(R.string.guide), R.drawable.passage_guide, { navigate(HomePage.Guide) },
        Modifier.fillMaxWidth(), primary = true)
    Spacer(Modifier.height(Passage.gap))
    PassageButton(stringResource(R.string.settings), R.drawable.passage_settings, { navigate(HomePage.Settings) },
        Modifier.fillMaxWidth())
}

@Composable
private fun Identity(
    reception: Reception, name: String, network: NetworkLink, television: Boolean = false,
    compact: Boolean = false, showExplanation: Boolean = true, scale: Float = 1f,
) {
    val offline = network == NetworkLink.Offline
    val stateLabel = if (offline) R.string.network_offline else when (reception) {
        Reception.Unavailable -> R.string.reception_unavailable
        Reception.Inactive -> R.string.reception_inactive
        Reception.Ready -> R.string.reception_ready
        Reception.Connecting -> R.string.reception_connecting
        Reception.Active -> R.string.reception_active
    }
    val tint = if (offline) Passage.warning else Passage.accent
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(R.drawable.passage_screen, if (television) 21.dp else 18.dp, tint)
        Text(name, color = tint, style = Passage.text((if (television) 19f else 16f) * scale, true),
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    Spacer(Modifier.height(if (television) 8.dp else 6.dp))
    val titleSize = (if (television) 51f else if (compact) 39f else 46f) * scale
    Text(stringResource(stateLabel), Modifier.semantics { heading() }, color = Passage.ink,
        style = Passage.title.copy(fontSize = titleSize.sp, lineHeight = (titleSize * 1.14f).sp))
    if (!offline) {
        Spacer(Modifier.height(if (television) 9.dp else 8.dp))
        NetworkLine(network, (if (television) 18f else 16f) * scale)
    }
    if (showExplanation) {
        Spacer(Modifier.height(if (television) 15.dp else 14.dp))
        val message = when {
            network == NetworkLink.Hotspot && reception == Reception.Ready -> R.string.hotspot_ready_help
            !offline && reception == Reception.Ready -> R.string.ready_help
            !offline && reception == Reception.Inactive -> R.string.inactive_help
            !offline && reception == Reception.Unavailable -> R.string.unavailable_explanation
            !offline -> R.string.session_help
            else -> R.string.offline_connect
        }
        Text(stringResource(message),
            color = Passage.secondary, style = Passage.text(if (television) 19f * scale else 17f, leading = 1.45f))
    }
}

@Composable
internal fun NetworkLine(network: NetworkLink, size: Float) {
    val icon = when (network) {
        NetworkLink.Offline -> R.drawable.passage_offline
        NetworkLink.Wifi, NetworkLink.Hotspot -> R.drawable.passage_wifi
        NetworkLink.Ethernet -> R.drawable.passage_ethernet
        NetworkLink.Cellular -> R.drawable.passage_mobile
        NetworkLink.Vpn -> R.drawable.passage_vpn
        NetworkLink.Other, NetworkLink.Unknown -> R.drawable.passage_link
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Glyph(icon, size.dp + 2.dp, Passage.secondary)
        Text(stringResource(network.label), color = Passage.secondary, style = Passage.text(size))
    }
}
