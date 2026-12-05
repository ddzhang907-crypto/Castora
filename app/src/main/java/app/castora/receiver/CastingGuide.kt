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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.castora.receiver.design.*

private data class Step(val title: Int, val body: Int)

private enum class Sender(val steps: List<Step>) {
    Apple(
        listOf(
            Step(R.string.guide_apple_1_title, R.string.guide_apple_1_body),
            Step(R.string.guide_apple_2_title, R.string.guide_apple_2_body),
            Step(R.string.guide_apple_3_title, R.string.guide_apple_3_body),
            Step(R.string.guide_apple_4_title, R.string.guide_apple_4_body),
        ),
    ),
    Media(
        listOf(
            Step(R.string.guide_media_1_title, R.string.guide_media_1_body),
            Step(R.string.guide_media_2_title, R.string.guide_media_2_body),
            Step(R.string.guide_media_3_title, R.string.guide_media_3_body),
            Step(R.string.guide_media_4_title, R.string.guide_media_4_body),
        ),
    ),
    Castora(
        listOf(
            Step(R.string.guide_private_1, R.string.guide_private_1_body),
            Step(R.string.guide_private_2, R.string.guide_private_2_body),
            Step(R.string.guide_private_3, R.string.guide_private_3_body),
            Step(R.string.guide_private_4, R.string.guide_private_4_body),
        ),
    ),
    Wireless(listOf(
        Step(R.string.display_wifi, R.string.display_wifi_body),
        Step(R.string.display_open, R.string.display_open_body),
        Step(R.string.display_choose, R.string.display_choose_body),
        Step(R.string.display_end, R.string.display_end_body),
    )),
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
internal fun CastingGuide(device: String, tv: Boolean, done: () -> Unit, displayReady: Boolean = false) {
    var category by rememberSaveable { mutableIntStateOf(0) }
    var step by rememberSaveable { mutableIntStateOf(0) }
    var question by rememberSaveable { mutableIntStateOf(0) }
    val tabs = remember { List(5) { FocusRequester() } }
    LaunchedEffect(displayReady) { if (!displayReady && category == 4) { category = 0; step = 0 } }
    val source = if (category == 4) Sender.Wireless else Sender.entries.getOrElse(category.coerceAtMost(2)) { Sender.Apple }
    val info = source.steps[step]
    val scroll = rememberScrollState()
    LaunchedEffect(step, category) { scroll.scrollTo(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide =
            maxWidth > maxHeight && maxWidth >= 600.dp && LocalDensity.current.fontScale < 1.6f
        val compact = wide && maxHeight < 380.dp
        val compactActions = maxWidth < 780.dp || maxHeight < 380.dp
        val gap = if (compact) 6.dp else 12.dp
        val header: @Composable () -> Unit = {
            Text(
                stringResource(R.string.guide),
                Modifier.semantics { heading() },
                color = Castora.ink,
                style = Castora.text(if (wide && !compact) 32 else 28, true),
            )
        }
        val categories: @Composable () -> Unit = {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                (listOf(R.string.cast_apple, R.string.cast_apps, R.string.guide_private, R.string.cast_faq) +
                    listOfNotNull(R.string.display_name.takeIf { displayReady })).forEachIndexed {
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
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (source == Sender.Apple)
                    Text(stringResource(R.string.guide_apple_devices), style = Castora.text(14, true),
                        color = Castora.secondary)
                Text(
                    stringResource(R.string.cast_step, step + 1),
                    style = Castora.text(14, true),
                    color = Castora.blue,
                )
            }
        }
        val topic: @Composable () -> Unit = {
            Text(
                stringResource(info.title),
                Modifier.semantics { heading() },
                style = Castora.text(if (wide && !compact) 31 else 26, true, 1.18f),
                color = Castora.ink,
            )
        }
        val body: @Composable () -> Unit = {
            Text(
                if (step == 2) stringResource(info.body, device)
                else stringResource(info.body),
                style = Castora.text(16, leading = 1.5f),
                color = Castora.secondary,
            )
        }
        val actions: @Composable () -> Unit = {
            Row(horizontalArrangement = Arrangement.spacedBy(if (compactActions) 4.dp else 10.dp)) {
                Pill(
                    stringResource(R.string.cast_prev),
                    { if (step > 0) step-- },
                    icon = R.drawable.cast_left,
                    iconOnly = true,
                    enabled = step > 0,
                    tv = tv,
                    small = compactActions,
                )
                Pill(
                    stringResource(if (step == 3) R.string.cast_done else R.string.cast_next),
                    { if (step == 3) done() else step++ },
                    tone = if (compactActions) PillTone.Soft else PillTone.Primary,
                    tail = if (step == 3) R.drawable.cast_check else R.drawable.cast_right,
                    tv = tv,
                    small = compactActions,
                )
            }
        }
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(scroll)
                .heightIn(min = maxHeight)
                .padding(top = gap, bottom = if (compact) 8.dp else 18.dp),
            verticalArrangement = Arrangement.spacedBy(gap),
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
            // Let the content set its own height. Only the spare space should flex on a tall screen.
            if (wide && !compact) Spacer(Modifier.weight(1f))
            if (category == 3) {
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
                        Modifier.fillMaxWidth(),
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
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(28.dp),
                    ) {
                        Column(
                            Modifier.weight(.95f),
                            verticalArrangement = Arrangement.spacedBy(gap),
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
            }
            if (wide && !compact) Spacer(Modifier.weight(1f))
            if (category != 3)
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
                                if (source == Sender.Apple) R.drawable.cast_laptop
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
                        stringResource(if (source == Sender.Wireless) R.string.display_direct else R.string.cast_localnet),
                        style = Castora.text(15, true),
                        color = Castora.secondary,
                    )
                }
            else -> if (source == Sender.Castora || source == Sender.Wireless) {
                Column(panel.background(Color.White, RoundedCornerShape(15.dp)).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (source == Sender.Wireless) stringResource(R.string.display_menu) else "Castora", style = Castora.text(18, true), color = Castora.ink)
                    GuideMenuRow(if (step == 1) stringResource(R.string.guide_private_displays) else name, R.drawable.cast_tv, step != 3)
                    if (step == 3) GuideMenuRow(stringResource(R.string.wall_end), R.drawable.cast_phone, true)
                }
            } else GuideOutputMenu(name, source, step, Modifier.align(Alignment.Center).fillMaxWidth(.96f)
                .fillMaxHeight(.88f).padding(bottom = 8.dp))
        }
        Text(
            stringResource(R.string.cast_illustration),
            Modifier.align(Alignment.BottomEnd),
            style = Castora.text(11),
            color = Castora.secondary,
        )
    }
}

