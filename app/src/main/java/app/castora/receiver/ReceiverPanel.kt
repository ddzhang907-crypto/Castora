package app.castora.receiver

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.castora.receiver.design.*

@Composable
internal fun ReceiverSettings(
    status: HomeStatus,
    checked: Boolean,
    toggle: () -> Unit,
    tv: Boolean,
    display: WirelessDisplay? = null,
) {
    val initial = remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val roomy = maxWidth >= 480.dp
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.widthIn(max = 528.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(5.dp)
                ) {
                    Text(
                        stringResource(R.string.settings),
                        Modifier.semantics { heading() },
                        style = Castora.text(if (roomy) 42 else 34, true),
                        color = Castora.ink,
                    )
                    Spacer(Modifier.height(22.dp))
                    HorizontalDivider(color = Castora.line)
                    Spacer(Modifier.height(15.dp))
                    val label = stringResource(R.string.cast_receiving)
                    val hint =
                        stringResource(
                            when (status) {
                                HomeStatus.Ready, HomeStatus.Busy -> R.string.cast_on_help
                                HomeStatus.Off -> R.string.cast_switch_off
                                else -> status.hint
                            }
                        )
                    val interaction = remember { MutableInteractionSource() }
                    val focused by interaction.collectIsFocusedAsState()
                    Row(
                        Modifier.fillMaxWidth()
                            .focusRequester(initial)
                            .toggleable(
                                checked,
                                interactionSource = interaction,
                                indication = null,
                                role = Role.Switch,
                                onValueChange = { toggle() },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (roomy)
                            Box(
                                Modifier.size(52.dp).background(Castora.tint, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Glyph(R.drawable.cast_cast, 25.dp, Castora.blue)
                            }
                        Column(Modifier.weight(1f)) {
                            Text(label, style = Castora.text(20, true), color = Castora.ink)
                            Text(hint, style = Castora.text(15), color = Castora.secondary)
                        }
                        val x by animateDpAsState(if (checked) 23.dp else 3.dp, label = "switch")
                        Box(
                            Modifier.padding(6.dp)
                                .focusRing(focused, Castora.focus)
                                .size(50.dp, 30.dp)
                                .background(
                                    if (checked) Castora.blue else Color(0xFF858D9B),
                                    CircleShape,
                                )
                        ) {
                            Box(
                                Modifier.offset {
                                        androidx.compose.ui.unit.IntOffset(
                                            x.roundToPx(),
                                            3.dp.roundToPx(),
                                        )
                                    }
                                    .size(24.dp)
                                    .background(Color.White, CircleShape)
                            )
                        }
                    }
                    if (display != null) {
                        val options by display.options.collectAsState()
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Pill(stringResource(R.string.display_input), { display.configure(options.copy(input = !options.input)) },
                                selected = options.input, tv = tv, small = true,
                                tone = if (options.input) PillTone.Selected else PillTone.Quiet)
                            Pill(stringResource(R.string.display_protection), { display.configure(options.copy(protection = !options.protection)) },
                                selected = options.protection, enabled = display.protectionAvailable, tv = tv, small = true,
                                tone = if (options.protection) PillTone.Selected else PillTone.Quiet)
                        }
                        Text(stringResource(if (display.protectionAvailable) R.string.display_next_connection else R.string.display_identity_needed),
                            style = Castora.text(14), color = Castora.secondary)
                    }
                }
            }
            Text(
                stringResource(R.string.cast_version, BuildConfig.VERSION_NAME),
                Modifier.align(Alignment.End).padding(bottom = 18.dp),
                color = Castora.secondary,
                style = Castora.text(13),
            )
        }
    }
    FocusOn(initial, tv)
}
