package app.castora.receiver.design

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.castora.receiver.R

internal object Passage {
    val background = Color(0xFF091B22)
    val ink = Color(0xFFF2F8F3)
    val secondary = Color(0xFFDEEBE8)
    val accent = Color(0xFFCBF3DF)
    val selected = Color(0xFFDAF6E4)
    val onSelected = Color(0xFF102521)
    val action = Color(0xFF19343D)
    val panel = Color(0xFF142B35)
    val line = Color(0xFF71898C)
    val focus = Color(0xFFF1FFF3)
    val pressed = Color(0xFFB8DFCF)
    val warning = Color(0xFFFFE6B9)
    val radius = 12.dp
    val gap = 12.dp
    val focusWidth = 2.5.dp
    val focusGap = 2.dp

    private val family = FontFamily(
        Font(R.font.passage_regular, FontWeight.Normal),
        Font(R.font.passage_semibold, FontWeight.SemiBold),
    )
    fun text(size: Float, strong: Boolean = false, leading: Float = 1.32f, tracking: Float = 0f) = TextStyle(
        fontFamily = family,
        fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
        fontSize = size.sp, lineHeight = (size * leading).sp, letterSpacing = (size * tracking).sp,
    )
    val title = text(46f, true, 1.12f, -.043f)
    val section = text(30f, true, 1.18f, -.032f)
    val body = text(18f, leading = 1.45f)
    val label = text(17f, true)
    val small = text(15f)
}

private val colors = darkColorScheme(
    primary = Passage.accent, onPrimary = Passage.onSelected,
    background = Passage.background, onBackground = Passage.ink,
    surface = Passage.panel, onSurface = Passage.ink, onSurfaceVariant = Passage.secondary,
    outline = Passage.line,
)

@Composable
internal fun PassageTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
