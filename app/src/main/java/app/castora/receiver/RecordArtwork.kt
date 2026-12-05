package app.castora.receiver

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.castora.media.Presentation
import app.castora.receiver.design.*
import kotlinx.coroutines.isActive

@Composable
internal fun MusicScene(item: Presentation, playing: Boolean, status: Int, wide: Boolean) {
    val disc: @Composable (Modifier) -> Unit = { modifier ->
        BoxWithConstraints(modifier.aspectRatio(350f / 265)) {
            val width = maxWidth
            val angle = remember(item.id) { Animatable(0f) }
            LaunchedEffect(playing) {
                if (!playing || coroutineContext[MotionDurationScale]?.scaleFactor == 0f)
                    return@LaunchedEffect
                while (isActive) {
                    angle.animateTo(
                        360f,
                        tween(
                            ((360f - angle.value) / 360f * 22000).toInt().coerceAtLeast(1),
                            easing = LinearEasing,
                        ),
                    )
                    angle.snapTo(0f)
                }
            }
            val arm by animateFloatAsState(if (playing) 0f else -28f, tween(550), label = "tonearm")
            val diameter = width * .71f
            Box(
                Modifier.offset(width * .02f, maxHeight * .04f)
                    .size(diameter)
                    .shadow(6.dp, CircleShape)
                    .clip(CircleShape)
                    .background(
                        Brush.sweepGradient(
                            listOf(
                                Color(0xFF18181C),
                                Color(0xFF454348),
                                Color(0xFF18171B),
                                Color(0xFF48464C),
                                Color(0xFF1F1D23),
                                Color(0xFF47444A),
                                Color(0xFF18181C),
                            )
                        )
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val r = size.minDimension / 2
                    for (i in 1..39) drawCircle(
                        Color.White.copy(alpha = if (i % 4 == 0) .18f else .09f),
                        r * i / 40,
                        style = Stroke(.55.dp.toPx()),
                    )
                }
                Box(
                    Modifier.fillMaxSize(.38f)
                        .graphicsLayer { rotationZ = angle.value }
                        .clip(CircleShape)
                        .background(Color(0xFF995348)),
                    contentAlignment = Alignment.Center,
                ) {
                    val art = item.artwork
                    if (art != null)
                        Image(
                            art.asImageBitmap(),
                            null,
                            Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    else
                        Canvas(Modifier.fillMaxSize()) {
                            drawCircle(
                                Color(0xFFEAD2B9),
                                size.width * .12f,
                                Offset(size.width * .69f, size.height * .34f),
                            )
                            repeat(10) { i ->
                                val y = size.height * (.49f + i * .03f)
                                val path =
                                    Path().apply {
                                        moveTo(-2f, y)
                                        cubicTo(
                                            size.width * .37f,
                                            y - size.height * .54f,
                                            size.width * .58f,
                                            y + size.height * .40f,
                                            size.width * 1.04f,
                                            y + .03f * size.height,
                                        )
                                    }
                                drawPath(
                                    path,
                                    Color(0xFFE5AC83),
                                    style = Stroke(size.width * .012f),
                                )
                            }
                        }
                    Spacer(Modifier.size(5.dp).background(Color(0xFF333239), CircleShape))
                }
            }
            Canvas(Modifier.fillMaxSize()) {
                val s = size.width / 350f
                withTransform({ scale(s, s, Offset.Zero) }) {
                    val pivot = Offset(304f, 36f)
                    rotate(arm, pivot) {
                        val path =
                            Path().apply {
                                moveTo(304f, 36f)
                                lineTo(290f, 102f)
                                quadraticTo(288f, 112f, 280.5f, 119f)
                                lineTo(245.5f, 155f)
                            }
                        drawPath(path, Color(0xFF555155), style = Stroke(7f, cap = StrokeCap.Round))
                        drawPath(path, Color(0xFFDAD5D0), style = Stroke(3f, cap = StrokeCap.Round))
                        drawLine(
                            Color(0xFF24252C),
                            Offset(252f, 148f),
                            Offset(239f, 162f),
                            8f,
                            StrokeCap.Square,
                        )
                        drawCircle(Color(0xFFBE7C61), 1.7f, Offset(237f, 164f))
                    }
                    drawCircle(Color(0xFF817C7A), 12f, pivot)
                    drawCircle(Color(0xFFD7D2CB), 8f, pivot)
                    drawCircle(Color(0xFF8A8786), 3.7f, pivot)
                }
            }
        }
    }
    val copy: @Composable (Modifier) -> Unit = { mod ->
        Column(
            mod,
            horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Glyph(R.drawable.cast_music, 17.dp, Castora.musicInk)
                Text(
                    stringResource(status),
                    style = Castora.text(15, true),
                    color = Castora.musicInk,
                )
            }
            Text(
                item.media.title.ifBlank { stringResource(R.string.play_music) },
                style = Castora.text(if (wide) 45 else 36, true, 1.14f),
                color = Castora.musicInk,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                textAlign = if (wide) TextAlign.Start else TextAlign.Center,
            )
            if (item.media.artist.isNotBlank())
                Text(
                    item.media.artist,
                    style = Castora.text(19),
                    color = Color(0xFF645B60),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(Brush.linearGradient(listOf(Color(0xFFF6EEE4), Color(0xFFE5DEDA))))
    ) {
        val portraitWidth = minOf(385.dp, maxHeight * .49f)
        if (wide)
            Row(
                Modifier.fillMaxSize()
                    .padding(
                        start = maxWidth * .07f,
                        end = maxWidth * .07f,
                        top = maxHeight * .045f,
                        bottom = maxHeight * .22f,
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(25.dp),
            ) {
                Box(Modifier.weight(1.08f), contentAlignment = Alignment.Center) {
                    disc(Modifier.widthIn(max = 385.dp).fillMaxWidth())
                }
                copy(Modifier.weight(.92f))
            }
        else
            Column(
                Modifier.fillMaxSize()
                    .padding(start = 25.dp, end = 25.dp, top = 16.dp, bottom = 112.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                disc(Modifier.widthIn(max = portraitWidth).fillMaxWidth())
                copy(Modifier.fillMaxWidth())
            }
    }
}
