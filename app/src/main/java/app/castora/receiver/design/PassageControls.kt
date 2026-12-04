package app.castora.receiver.design

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Surface as TvSurface
import androidx.tv.material3.SurfaceDefaults
import app.castora.receiver.R

@Composable
internal fun BrandSignature(width: Dp) {
    Image(painterResource(R.drawable.passage_signature), stringResource(R.string.app_name),
        Modifier.width(width).aspectRatio(5.35f))
}

@Composable
internal fun Glyph(@DrawableRes id: Int, size: Dp, tint: Color) {
    Icon(painterResource(id), null, Modifier.size(size), tint = tint)
}

@Composable
internal fun tvActionWidth(label: String, minimum: Dp, trailing: Boolean = true): Dp {
    val pixels = rememberTextMeasurer().measure(label, Passage.text(20f, true), softWrap = false).size.width
    // Reserve both icons and the ring's inner padding even when the arrow is hidden.
    val chrome = if (trailing) 99.dp else 70.dp
    return maxOf(minimum, with(LocalDensity.current) { pixels.toDp() } + chrome)
}

@Composable
internal fun PassageButton(
    label: String,
    @DrawableRes icon: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    television: Boolean = false,
    primary: Boolean = false,
    trailing: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(modifier.clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)) {
        ButtonFace(label, icon, television, primary, trailing, interaction)
    }
}

@Composable
private fun ButtonFace(
    label: String, icon: Int, television: Boolean, primary: Boolean, trailing: Boolean,
    interaction: MutableInteractionSource,
) {
    val pressed by interaction.collectIsPressedAsState()
    val hasFocus by interaction.collectIsFocusedAsState()
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val focused = hasFocus && LocalWindowInfo.current.isWindowFocused && (television || keyboard)
    val bright = focused || (!television && primary)
    val fill = when { pressed -> Passage.pressed; bright -> Passage.selected; else -> Passage.action }
    val ink = if (pressed || bright) Passage.onSelected else Passage.ink
    val shape = RoundedCornerShape(Passage.radius)
    val outline = if (bright) fill else Passage.line
    val frame = Modifier.drawWithContent {
        drawContent()
        if (focused) {
            val stroke = Passage.focusWidth.toPx()
            val inset = Passage.focusGap.toPx() + stroke / 2
            drawRoundRect(Passage.focus, Offset(-inset, -inset),
                Size(size.width + inset * 2, size.height + inset * 2),
                CornerRadius(Passage.radius.toPx() + inset), style = Stroke(stroke))
        }
    }
    val content: @Composable () -> Unit = {
        Row(
            Modifier.fillMaxWidth().heightIn(min = if (television) 60.dp else 54.dp)
                .padding(horizontal = if (television) 16.dp else 15.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Glyph(icon, if (television) 23.dp else 21.dp, ink)
            Text(label, color = ink, style = Passage.text(if (television) 20f else 18f, true),
                modifier = Modifier.weight(1f))
            if (trailing) Glyph(R.drawable.passage_arrow, 20.dp, if (bright || !television) ink else Color.Transparent)
        }
    }
    val target = frame.clip(shape).border(1.dp, outline, shape)
    if (television) {
        TvSurface(modifier = target, shape = shape,
            colors = SurfaceDefaults.colors(containerColor = fill, contentColor = ink)) { content() }
    } else {
        Box(target.background(fill), contentAlignment = Alignment.CenterStart) { content() }
    }
}
