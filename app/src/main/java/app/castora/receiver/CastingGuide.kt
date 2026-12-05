package app.castora.receiver

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.*
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.castora.receiver.design.*

private data class Step(val title: Int, val body: Int)

private enum class Sender(val label: Int, val steps: List<Step>) {
    Ios(
        R.string.cast_ios,
        listOf(
            Step(R.string.guide_ios_1_title, R.string.guide_ios_1_body),
            Step(R.string.guide_ios_2_title, R.string.guide_ios_2_body),
            Step(R.string.guide_ios_3_title, R.string.guide_ios_3_body),
            Step(R.string.guide_ios_4_title, R.string.guide_ios_4_body),
        ),
    ),
    Mac(
        R.string.cast_mac,
        listOf(
            Step(R.string.guide_mac_1_title, R.string.guide_mac_1_body),
            Step(R.string.guide_mac_2_title, R.string.guide_mac_2_body),
            Step(R.string.guide_mac_3_title, R.string.guide_mac_3_body),
            Step(R.string.guide_mac_4_title, R.string.guide_mac_4_body),
        ),
    ),
    Media(
        R.string.cast_apps,
        listOf(
            Step(R.string.guide_media_1_title, R.string.guide_media_1_body),
            Step(R.string.guide_media_2_title, R.string.guide_media_2_body),
            Step(R.string.guide_media_3_title, R.string.guide_media_3_body),
            Step(R.string.guide_media_4_title, R.string.guide_media_4_body),
        ),
    ),
}

private val questions =
    listOf(
        Step(R.string.guide_faq_1_question, R.string.guide_faq_1_answer),
        Step(R.string.guide_faq_2_question, R.string.guide_faq_2_answer),
        Step(R.string.guide_faq_3_question, R.string.guide_faq_3_answer),
        Step(R.string.guide_faq_4_question, R.string.guide_faq_4_answer),
        Step(R.string.guide_faq_5_question, R.string.guide_faq_5_answer),
    )

@Composable
internal fun CastingGuide(device: String, tv: Boolean, done: () -> Unit) {
    var category by rememberSaveable { mutableIntStateOf(0) }
    var mac by rememberSaveable { mutableStateOf(false) }
    var step by rememberSaveable { mutableIntStateOf(0) }
    var question by rememberSaveable { mutableIntStateOf(0) }
    val tabs = remember { List(3) { FocusRequester() } }
    val source = if (category == 1) Sender.Media else if (mac) Sender.Mac else Sender.Ios
    val info = source.steps[step]
    val scroll = rememberScrollState()
    LaunchedEffect(step, category, mac) { scroll.scrollTo(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide =
            maxWidth > maxHeight && maxWidth >= 600.dp && LocalDensity.current.fontScale < 1.6f
        val header: @Composable () -> Unit = {
            Text(
                stringResource(R.string.guide),
                Modifier.semantics { heading() },
                color = Castora.ink,
                style = Castora.text(if (wide) 32 else 28, true),
            )
        }
        val categories: @Composable () -> Unit = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                listOf(R.string.cast_apple, R.string.cast_apps, R.string.cast_faq).forEachIndexed {
                    index,
                    label ->
                    Pill(
                        stringResource(label),
                        {
                            category = index
                            step = 0
                        },
                        Modifier.focusRequester(tabs[index]),
                        if (category == index) PillTone.Selected else PillTone.Quiet,
                        selected = category == index,
                        tv = tv,
                        small = true,
                    )
                }
            }
        }
        val eyebrow: @Composable () -> Unit = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (category == 0)
                    listOf(Sender.Ios, Sender.Mac).forEach { sender ->
                        Pill(
                            stringResource(sender.label),
                            {
                                mac = sender == Sender.Mac
                                step = 0
                            },
                            tone = if (source == sender) PillTone.Selected else PillTone.Quiet,
                            selected = source == sender,
                            tv = tv,
                            small = true,
                        )
                    }
                Text(
                    stringResource(R.string.cast_step, step + 1),
                    Modifier.align(Alignment.CenterVertically).padding(horizontal = 6.dp),
                    style = Castora.text(14, true),
                    color = Castora.blue,
                )
            }
        }
        val topic: @Composable () -> Unit = {
            Text(
                stringResource(info.title),
                Modifier.semantics { heading() },
                style = Castora.text(if (wide) 31 else 26, true, 1.18f),
                color = Castora.ink,
            )
        }
        val body: @Composable () -> Unit = {
            Text(
                if (step == 2) stringResource(R.string.cast_select_name, device)
                else stringResource(info.body),
                style = Castora.text(16, leading = 1.5f),
                color = Castora.secondary,
            )
        }
        val actions: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Pill(
                    stringResource(R.string.cast_prev),
                    { if (step > 0) step-- },
                    icon = R.drawable.cast_left,
                    iconOnly = true,
                    enabled = step > 0,
                    tv = tv,
                )
                Pill(
                    stringResource(if (step == 3) R.string.cast_done else R.string.cast_next),
                    { if (step == 3) done() else step++ },
                    tone = PillTone.Primary,
                    tail = if (step == 3) R.drawable.cast_check else R.drawable.cast_right,
                    tv = tv,
                )
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(scroll)
                .heightIn(min = maxHeight)
                .padding(top = 12.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (wide)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    header()
                    categories()
                }
            else {
                header()
                categories()
            }
            if (category == 2) {
                val reveal = remember { BringIntoViewRequester() }
                var revealAnswer by remember { mutableStateOf(false) }
                val answer: @Composable () -> Unit = {
                    Column(
                        Modifier.bringIntoViewRequester(reveal)
                            .background(Color(0xFFE4EAF2), RoundedCornerShape(22.dp))
                            .padding(22.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp),
                    ) {
                        Glyph(R.drawable.cast_help, 27.dp, Castora.blue)
                        if (wide)
                            Text(
                                stringResource(questions[question].title),
                                style = Castora.text(23, true),
                                color = Castora.ink,
                            )
                        Text(
                            stringResource(questions[question].body),
                            style = Castora.text(16),
                            color = Castora.secondary,
                        )
                    }
                }
                val list: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        questions.forEachIndexed { index, qa ->
                            Pill(
                                stringResource(qa.title),
                                {
                                    question = index
                                    revealAnswer = true
                                },
                                tone = if (question == index) PillTone.Selected else PillTone.Quiet,
                                tail = R.drawable.cast_right,
                                selected = question == index,
                                tv = tv,
                                small = true,
                            )
                            if (!wide && question == index) answer()
                        }
                    }
                }
                LaunchedEffect(question, revealAnswer, wide) {
                    if (!wide && revealAnswer) {
                        withFrameNanos {}
                        reveal.bringIntoView()
                        revealAnswer = false
                    }
                }
                if (wide)
                    Row(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        Box(Modifier.weight(1f)) { list() }
                        Box(Modifier.weight(1.14f)) { answer() }
                    }
                else list()
            } else {
                if (wide)
                    Row(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(28.dp),
                    ) {
                        Column(
                            Modifier.weight(.95f),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            eyebrow()
                            topic()
                            body()
                            actions()
                        }
                        GuideFigure(device, source, step, Modifier.weight(1.05f))
                    }
                else {
                    eyebrow()
                    topic()
                    GuideFigure(device, source, step, Modifier.fillMaxWidth())
                    body()
                    actions()
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    repeat(4) { i ->
                        Box(
                            Modifier.size(19.dp, 3.dp)
                                .background(
                                    if (i == step) Castora.blue else Castora.line,
                                    CircleShape,
                                )
                        )
                    }
                }
            }
        }
    }
    FocusOn(tabs[category], tv)
}

