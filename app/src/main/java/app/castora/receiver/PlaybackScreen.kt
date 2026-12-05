package app.castora.receiver

import android.os.SystemClock
import android.view.KeyEvent as AndroidKey
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.castora.core.*
import app.castora.media.*
import app.castora.receiver.design.*
import kotlinx.coroutines.delay

private enum class PlayerFocus {
    Surface,
    Primary,
    End,
}

private fun MediaPhase.acceptsPlaybackControls() =
    this == MediaPhase.Playing ||
        this == MediaPhase.Paused ||
        this == MediaPhase.Ended ||
        this == MediaPhase.Stopped

@Composable
internal fun PlaybackScreen(
    item: Presentation,
    clock: MediaClock,
    commands: Set<SessionCommand>,
    output: PlaybackController,
    tv: Boolean,
    command: (SessionCommand, Long?) -> Unit,
    end: () -> Unit,
) {
    val kind = item.media.kind
    val music = kind == ContentKind.Audio
    val photo = kind == ContentKind.Image
    val playing = clock.phase == MediaPhase.Playing
    val playable = !photo && clock.phase.acceptsPlaybackControls()
    val toggleCmd = if (playing) SessionCommand.Pause else SessionCommand.Resume
    val toggleAllowed = playable && toggleCmd in commands
    val availableCommands by rememberUpdatedState(commands)
    val dispatch by rememberUpdatedState(command)
    val seekable =
        playable && clock.seekable && clock.durationMs > 0 && SessionCommand.Seek in commands
    val menu = remember { PlayerMenu().apply { if (photo) interact() } }
    var dialog by remember { mutableStateOf(false) }
    var hold by remember { mutableStateOf<SeekHold?>(null) }
    var drag by remember { mutableStateOf<Long?>(null) }
    var now by remember { mutableLongStateOf(0) }
    val capture = remember { FocusRequester() }
    val primary = remember { FocusRequester() }
    val endButton = remember { FocusRequester() }
    val more = remember { FocusRequester() }
    var focus by remember { mutableStateOf(PlayerFocus.Primary) }
    var focusTicket by remember { mutableIntStateOf(0) }
    var onEnd by remember { mutableStateOf(false) }
    var onMore by remember { mutableStateOf(false) }
    var onTimeline by remember { mutableStateOf(false) }
    fun returnFocus(to: PlayerFocus) {
        focus = to
        focusTicket++
    }
    fun show() {
        menu.interact()
        returnFocus(PlayerFocus.Primary)
    }
    fun expand() {
        menu.expand()
        returnFocus(PlayerFocus.Primary)
    }
    fun toggle() {
        show()
        val phase = output.clock.value.phase
        val next = if (phase == MediaPhase.Playing) SessionCommand.Pause else SessionCommand.Resume
        if (!photo && phase.acceptsPlaybackControls() && next in availableCommands)
            dispatch(next, null)
    }
    fun exitPrompt() {
        hold = null
        drag = null
        dialog = true
    }
    fun back() {
        if (menu.layer == MenuLayer.Expanded) {
            hold = null
            drag = null
            menu.hide()
            returnFocus(PlayerFocus.Surface)
        } else exitPrompt()
    }
    BackHandler(!dialog) { back() }
    val window = LocalWindowInfo.current.isWindowFocused
    val input = LocalInputModeManager.current
    LaunchedEffect(menu.layer, focusTicket, dialog, window, tv, seekable, toggleAllowed) {
        if (!dialog && window && (tv || input.inputMode == InputMode.Keyboard)) {
            if (tv) input.requestInputMode(InputMode.Keyboard)
            withFrameNanos {}
            when {
                menu.layer == MenuLayer.Hidden -> capture
                photo ||
                    (menu.layer == MenuLayer.Expanded &&
                        (focus == PlayerFocus.End || (!seekable && !toggleAllowed))) -> endButton
                seekable || toggleAllowed -> primary
                else -> more
            }.requestFocus()
        }
    }
    LaunchedEffect(menu.activity, menu.layer, dialog, hold, drag != null, window) {
        if (
            menu.layer != MenuLayer.Hidden &&
                !photo &&
                !dialog &&
                hold == null &&
                drag == null &&
                window
        ) {
            delay(5000)
            menu.dim()
            delay(10000)
            menu.hide()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        hold = null
        drag = null
    }
    LaunchedEffect(window, seekable) {
        if (!window || !seekable) {
            hold = null
            drag = null
        }
    }
    LaunchedEffect(hold) {
        while (hold != null) {
            now = SystemClock.uptimeMillis()
            delay(60)
        }
    }
    var previous by remember { mutableStateOf(clock.phase) }
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(clock.phase) {
        val resume = previous == MediaPhase.Paused && playing
        previous = clock.phase
        flash = resume
        if (resume) {
            delay(650)
            flash = false
        }
    }
    val pulse by
        animateFloatAsState(
            if (flash) .9f else 0f,
            tween(if (flash) 100 else 220),
            label = "resume",
        )
    val ink = if (music) Castora.musicInk else Color.White
    val status =
        when (clock.phase) {
            MediaPhase.Error ->
                when (item.failure) {
                    MediaFailure.Network -> R.string.play_network_failure
                    MediaFailure.Source -> R.string.play_source_failure
                    MediaFailure.Format -> R.string.play_format_failure
                    else -> R.string.play_failure
                }
            MediaPhase.Buffering,
            MediaPhase.Empty -> R.string.play_loading
            MediaPhase.Paused -> R.string.play_paused
            MediaPhase.Ended -> R.string.play_finished
            MediaPhase.Stopped -> R.string.play_prepared
            MediaPhase.Playing -> R.string.cast_now
        }
    val handler: (KeyEvent) -> Boolean = handle@{ event ->
        if (dialog) return@handle false
        val native = event.nativeKeyEvent
        val down = event.type == KeyEventType.KeyDown
        val first = down && native.repeatCount == 0
        when (native.keyCode) {
            AndroidKey.KEYCODE_MENU -> {
                if (first) show()
                true
            }
            AndroidKey.KEYCODE_DPAD_CENTER,
            AndroidKey.KEYCODE_ENTER,
            AndroidKey.KEYCODE_NUMPAD_ENTER,
            AndroidKey.KEYCODE_SPACE -> {
                if (first)
                    when {
                        (photo || menu.layer == MenuLayer.Expanded) && onEnd -> exitPrompt()
                        !photo && menu.layer == MenuLayer.Progress && onMore -> expand()
                        else -> toggle()
                    }
                true
            }
            AndroidKey.KEYCODE_DPAD_DOWN,
            AndroidKey.KEYCODE_DPAD_UP -> {
                if (first)
                    when {
                        menu.layer == MenuLayer.Hidden -> show()
                        photo -> {
                            menu.interact()
                            returnFocus(PlayerFocus.End)
                        }
                        native.keyCode == AndroidKey.KEYCODE_DPAD_UP -> show()
                        menu.layer == MenuLayer.Progress -> expand()
                        else -> {
                            menu.interact()
                            returnFocus(PlayerFocus.End)
                        }
                    }
                true
            }
            AndroidKey.KEYCODE_DPAD_LEFT,
            AndroidKey.KEYCODE_DPAD_RIGHT -> {
                if (!seekable || (menu.layer != MenuLayer.Hidden && (onEnd || onMore)))
                    return@handle false
                val direction = if (native.keyCode == AndroidKey.KEYCODE_DPAD_LEFT) -1 else 1
                if (first) {
                    show()
                    drag = null
                    now = SystemClock.uptimeMillis()
                    hold = SeekHold(now, output.clock.value.positionMs, direction)
                } else if (!down && hold?.direction == direction) {
                    val destination =
                        hold!!.position(SystemClock.uptimeMillis(), output.clock.value.durationMs)
                    hold = null
                    dispatch(SessionCommand.Seek, destination)
                    menu.interact()
                }
                true
            }
            else -> false
        }
    }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(if (music) Castora.paper else Color.Black)
            .onPreviewKeyEvent(handler)
    ) {
        val wide = maxWidth > maxHeight
        when (kind) {
            ContentKind.Video, ContentKind.Mirroring -> {
                val ratio = item.aspect.coerceIn(.1f, 10f)
                val w = minOf(maxWidth, maxHeight * ratio)
                AndroidView(
                    factory = { SurfaceView(it).also(output::attach) },
                    onRelease = output::detach,
                    update = {},
                    modifier = Modifier.align(Alignment.Center).size(w, w / ratio),
                )
            }
            ContentKind.Image ->
                item.image?.let {
                    Image(
                        it.asImageBitmap(),
                        item.media.title,
                        Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }
            ContentKind.Audio -> MusicScene(item, playing, status, wide)
        }
        val tapLabel = stringResource(if (playing) R.string.play_pause else R.string.play_resume)
        val surfaceAction = if (toggleAllowed) tapLabel else stringResource(R.string.cast_show_controls)
        val trackSummary = listOf(item.media.title, item.media.artist).filter { it.isNotBlank() }.joinToString(", ")
        val latestToggle by rememberUpdatedState(::toggle)
        Box(
            Modifier.matchParentSize()
                .focusRequester(capture)
                .focusable(menu.layer == MenuLayer.Hidden)
                .semantics {
                    if (music && trackSummary.isNotEmpty()) contentDescription = trackSummary
                    onClick(label = surfaceAction) {
                        latestToggle()
                        true
                    }
                }
                .pointerInput(Unit) { detectTapGestures { latestToggle() } }
        )
        if (kind == ContentKind.Video && (clock.phase == MediaPhase.Paused || pulse > .01f))
            Box(
                Modifier.align(Alignment.Center)
                    .alpha(if (clock.phase == MediaPhase.Paused) .86f else pulse)
            ) {
                Glyph(
                    if (clock.phase == MediaPhase.Paused) R.drawable.cast_pause
                    else R.drawable.cast_play,
                    44.dp,
                    Color.White,
                )
            }
        if (
            clock.phase == MediaPhase.Error ||
                clock.phase == MediaPhase.Buffering ||
                (!music && clock.phase == MediaPhase.Ended)
        )
            Text(
                stringResource(status),
                Modifier.align(Alignment.Center)
                    .padding(24.dp)
                    .background(Color(0xE21B202D), RoundedCornerShape(20.dp))
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                style = Castora.text(17, true),
                color = Color.White,
                textAlign = TextAlign.Center,
            )
        if (menu.layer != MenuLayer.Hidden && !dialog) {
            if (!music)
                Spacer(
                    Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .fillMaxHeight(.42f)
                        .background(
                            Brush.verticalGradient(listOf(Color.Transparent, Color(0xD3080D15)))
                        )
                )
            val opacity by
                animateFloatAsState(if (menu.dimmed) .62f else 1f, tween(280), label = "menu")
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(
                        horizontal = maxWidth * .06f,
                        vertical = if (tv) 31.dp else if (wide) 7.dp else 18.dp,
                    )
                    .alpha(opacity)
            ) {
                if (playable)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Pill(
                            tapLabel,
                            ::toggle,
                            if (!seekable && toggleAllowed) Modifier.focusRequester(primary)
                            else Modifier,
                            tone = PillTone.Quiet,
                            icon = if (playing) R.drawable.cast_pause else R.drawable.cast_play,
                            iconOnly = true,
                            enabled = toggleAllowed,
                            tv = tv,
                            inkOverride = ink,
                        )
                        val position =
                            drag ?: hold?.position(now, clock.durationMs) ?: clock.positionMs
                        if (clock.durationMs > 0) {
                            SeekBar(
                                position,
                                clock.durationMs,
                                seekable,
                                ink,
                                if (music) Color(0xFFA79F9D) else Color.White.copy(alpha = .35f),
                                Modifier.weight(1f).focusRequester(primary).onFocusChanged {
                                    onTimeline = it.isFocused
                                },
                                onTimeline && (tv || input.inputMode == InputMode.Keyboard),
                                preview =
                                    hold
                                        ?.takeIf { now - it.startMs >= 360 }
                                        ?.let {
                                            stringResource(
                                                R.string.cast_seek_rate,
                                                clockText(position),
                                                it.rate(now),
                                            )
                                        } ?: drag?.let { clockText(it) },
                                onDrag = {
                                    drag = it
                                    if (it != null) {
                                        hold = null
                                        menu.interact()
                                    }
                                },
                                seek = {
                                    command(SessionCommand.Seek, it)
                                    menu.interact()
                                },
                            )
                            Text(
                                stringResource(
                                    R.string.cast_times,
                                    clockText(position),
                                    clockText(clock.durationMs),
                                ),
                                color = ink,
                                style = Castora.text(15).copy(fontFeatureSettings = "tnum"),
                                maxLines = 1,
                            )
                        } else
                            Text(
                                stringResource(R.string.cast_no_seek),
                                color = ink,
                                style = Castora.text(15),
                            )
                    }
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    if (photo || menu.layer == MenuLayer.Expanded)
                        Pill(
                            stringResource(R.string.play_end),
                            ::exitPrompt,
                            Modifier.align(Alignment.CenterStart)
                                .focusRequester(endButton)
                                .onFocusChanged { onEnd = it.isFocused },
                            if (music) PillTone.Music else PillTone.Video,
                            icon = R.drawable.cast_end,
                            tv = tv,
                        )
                    else
                        Pill(
                            stringResource(R.string.cast_more),
                            ::expand,
                            Modifier.align(Alignment.Center).focusRequester(more).onFocusChanged {
                                onMore = it.isFocused
                            },
                            PillTone.Quiet,
                            icon = R.drawable.cast_down,
                            iconOnly = true,
                            tv = tv,
                            inkOverride = ink,
                        )
                }
            }
        }
        if (dialog)
            ConfirmCast(
                stringResource(R.string.play_end_question),
                stringResource(R.string.cast_end_body),
                stringResource(R.string.play_keep),
                stringResource(R.string.play_end),
                tv,
                {
                    dialog = false
                    menu.interact()
                    returnFocus(if (onEnd || photo) PlayerFocus.End else focus)
                },
                end,
            )
    }
}

