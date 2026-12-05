package com.echo.xcast.realtime.surface

import com.echo.xcast.ui.api.ContentRect
import kotlin.math.abs

/** Pure temporal classifier. Unknown/dark evidence never manufactures a new crop. */
internal class PortraitBoundsDetector(initialCrop: ContentRect = ContentRect.FULL) {
    data class Column(var activeRows: Int, var mean: Float, var variance: Float, var peak: Float)
    var confirmed: ContentRect = initialCrop
        private set
    var reason = "full"
        private set
    private var candidate: ContentRect? = null
    private var candidateSince = 0L
    private var outsideSince: Long? = null
    private var lastAt = Long.MIN_VALUE
    private var active = IntArray(0)
    fun reset() { confirmed = ContentRect.FULL; candidate = null; outsideSince = null; lastAt = Long.MIN_VALUE; reason = "reset" }
    fun observe(columns: List<Column>, width: Int, height: Int, atMs: Long): ContentRect {
        if (width <= 0 || height <= 0 || columns.size < 64 || atMs <= lastAt) return confirmed
        val interrupted = lastAt != Long.MIN_VALUE && atMs - lastAt > 500
        lastAt = atMs
        if (interrupted) { candidate = null; outsideSince = null }
        if (active.size != columns.size) active = IntArray(columns.size)
        var informative = 0
        for (i in columns.indices) {
            active[i] = Integer.bitCount(columns[i].activeRows)
            if (columns[i].peak >= .12f && active[i] >= 8) informative++
        }
        if (confirmed != ContentRect.FULL) {
            // Restoring the full source is deliberately easier than accepting a new crop.
            // Night video may only have a one-row watermark or small lights beyond the old
            // phone bounds. Evaluate that evidence BEFORE the portrait brightness gate.
            val margin = 4
            var outside = 0
            var sparse = 0
            var run = 0
            var longestRun = 0
            val cropLeft = (confirmed.left * columns.size).toInt() - margin
            val cropRight = (confirmed.right * columns.size).toInt() + margin
            for (i in columns.indices) {
                val beyond = i < cropLeft || i > cropRight
                if (beyond && active[i] >= 12) outside++
                if (beyond && active[i] > 0 && columns[i].peak >= .12f) {
                    sparse++; run++; longestRun = maxOf(longestRun, run)
                } else run = 0
            }
            val strong = outside >= columns.size / 40
            val coherent = sparse >= maxOf(8, columns.size / 100) && longestRun >= 3
            if (strong || coherent) {
                if (outsideSince == null) outsideSince = atMs
                reason = "outside_candidate"
                if (atMs - outsideSince!! >= if (strong) 200 else 600) {
                    confirmed = ContentRect.FULL; candidate = null; outsideSince = null; reason = "outside_content"
                }
            } else {
                outsideSince = null
                reason = if (informative < columns.size / 50) "dark_hold" else "portrait_hold"
            }
            return confirmed // Never tighten an already accepted phone rectangle during a dark scene.
        }
        if (informative < columns.size / 50) {
            candidate = null; outsideSince = null; reason = "dark_hold"; return confirmed
        }
        val left = active.indexOfFirst { it >= 8 }
        val right = active.indexOfLast { it >= 8 }
        if (left < 0 || right <= left) { candidate = null; return confirmed }
        val aspect = (right - left + 1).toFloat() / columns.size * width / height
        fun black(index: Int) = active[index] <= 1 && columns[index].mean < .055f && columns[index].variance < .002f
        var outerCount = 0
        var blackCount = 0
        for (i in columns.indices) if (i < left - 2 || i >= right + 3) {
            outerCount++
            if (black(i)) blackCount++
        }
        fun rowCoverage(start: Int, end: Int): Int {
            var bits = 0
            for (i in start.coerceAtLeast(0)..end.coerceAtMost(columns.lastIndex)) bits = bits or columns[i].activeRows
            return Integer.bitCount(bits)
        }
        val valid = aspect in .30f.. .85f && left > columns.size / 8 && right < columns.size * 7 / 8 &&
            abs(left - (columns.lastIndex - right)) <= columns.size * .025f &&
            blackCount >= outerCount * .98f &&
            // A portrait video detail page can have a dark player in its top third.
            // Both edges must still cover at least two thirds of all sampled rows.
            rowCoverage(left, left + 8) >= 22 && rowCoverage(right - 8, right) >= 22
        if (!valid) { candidate = null; reason = "insufficient_edges"; return confirmed }
        // Expand by one probe column; never cut into the first lit source pixel.
        val next = ContentRect((left - 1).coerceAtLeast(0).toFloat() / columns.size, 0f,
            (right + 2).coerceAtMost(columns.size).toFloat() / columns.size, 1f)
        val previous = candidate
        if (previous == null || abs(previous.left - next.left) * width > 4 || abs(previous.right - next.right) * width > 4) {
            candidate = next; candidateSince = atMs; reason = "candidate"
        } else if (atMs - candidateSince >= 1600) {
            confirmed = ContentRect(minOf(previous.left, next.left), 0f, maxOf(previous.right, next.right), 1f)
            reason = "portrait_confirmed"
        }
        return confirmed
    }
}
