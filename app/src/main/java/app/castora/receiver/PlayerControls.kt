package app.castora.receiver

import androidx.compose.runtime.*
import java.util.Locale

internal enum class MenuLayer {
    Hidden,
    Progress,
    Expanded,
}

@Stable
internal class PlayerMenu {
    var layer by mutableStateOf(MenuLayer.Hidden)
        private set

    var dimmed by mutableStateOf(false)
        private set

    var activity by mutableIntStateOf(0)
        private set

    fun interact() {
        if (layer == MenuLayer.Hidden) layer = MenuLayer.Progress
        dimmed = false
        activity++
    }

    fun expand() {
        interact()
        layer = MenuLayer.Expanded
    }

    fun dim() {
        if (layer != MenuLayer.Hidden) dimmed = true
    }

    fun hide() {
        layer = MenuLayer.Hidden
        dimmed = false
    }
}

internal fun clockText(ms: Long): String {
    val sec = ms.coerceAtLeast(0) / 1000
    return if (sec >= 3600)
        String.format(Locale.ROOT, "%d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    else String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60)
}

internal data class SeekHold(val startMs: Long, val originMs: Long, val direction: Int) {
    fun rate(now: Long): Int =
        when {
            now - startMs < 1250 -> 8
            now - startMs < 2450 -> 24
            else -> 64
        }

    fun position(now: Long, duration: Long): Long {
        val ms = (now - startMs).coerceAtLeast(0)
        val delta =
            5000L +
                (ms - 360).coerceIn(0, 890) * 8 +
                (ms - 1250).coerceIn(0, 1200) * 24 +
                (ms - 2450).coerceAtLeast(0) * 64
        return (originMs + direction * delta).coerceIn(0, duration.coerceAtLeast(0))
    }
}