@Composable
private fun SeekBar(
    position: Long,
    duration: Long,
    enabled: Boolean,
    ink: Color,
    track: Color,
    modifier: Modifier,
    focused: Boolean,
    preview: String?,
    onDrag: (Long?) -> Unit,
    seek: (Long) -> Unit,
) {
    val fraction = (position.toDouble() / duration).toFloat().coerceIn(0f, 1f)
    val dragAction by rememberUpdatedState(onDrag)
    val commit by rememberUpdatedState(seek)
    val label = stringResource(R.string.cast_timeline)
    BoxWithConstraints(
        modifier
            .height(48.dp)
            .semantics {
                contentDescription = label
                stateDescription = clockText(position) + " / " + clockText(duration)
                progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
                if (enabled)
                    setProgress {
                        commit((it.coerceIn(0f, 1f) * duration).toLong())
                        true
                    }
            }
            .focusable(enabled)
            .then(
                if (!enabled) Modifier
                else
                    Modifier.pointerInput(duration) {
                        try {
                            awaitEachGesture {
                                val first = awaitFirstDown()
                                first.consume()
                                fun at(x: Float) =
                                    ((x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) * duration)
                                        .toLong()
                                dragAction(at(first.position.x))
                                do {
                                    val p =
                                        awaitPointerEvent().changes.firstOrNull {
                                            it.id == first.id
                                        } ?: break
                                    if (p.isConsumed) break
                                    val value = at(p.position.x)
                                    p.consume()
                                    if (!p.pressed) {
                                        commit(value)
                                        break
                                    }
                                    dragAction(value)
                                } while (true)
                                dragAction(null)
                            }
                        } finally {
                            dragAction(null)
                        }
                    }
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Spacer(Modifier.fillMaxWidth().height(4.dp).background(track, CircleShape))
        Spacer(Modifier.fillMaxWidth(fraction).height(4.dp).background(ink, CircleShape))
        val d = if (focused) 15.dp else 10.dp
        Box(
            Modifier.offset(x = maxWidth * fraction - d / 2)
                .size(d)
                .background(ink, CircleShape)
                .then(
                    if (focused)
                        Modifier.border(
                            2.dp,
                            if (ink == Color.White) Color.DarkGray else Color.White,
                            CircleShape,
                        )
                    else Modifier
                )
        )
        if (preview != null)
            Text(
                preview,
                Modifier.align(Alignment.TopStart)
                    .offset(x = ((maxWidth - 80.dp).coerceAtLeast(0.dp) * fraction), y = (-21).dp)
                    .background(Color(0xEE202633), CircleShape)
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                style = Castora.text(13),
                color = Color.White,
            )
    }
}
