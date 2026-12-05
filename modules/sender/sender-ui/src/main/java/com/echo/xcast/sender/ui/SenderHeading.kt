package com.echo.xcast.sender.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

@Composable
internal fun SenderHeading(title: String, ink: Int) {
    Row(Modifier.semantics { heading() }, verticalAlignment = Alignment.CenterVertically) {
        if (title == "Castora") {
            Image(painterResource(R.drawable.castora_screen), null, Modifier.size(42.dp),
                colorFilter = ColorFilter.tint(Color(ink)))
            Spacer(Modifier.width(3.dp))
        }
        BasicText(title, style = TextStyle(color = Color(ink), fontSize = 28.sp, letterSpacing = (-.7).sp,
            fontFamily = FontFamily(Font(R.font.passage_semibold, FontWeight.SemiBold)), fontWeight = FontWeight.SemiBold),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
