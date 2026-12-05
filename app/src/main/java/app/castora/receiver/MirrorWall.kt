package app.castora.receiver

import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.castora.core.*
import app.castora.media.PlaybackController
import app.castora.media.Presentation
import app.castora.receiver.design.*
import com.echo.xcast.webcast.protocol.WebcastGuide
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class WallSource(val id: SessionId, val title: String, val mirror: MirrorTile? = null,
    val controller: PlaybackController? = null, val presentation: Presentation? = null)

internal fun <T> orderedLive(previous: List<T>, current: List<T>): List<T> =
    previous.filter { it in current } + current.filterNot { it in previous }

@Composable
internal fun WebPairing(guide: WebcastGuide, tv: Boolean, dismiss: () -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.widthIn(max = 420.dp).clip(RoundedCornerShape(22.dp)).background(Castora.paper).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.web_share), style = Castora.text(23, true), color = Castora.ink)
            if (guide.online && !guide.busy && guide.code != null) {
                Text(BuildConfig.WEB_ORIGIN, style = Castora.text(15), color = Castora.secondary)
                Text(guide.code.orEmpty().chunked(4).joinToString("  "), style = Castora.text(36, true), color = Castora.blue)
                Text(stringResource(R.string.web_pair_tip), style = Castora.text(14), color = Castora.secondary)
            } else Text(stringResource(if (guide.busy) R.string.wall_full else R.string.web_unavailable), style = Castora.text(16), color = Castora.secondary)
            Pill(stringResource(R.string.back), dismiss, small = true, tv = tv)
        }
    }
}

