package app.castora.receiver

import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.castora.core.*
import app.castora.media.PlaybackController
import app.castora.media.Presentation
import app.castora.media.MediaFailure
import app.castora.receiver.design.*
import kotlinx.coroutines.delay
import java.util.Locale

private fun clockText(ms: Long): String {
    val sec = ms.coerceAtLeast(0) / 1000
    return if (sec >= 3600) String.format(Locale.ROOT,"%d:%02d:%02d",sec/3600,(sec/60)%60,sec%60)
        else String.format(Locale.ROOT,"%d:%02d",sec/60,sec%60)
}

@Composable
private fun PlaybackAction(label: String, icon: Int, onClick: () -> Unit, modifier: Modifier = Modifier,
                           television: Boolean = false, primary: Boolean = false) {
    val width = tvActionWidth(label, if (television) 100.dp else 84.dp, trailing = false)
    PassageButton(label, icon, onClick, modifier.width(width), television, primary, trailing = false)
}

@Composable
internal fun PlaybackScreen(item: Presentation, clock: MediaClock, output: PlaybackController, tv: Boolean,
                            command: (SessionCommand, Long?) -> Unit, end: () -> Unit) {
    val kind = item.media.kind
    val playing = clock.phase == MediaPhase.Playing
    var controls by remember(item.id) { mutableStateOf(true) }
    var confirm by remember(item.id) { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    val first = remember { FocusRequester() }
    val backdrop = remember { FocusRequester() }
    val type = stringResource(when(kind) {
        ContentKind.Audio -> R.string.play_music
        ContentKind.Image -> R.string.play_photo
        else -> R.string.play_video
    })
    val title = item.media.title.ifBlank { type }
    val status = when(clock.phase) {
        MediaPhase.Error -> when (item.failure) {
            MediaFailure.Network -> R.string.play_network_failure
            MediaFailure.Source -> R.string.play_source_failure
            MediaFailure.Format -> R.string.play_format_failure
            else -> R.string.play_failure
        }
        MediaPhase.Buffering -> R.string.play_loading
        MediaPhase.Ended -> R.string.play_finished
        MediaPhase.Paused -> R.string.play_paused
        MediaPhase.Stopped -> R.string.play_prepared
        else -> null
    }
    val show = controls || !playing || kind == ContentKind.Audio || confirm
    LaunchedEffect(item.id, playing, controls, interaction, confirm) {
        if (controls && playing && !confirm && kind != ContentKind.Audio) { delay(6500); controls = false }
    }
    LaunchedEffect(item.id, show, confirm) {
        if (tv) { withFrameNanos { }; if (show) first.requestFocus() else backdrop.requestFocus() }
    }
    BackHandler { confirm = !confirm; controls = true; interaction++ }
    BoxWithConstraints(Modifier.fillMaxSize().background(if(kind==ContentKind.Audio) Passage.background else Color.Black)
        .onPreviewKeyEvent {
            if (it.type == KeyEventType.KeyDown && it.key != Key.Back) {
                interaction++
                if (!show) { controls = true; return@onPreviewKeyEvent true }
            }
            false
        }) {
        val wide = maxWidth > maxHeight
        when (kind) {
            ContentKind.Video -> {
                val ratio = item.aspect.coerceIn(.1f, 10f)
                val width = minOf(maxWidth, maxHeight * ratio)
                AndroidView(factory = { SurfaceView(it).also(output::attach) }, onRelease = output::detach,
                    modifier = Modifier.align(Alignment.Center).size(width, width/ratio), update = {})
            }
            ContentKind.Image -> item.image?.let {
                Image(it.asImageBitmap(), title, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            }
            ContentKind.Audio -> {
                val size = minOf(if(wide) maxWidth*.32f else maxWidth*.55f, maxHeight*.44f)
                val record: @Composable () -> Unit = {
                    Canvas(Modifier.size(size).clip(CircleShape).background(Passage.panel)) {
                        val radius = this.size.minDimension/2
                        drawCircle(Brush.linearGradient(listOf(Passage.action, Passage.background, Passage.action)),radius)
                        for(i in 3..9) drawCircle(Passage.line.copy(alpha=.32f),radius*i/10,style=Stroke(1.dp.toPx()))
                        drawCircle(Passage.accent, radius*.25f)
                        drawCircle(Passage.background, radius*.055f)
                    }
                }
                val caption: @Composable () -> Unit = {
                    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Text(type, color=Passage.accent, style=Passage.label)
                        Text(title, color=Passage.ink, style=Passage.section, maxLines=2, overflow=TextOverflow.Ellipsis)
                        if(item.media.artist.isNotBlank()) Text(item.media.artist, color=Passage.secondary, style=Passage.body, maxLines=2)
                    }
                }
                Box(Modifier.fillMaxSize().safeDrawingPadding().padding(start=24.dp,end=24.dp,bottom=114.dp), contentAlignment=Alignment.Center) {
                    if(wide) Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(32.dp)) { record();caption() }
                    else Column(verticalArrangement=Arrangement.spacedBy(22.dp),horizontalAlignment=Alignment.CenterHorizontally) { record();caption() }
                }
            }
            ContentKind.Mirroring -> Unit
        }
        Box(Modifier.fillMaxSize().focusRequester(backdrop).focusable(!show).clickable { controls = !controls; interaction++ })
        if (show) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent,Color(0xED07171C),Color(0xFF07171C))))
            .safeDrawingPadding().padding(horizontal=if(tv) 46.dp else 20.dp, vertical=if(tv) 19.dp else 12.dp),
            verticalArrangement=Arrangement.spacedBy(7.dp)) {
            if (confirm) {
                Text(stringResource(R.string.play_end_question), color=Passage.ink, style=Passage.section)
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp), horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    PlaybackAction(stringResource(R.string.play_keep), R.drawable.passage_back, { confirm=false }, Modifier.focusRequester(first), tv,true)
                    PlaybackAction(stringResource(R.string.play_end), R.drawable.passage_screen, end, television=tv)
                }
            } else {
                if(kind!=ContentKind.Audio) Text(title, color=Passage.ink, style=Passage.section,maxLines=1,overflow=TextOverflow.Ellipsis)
                status?.let { Text(stringResource(it), color=if(clock.phase==MediaPhase.Error) Passage.warning else Passage.secondary, style=Passage.small) }
                if(kind!=ContentKind.Image && clock.durationMs>0) {
                    Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(clockText(clock.positionMs),color=Passage.ink,style=Passage.small)
                        Box(Modifier.weight(1f).height(3.dp).background(Passage.line)){
                            Box(Modifier.fillMaxWidth((clock.positionMs.toFloat()/clock.durationMs).coerceIn(0f,1f)).fillMaxHeight().background(Passage.accent))
                        }
                        Text(clockText(clock.durationMs),color=Passage.secondary,style=Passage.small)
                    }
                }
                val actions: @Composable () -> Unit = {
                    val action = kind != ContentKind.Image || !playing
                    if(action) PlaybackAction(stringResource(when { clock.phase==MediaPhase.Error -> R.string.play_retry
                        playing -> R.string.play_pause; else -> R.string.play_resume }),
                        if(playing) R.drawable.media_pause else R.drawable.media_play,
                        { command(if(playing) SessionCommand.Pause else SessionCommand.Resume,null); interaction++ },
                        Modifier.focusRequester(first),tv,true)
                    if(clock.seekable) for(step in listOf(-10000L,10000L)) PlaybackAction(
                        stringResource(if(step<0) R.string.play_rewind else R.string.play_forward),if(step<0) R.drawable.passage_back else R.drawable.passage_arrow,
                        {command(SessionCommand.Seek,(clock.positionMs+step).coerceIn(0, clock.durationMs.coerceAtLeast(0)));interaction++},
                        television=tv)
                    PlaybackAction(stringResource(R.string.play_end),R.drawable.passage_screen,{ confirm=true },
                        if(!action) Modifier.focusRequester(first) else Modifier,tv,!action)
                }
                if (!tv && !wide) {
                    FlowRow(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement=Arrangement.spacedBy(8.dp),
                        verticalArrangement=Arrangement.spacedBy(6.dp)) { actions() }
                } else {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(4.dp),
                        horizontalArrangement=Arrangement.spacedBy(10.dp)) { actions() }
                }
            }
        }
    }
}
