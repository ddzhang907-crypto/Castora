package app.castora.receiver

import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.castora.receiver.design.*
import com.echo.xcast.api.*

@Composable
internal fun RemoteControls(tile: MirrorTile, port: RemoteInputPort, aspect: Float?, tv: Boolean, close: () -> Unit) {
    val target = remember(tile.id) { ControlTarget(tile.renderId, 1) }
    val request = remember(port, target) { port.request(target) }
    DisposableEffect(request) { onDispose { request.close() } }
    val status by request.state.collectAsState()
    val finish by rememberUpdatedState(close)
    BackHandler { finish() }
    when (status.phase) {
        RemoteInputPhase.CLOSED -> LaunchedEffect(request) { finish() }
        RemoteInputPhase.PAIRING -> ConfirmCast(stringResource(R.string.wall_control),
            stringResource(R.string.wall_fingerprints, status.localFingerprint, status.peerFingerprint),
            stringResource(R.string.cast_cancel), stringResource(R.string.wall_allow), tv,
            { request.confirmPairing(false); finish() }, { request.confirmPairing(true) })
        RemoteInputPhase.WAITING, RemoteInputPhase.ACTIVE -> BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val lease = request.lease
            if (lease != null && status.phase == RemoteInputPhase.ACTIVE && aspect != null && aspect > 0) {
                val width = minOf(maxWidth, maxHeight * aspect)
                AndroidView(factory = { ctx -> View(ctx).apply {
                    isFocusableInTouchMode = true
                    setOnKeyListener { _, code, event ->
                        val usage = when (code) {
                            KeyEvent.KEYCODE_DPAD_UP -> 82
                            KeyEvent.KEYCODE_DPAD_DOWN -> 81
                            KeyEvent.KEYCODE_DPAD_LEFT -> 80
                            KeyEvent.KEYCODE_DPAD_RIGHT -> 79
                            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER -> 40
                            else -> return@setOnKeyListener false
                        }
                        lease.capabilities.keyboard && lease.send(RemoteInput.Key(usage, event.action == KeyEvent.ACTION_DOWN))
                    }
                    setOnTouchListener { view, event ->
                        val caps = lease.capabilities
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL || event.pointerCount > caps.maxContacts) {
                            finish(); return@setOnTouchListener true
                        }
                        val points = (0 until event.pointerCount).map { i -> RemoteInput.Contact(event.getPointerId(i),
                            (event.getX(i) / view.width).coerceIn(0f, 1f), (event.getY(i) / view.height).coerceIn(0f, 1f)) }
                        val action = when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> "down"
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> "up"
                            MotionEvent.ACTION_MOVE -> "move"
                            else -> return@setOnTouchListener false
                        }
                        val point = points[event.actionIndex]
                        val input = if (caps.mode == "legacy") RemoteInput.Pointer(
                            when (action) { "down" -> 0; "up" -> 1; else -> 2 }, point.x, point.y)
                            else RemoteInput.Touch(action, point.id, points)
                        if (!lease.send(input)) finish()
                        true
                    }
                    requestFocus()
                } }, modifier = Modifier.size(width, width / aspect))
            }
            Pill(stringResource(R.string.wall_leave_control), close, Modifier.align(Alignment.BottomEnd).padding(12.dp),
                tone = PillTone.Video, small = true, tv = tv)
        }
    }
}
