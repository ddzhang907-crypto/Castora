package app.castora.receiver.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import app.castora.receiver.R

internal object Castora {
    val paper = Color(0xFFF5F6F8)
    val ink = Color(0xFF202532)
    val secondary = Color(0xFF525D70)
    val line = Color(0xFFC8D0DA)
    val blue = Color(0xFF334E83)
    val primary = Color(0xFF283F70)
    val focus = Color(0xFF4567A4)
    val tint = Color(0xFFE2E9F5)
    val soft = Color(0xFFE7EBF0)
    val warning = Color(0xFF805025)
    val matte = Color(0xFF171A20)
    val musicInk = Color(0xFF342D36)
    private val family =
        FontFamily(Font(R.font.passage_regular), Font(R.font.passage_semibold, FontWeight.SemiBold))

    fun text(size: Int, strong: Boolean = false, leading: Float = 1.4f) =
        TextStyle(
            fontFamily = family,
            fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
            fontSize = size.sp,
            lineHeight = (size * leading).sp,
            letterSpacing = if (size >= 27) (-size * .035f).sp else 0.sp,
        )
}

private val palette =
    lightColorScheme(
        primary = Castora.primary,
        onPrimary = Color.White,
        background = Castora.paper,
        surface = Castora.paper,
        onBackground = Castora.ink,
        onSurface = Castora.ink,
    )

@Composable
internal fun CastoraFrame(tv: Boolean, fullscreen: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = palette) {
        // Transient bars overlay the fullscreen canvas. Its bounds depend on the physical safe area.
        val insets = if (fullscreen) WindowInsets.displayCutout.union(WindowInsets.waterfall)
                     else WindowInsets.safeDrawing
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Castora.matte).windowInsetsPadding(insets),
            contentAlignment = Alignment.Center,
        ) {
            val landscape = maxWidth > maxHeight
            val width = if (landscape) minOf(maxWidth, maxHeight * (16f / 9)) else maxWidth
            val height = if (landscape) width * (9f / 16) else maxHeight
            val density = LocalDensity.current
            Box(Modifier.size(width, height).clipToBounds().background(Castora.paper)) {
                if (tv && landscape) {
                    val tvDensity = with(density) { Density(width.toPx() / 960f, fontScale) }
                    CompositionLocalProvider(LocalDensity provides tvDensity) { content() }
                } else content()
            }
        }
    }
}
