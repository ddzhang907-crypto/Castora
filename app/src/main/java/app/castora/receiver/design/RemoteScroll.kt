package app.castora.receiver.design

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import kotlinx.coroutines.launch

/** TV actions run horizontally. Up/down moves reading matter that exceeds the viewport. */
@Composable
internal fun Modifier.remoteScroll(state: ScrollState): Modifier {
    val scope = rememberCoroutineScope()
    return onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionDown -> if (state.canScrollForward) 1 else 0
            Key.DirectionUp -> if (state.canScrollBackward) -1 else 0
            else -> 0
        }
        if (direction != 0 && event.type == KeyEventType.KeyDown) {
            scope.launch { state.scrollBy(state.viewportSize * .72f * direction) }
            true
        } else false
    }
}