@Composable
private fun GuideOutputMenu(device: String, source: Sender, step: Int, modifier: Modifier) {
    val apple = source == Sender.Apple
    val trigger = if (apple) R.drawable.cast_settings else R.drawable.cast_cast
    Box(modifier.clip(RoundedCornerShape(11.dp)).background(Castora.ink)) {
        Image(painterResource(R.drawable.guide_film), null, Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop, alpha = .7f)
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Row(
                Modifier.fillMaxWidth().background(Color.White.copy(alpha = .94f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(if (apple) R.string.guide_toolbar_mac else R.string.guide_toolbar_player),
                    style = Castora.text(11, true), color = Castora.secondary)
                Row(
                    Modifier.background(Castora.primary, CircleShape)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Glyph(trigger, 13.dp, Color.White)
                    Text(stringResource(if (apple) R.string.guide_control_center else R.string.cast_output),
                        style = Castora.text(11, true), color = Color.White)
                }
            }
            Column(
                Modifier.padding(top = 3.dp, end = 5.dp).fillMaxWidth(.76f)
                    .background(Color.White, RoundedCornerShape(8.dp)).padding(5.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (step == 1 && apple) {
                    GuideMenuRow(stringResource(R.string.guide_mirroring), R.drawable.cast_mirror, true)
                    GuideMenuRow(stringResource(R.string.guide_sound), R.drawable.cast_music, false)
                } else {
                    Text(stringResource(if (apple) R.string.guide_mirroring else R.string.cast_devices),
                        Modifier.padding(start = 4.dp), style = Castora.text(11, true), color = Castora.secondary)
                    if (step == 1) {
                        GuideMenuRow(stringResource(R.string.cast_output), R.drawable.cast_cast, true)
                    } else {
                        GuideMenuRow(device, R.drawable.cast_tv, step == 2)
                        if (!apple || step == 3)
                            GuideMenuRow(stringResource(if (apple) R.string.guide_stop_mirroring else R.string.cast_local),
                                if (apple) R.drawable.cast_mirror else R.drawable.cast_phone, step == 3)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideMenuRow(label: String, icon: Int, highlighted: Boolean) {
    Row(
        Modifier.fillMaxWidth()
            .background(if (highlighted) Castora.tint else Color.Transparent, RoundedCornerShape(5.dp))
            .padding(horizontal = 4.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(icon, 13.dp, Castora.blue)
        Text(label, Modifier.weight(1f), style = Castora.text(12, highlighted), color = Castora.ink,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