@Composable
private fun TileSurface(source: WallSource, measured: (Float?) -> Unit) {
    val mirror = source.mirror
    if (mirror != null) {
        val context = androidx.compose.ui.platform.LocalContext.current
        val scope = rememberCoroutineScope()
        val surface = remember(context, mirror.id) { mirror.surfaces.create(context, scope) }
        val geometry by surface.geometry.collectAsState()
        LaunchedEffect(geometry) { measured(geometry.aspect.takeIf { geometry.width > 0 && geometry.height > 0 }) }
        AndroidView(factory = { surface.view }, modifier = Modifier.fillMaxSize())
        DisposableEffect(surface, mirror.renderId) {
            surface.bind(mirror.renderId)
            onDispose { surface.close() }
        }
    } else {
        val item = source.presentation ?: return
        val cover = item.image ?: item.artwork
        if (cover != null) Image(cover.asImageBitmap(), source.title, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else if (item.media.kind == ContentKind.Audio)
            Text(source.title, style = Castora.text(22, true), color = Color.White)
        else {
            val controller = requireNotNull(source.controller)
            AndroidView(factory = { ctx -> SurfaceView(ctx).also(controller::attach) },
                modifier = Modifier.aspectRatio(item.aspect.coerceAtLeast(.01f)), onRelease = controller::detach)
        }
    }
}

@Composable
internal fun MirrorWall(sources: List<WallSource>, state: ReceiverState, host: Receiving, tv: Boolean) {
    var order by remember { mutableStateOf(emptyList<SessionId>()) }
    val ids = orderedLive(order, sources.map { it.id })
    SideEffect { if (ids != order) order = ids }
    var chosen by remember { mutableStateOf<SessionId?>(null) }
    val selected = chosen?.takeIf { it in ids } ?: ids.firstOrNull() ?: return
    var expanded by remember { mutableStateOf<SessionId?>(null) }
    var confirm by remember { mutableStateOf<SessionId?>(null) }
    var pair by remember { mutableStateOf(false) }
    var control by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(true) }
    var activity by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val grid = if (expanded in ids && ids.size > 1) listOf(requireNotNull(expanded)) else ids
    val active = sources.first { it.id == selected }
    val remote = active.mirror?.takeIf { ids.size == 1 && state.sessions.size == 1 }
    val inputPort = when (state.sessions.singleOrNull()?.protocol) {
        app.castora.core.CastProtocol.Miracast -> host.mirrors.display?.input
        app.castora.core.CastProtocol.XCast -> host.mirrors.remoteInput
        else -> null
    }
    val aspects = remember { mutableStateMapOf<SessionId, Float?>() }
    val guide by host.mirrors.guide.collectAsStateWithLifecycle()
    LaunchedEffect(ids) {
        if (expanded !in ids) expanded = null
        if (chosen !in ids) chosen = null
        aspects.keys.toList().filterNot { it in ids }.forEach(aspects::remove)
    }
    LaunchedEffect(selected, remote?.id) { control = false }
    LaunchedEffect(menu, activity, confirm, pair, control) {
        if (menu && confirm == null && !pair && !control) { delay(6500); menu = false }
    }
    BackHandler {
        when { control -> control = false; expanded != null -> expanded = null; !menu -> menu = true; else -> confirm = selected }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent {
        if (!control && it.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_MENU) {
            if (it.nativeKeyEvent.action == android.view.KeyEvent.ACTION_UP) { menu = true; activity++ }
            true
        } else false
    }) {
        val cols = when {
            grid.size == 1 -> 1
            grid.size == 2 -> if (maxWidth >= maxHeight) 2 else 1
            grid.size <= 4 -> 2
            else -> 3
        }
        val rows = (grid.size + cols - 1) / cols
        // Position independently so swapping or zooming cannot transfer one sender's Surface to another.
        val width = maxWidth / cols
        val height = maxHeight / rows
        for ((index, id) in grid.withIndex()) key(id) {
            val source = sources.first { it.id == id }
            var focused by remember { mutableStateOf(false) }
            val requester = remember { FocusRequester() }
            val outline = if (grid.size > 1 && (focused || id == selected && menu)) Castora.focus else Color.Transparent
            Box(Modifier.offset(width * (index % cols), height * (index / cols)).size(width, height)
                .padding(if (grid.size > 1) 2.dp else 0.dp).clip(RoundedCornerShape(if (grid.size > 1) 8.dp else 0.dp))
                .background(Color.Black).border(2.dp, outline, RoundedCornerShape(8.dp)).focusRequester(requester)
                .onFocusChanged { focused = it.isFocused; if (focused) chosen = id }
                .clickable { chosen = id; menu = true; activity++ }, contentAlignment = Alignment.Center) {
                TileSurface(source) { aspects[id] = it }
                if (grid.size > 1 && id == state.mainAudio) {
                    val label = stringResource(R.string.wall_main_audio)
                    Box(Modifier.align(Alignment.TopEnd).padding(10.dp).background(Color(0xBB171A20), RoundedCornerShape(12.dp))
                        .semantics { contentDescription = label }.padding(6.dp)) { Glyph(R.drawable.cast_music, 16.dp, Color.White) }
                }
                if (grid.size > 1) Text(source.title, Modifier.align(Alignment.TopStart).padding(10.dp)
                    .background(Color(0xBB171A20), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 3.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = Castora.text(13, true), color = Color.White)
            }
            LaunchedEffect(menu, grid) { if (!menu && tv && id == selected) requester.requestFocus() }
        }
        if (menu && !control) {
            Row(Modifier.align(Alignment.BottomStart).padding(12.dp).horizontalScroll(rememberScrollState())
                .background(Color(0xDD191E29), RoundedCornerShape(28.dp)).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (ids.size > 1) {
                    Pill(stringResource(if (expanded == null) R.string.wall_expand else R.string.wall_grid),
                        { expanded = if (expanded == null) selected else null; activity++ }, tone = PillTone.Video, small = true, tv = tv)
                    if (state.sessions.any { it.id == selected && it.hasAudio } && state.mainAudio != selected)
                        Pill(stringResource(R.string.wall_listen), { host.receiver.selectMainAudio(selected); activity++ }, tone = PillTone.Video, small = true, tv = tv)
                    if (grid.size > 1) Pill(stringResource(R.string.wall_move), {
                        val list = ids.toMutableList(); val i = list.indexOf(selected); val j = (i + 1) % list.size
                        list[i] = list[j]; list[j] = selected; order = list; activity++
                    }, tone = PillTone.Video, small = true, tv = tv)
                }
                if (remote != null && inputPort != null) {
                    val target = remember(remote.id) { com.echo.xcast.api.ControlTarget(remote.renderId, 1) }
                    val eligible by remember(target, inputPort) { inputPort.observeAvailability(target) }.collectAsState(false)
                    if (eligible) Pill(stringResource(R.string.wall_control), { control = true }, tone = PillTone.Video, small = true, tv = tv)
                }
                if (host.mirrors.web != null && guide.online && !guide.busy)
                    Pill(stringResource(R.string.web_share), { pair = true }, tone = PillTone.Video, small = true, tv = tv)
                Pill(stringResource(R.string.wall_end), { confirm = selected }, tone = PillTone.Video, small = true, tv = tv)
            }
        }
        if (control && remote != null && inputPort != null) RemoteControls(remote, inputPort, aspects[remote.id], tv) { control = false }
    }
    if (pair) WebPairing(guide, tv) { pair = false }
    confirm?.let { id ->
        val source = sources.firstOrNull { it.id == id }
        if (source != null) ConfirmCast(stringResource(R.string.wall_end), stringResource(R.string.wall_end_source, source.title),
            stringResource(R.string.cast_cancel), stringResource(R.string.wall_end), tv,
            { confirm = null }, { confirm = null; scope.launch { host.receiver.end(id) } })
        else LaunchedEffect(id) { confirm = null }
    }
}
