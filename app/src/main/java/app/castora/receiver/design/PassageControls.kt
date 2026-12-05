package app.castora.receiver.design

import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Surface as TvSurface
import androidx.tv.material3.SurfaceDefaults
import app.castora.receiver.R

@Composable
internal fun Glyph(@DrawableRes icon: Int, size: Dp = 20.dp, tint: Color = Castora.ink) {
    Icon(painterResource(icon), null, Modifier.size(size), tint = tint)
}

@Composable
internal fun Brand() {
    Row(
        Modifier.clearAndSetSemantics { contentDescription = "Castora 映界" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(R.drawable.cast_mark, 31.dp, Castora.primary)
        Spacer(Modifier.width(5.dp))
        Text("Castora", style = Castora.text(24, true), color = Castora.ink)
        Spacer(Modifier.width(9.dp))
        Text("映界", style = Castora.text(13, true), color = Castora.secondary)
    }
}

internal enum class PillTone {
    Primary,
    Soft,
    Quiet,
    Selected,
    Destructive,
    Video,
    Music,
}

internal fun Modifier.focusRing(active: Boolean, color: Color): Modifier = drawWithContent {
    drawContent()
    if (!active) return@drawWithContent
    val gap = 3.dp.toPx()
    val stroke = 2.dp.toPx()
    drawRoundRect(
        color,
        Offset(-gap, -gap),
        Size(size.width + gap * 2, size.height + gap * 2),
        CornerRadius(size.height / 2 + gap),
        style = Stroke(stroke),
    )
}

@Composable
internal fun Pill(
    label: String,
    click: () -> Unit,
    modifier: Modifier = Modifier,
    tone: PillTone = PillTone.Soft,
    icon: Int? = null,
    tail: Int? = null,
    iconOnly: Boolean = false,
    enabled: Boolean = true,
    tv: Boolean = false,
    selected: Boolean? = null,
    small: Boolean = false,
    inkOverride: Color? = null,
) {
    val interactions = remember { MutableInteractionSource() }
    val target =
        modifier
            .clickable(
                interactionSource = interactions,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = click,
            )
            .semantics {
                if (iconOnly) contentDescription = label
                selected?.let { this.selected = it }
            }
    Box(target, contentAlignment = Alignment.Center, propagateMinConstraints = true) {
        PillFace(label, tone, icon, tail, iconOnly, enabled, tv, small, inkOverride, interactions)
    }
}

@Composable
private fun PillFace(
    label: String,
    tone: PillTone,
    icon: Int?,
    tail: Int?,
    iconOnly: Boolean,
    enabled: Boolean,
    tv: Boolean,
    small: Boolean,
    inkOverride: Color?,
    interactions: MutableInteractionSource,
) {
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val ring =
        focused &&
            LocalWindowInfo.current.isWindowFocused &&
            (tv || LocalInputModeManager.current.inputMode == InputMode.Keyboard)
    val fill =
        when (tone) {
            PillTone.Primary -> Castora.primary
            PillTone.Soft -> Castora.soft
            PillTone.Selected -> Castora.tint
            PillTone.Quiet -> Color.Transparent
            PillTone.Destructive -> Color(0xFFF0E2E1)
            PillTone.Video -> Color(0xE0202633)
            PillTone.Music -> Color(0xFFD6CFCA)
        }
    val ink =
        inkOverride
            ?: when (tone) {
                PillTone.Primary,
                PillTone.Video -> Color.White
                PillTone.Selected -> Castora.primary
                PillTone.Destructive -> Color(0xFF973B34)
                else -> Castora.ink
            }
    val background by
        animateColorAsState(if (pressed) fill.copy(alpha = .72f) else fill, label = "press")
    val shape = CircleShape
    val faceHeight = if (!small) 48.dp else if (tv) 39.dp else 34.dp
    val touchInset = if (tv) 0.dp else (48.dp - faceHeight) / 2
    val decoration =
        Modifier.padding(horizontal = if (iconOnly) touchInset else 0.dp, vertical = touchInset)
            .alpha(if (enabled) 1f else .43f)
            .focusRing(ring, if (tone == PillTone.Video) Color.White else Castora.focus)
            .clip(shape)
    val face: @Composable () -> Unit = {
        Row(
            Modifier.heightIn(min = faceHeight)
                .then(if (iconOnly) Modifier.width(faceHeight) else Modifier)
                .padding(
                    horizontal = if (iconOnly) 0.dp else if (small) 12.dp else 18.dp,
                    vertical = 4.dp,
                ),
            horizontalArrangement = Arrangement.spacedBy(if (small) 5.dp else 8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon?.let { Glyph(it, if (small) 16.dp else 19.dp, ink) }
            if (!iconOnly)
                Text(
                    label,
                    style = Castora.text(if (small) 14 else 16, true),
                    color = ink,
                    textAlign = TextAlign.Center,
                )
            tail?.let { Glyph(it, if (small) 14.dp else 17.dp, ink) }
        }
    }
    if (tv) {
        TvSurface(
            modifier = decoration,
            shape = shape,
            colors = SurfaceDefaults.colors(containerColor = background, contentColor = ink),
        ) {
            face()
        }
    } else Box(decoration.background(background), contentAlignment = Alignment.Center) { face() }
}

@Composable
internal fun FocusOn(requester: FocusRequester, tv: Boolean, key: Any? = Unit) {
    val window = LocalWindowInfo.current.isWindowFocused
    val mode = LocalInputModeManager.current
    LaunchedEffect(window, tv, key) {
        if (tv && window) {
            if (mode.inputMode != InputMode.Keyboard) mode.requestInputMode(InputMode.Keyboard)
            withFrameNanos {}
            requester.requestFocus()
        }
    }
}

@Composable
internal fun ConfirmCast(
    title: String,
    body: String,
    cancelLabel: String,
    acceptLabel: String,
    tv: Boolean,
    dismiss: () -> Unit,
    accept: () -> Unit,
) {
    Dialog(onDismissRequest = dismiss) {
        val cancel = remember { FocusRequester() }
        Column(
            Modifier.widthIn(max = 405.dp)
                .fillMaxWidth()
                .background(Castora.paper, RoundedCornerShape(28.dp))
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(47.dp).background(Castora.tint, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Glyph(R.drawable.cast_end, 24.dp, Castora.blue)
            }
            Text(
                title,
                style = Castora.text(26, true),
                textAlign = TextAlign.Center,
                color = Castora.ink,
            )
            Text(
                body,
                style = Castora.text(16),
                textAlign = TextAlign.Center,
                color = Castora.secondary,
            )
            Spacer(Modifier.height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(
                    cancelLabel,
                    dismiss,
                    Modifier.weight(1f).focusRequester(cancel),
                    PillTone.Primary,
                    tv = tv,
                )
                Pill(acceptLabel, accept, Modifier.weight(1f), PillTone.Destructive, tv = tv)
            }
        }
        FocusOn(cancel, tv)
    }
}