@Composable
private fun GuideFigure(name: String, source: Sender, step: Int, modifier: Modifier) {
    Box(
        modifier
            .heightIn(max = 258.dp)
            .aspectRatio(1.65f)
            .clip(RoundedCornerShape(22.dp))
            .background(Brush.linearGradient(listOf(Color(0xFFE5EAF2), Color(0xFFDAE3EF))))
            .padding(14.dp)
    ) {
        val panel = Modifier.align(Alignment.Center).fillMaxWidth(.78f)
        when (step) {
            0 ->
                Column(
                    panel,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(9.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        listOf(
                                if (source == Sender.Mac) R.drawable.cast_laptop
                                else R.drawable.cast_phone,
                                R.drawable.cast_wifi,
                                R.drawable.cast_tv,
                            )
                            .forEachIndexed { i, icon ->
                                if (i > 0)
                                    Spacer(
                                        Modifier.weight(1f).height(2.dp).background(Castora.line)
                                    )
                                Box(
                                    Modifier.size(42.dp).background(Color.White, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Glyph(icon, 23.dp, Castora.blue)
                                }
                            }
                    }
                    Text(
                        stringResource(R.string.cast_localnet),
                        style = Castora.text(15, true),
                        color = Castora.secondary,
                    )
                }
            1 ->
                Column(
                    panel
                        .fillMaxHeight(.78f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Castora.ink)
                ) {
                    Image(
                        painterResource(R.drawable.guide_film),
                        null,
                        Modifier.fillMaxWidth().weight(1f),
                        contentScale = ContentScale.Crop,
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Glyph(R.drawable.cast_play, 12.dp, Color.White)
                        Spacer(Modifier.weight(1f).height(2.dp).background(Color.LightGray))
                        Text(
                            if (source == Sender.Media) stringResource(R.string.cast_output)
                            else "AirPlay",
                            color = Color.White,
                            style = Castora.text(12, true),
                        )
                    }
                }
            else ->
                Column(panel.background(Color.White, RoundedCornerShape(15.dp)).padding(9.dp)) {
                    Text(
                        stringResource(R.string.cast_devices),
                        style = Castora.text(12, true),
                        color = Castora.secondary,
                    )
                    val local =
                        when (source) {
                            Sender.Mac -> stringResource(R.string.cast_this_mac)
                            Sender.Ios -> "iPhone / iPad"
                            Sender.Media -> stringResource(R.string.cast_local)
                        }
                    listOf(local, name).forEachIndexed { index, label ->
                        val selected = (index == 1) == (step == 2)
                        Row(
                            Modifier.fillMaxWidth()
                                .background(
                                    if (selected) Castora.tint else Color.Transparent,
                                    RoundedCornerShape(7.dp),
                                )
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Glyph(
                                if (index == 1) R.drawable.cast_tv
                                else if (source == Sender.Mac) R.drawable.cast_laptop
                                else R.drawable.cast_phone,
                                15.dp,
                                Castora.blue,
                            )
                            Text(
                                label,
                                Modifier.weight(1f),
                                style = Castora.text(14, selected),
                                color = Castora.ink,
                                maxLines = 2,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            if (selected) Glyph(R.drawable.cast_check, 14.dp, Castora.blue)
                        }
                    }
                }
        }
        Text(
            stringResource(R.string.cast_illustration),
            Modifier.align(Alignment.BottomEnd),
            style = Castora.text(11),
            color = Castora.secondary,
        )
    }
}
