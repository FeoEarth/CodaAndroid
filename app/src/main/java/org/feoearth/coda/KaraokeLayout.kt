// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 575e364 KaraokeGlyphRenderer. Android shapes the entire paragraph only once.
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A disjoint region of the shaped paragraph. Several clocks may share one ligature or joined stroke. */
internal class KaraokeRun(
    val crop: Rect,
    val rtl: Boolean,
    private val timings: List<KaraokeGlyphTiming>,
    private val weights: FloatArray? = null,
) {
    val phase = MutableKaraokeGlyphPhase()
    // Partition the cached legacy blur, too. Expanding every crop independently
    // paints neighbouring strokes and their halos more than once.
    var glowLeft = Float.NEGATIVE_INFINITY
    var glowRight = Float.POSITIVE_INFINITY
    var glowTop = Float.NEGATIVE_INFINITY
    var glowBottom = Float.POSITIVE_INFINITY

    fun evaluate(time: Double, reduced: Boolean, scratch: MutableKaraokeGlyphPhase) {
        if (timings.size == 1) {
            timings[0].evaluatePhase(time, reduced, phase)
            return
        }
        if (timings.isEmpty()) return // A row without an anchor remains legible at the base opacity.
        var complete = true
        var reveal = 0f
        var lift = 0f
        var emphasis = 0f
        var glow = 0f
        for (index in timings.indices) {
            timings[index].evaluatePhase(time, reduced, scratch)
            val weight = weights?.get(index) ?: (1f / timings.size)
            if (scratch.reveal < 1f) complete = false
            reveal += scratch.reveal * weight
            lift += scratch.lift * weight
            emphasis = maxOf(emphasis, scratch.emphasis)
            glow = maxOf(glow, scratch.glow)
        }
        phase.set(if (complete) 1f else reveal.coerceIn(0f, 1f), lift.coerceIn(0f, 1f), emphasis, glow)
    }
}

/** Advance boxes are timing anchors, not pixel ownership. Only a blank column can
 * separate two independently moving pieces. Otherwise keep the shared ink together. */
internal object KaraokeLayout {
    private class Anchor(val left: Float, val right: Float, val rtl: Boolean, val timing: KaraokeGlyphTiming)

    fun shape(
        text: TextLayoutResult, bitmap: Bitmap, padding: Int, timings: List<KaraokeGlyphTiming>, scale: Float = 1f,
    ): List<KaraokeRun> {
        val rows = Array(text.lineCount) { mutableListOf<Anchor>() }
        val length = text.layoutInput.text.length
        for (time in timings) {
            if (time.whitespace || time.start !in 0 until length || time.end <= time.start) continue
            var start = time.start
            while (start < minOf(time.end, length)) {
                val row = text.getLineForOffset(start)
                val end = minOf(time.end, text.getLineEnd(row), length)
                if (end <= start) break
                var left = Float.POSITIVE_INFINITY
                var right = Float.NEGATIVE_INFINITY
                for (i in start until end) {
                    val box = text.getBoundingBox(i)
                    left = minOf(left, box.left, box.right)
                    right = maxOf(right, box.left, box.right)
                }
                if (left.isFinite() && right.isFinite()) {
                    rows[row] += Anchor(left * scale + padding, right * scale + padding,
                        text.getBidiRunDirection(start) == ResolvedTextDirection.Rtl, time)
                }
                start = end
            }
        }
        val runs = mutableListOf<KaraokeRun>()
        val width = bitmap.width
        val firstInk = IntArray(width)
        val lastInk = IntArray(width)
        val scan = IntArray(width * minOf(16, bitmap.height))
        var top = 0
        for ((row, anchors) in rows.withIndex()) {
            val bottom = if (row == rows.lastIndex) bitmap.height else
                ((text.getLineBottom(row) * scale).roundToInt() + padding).coerceIn(top, bitmap.height)
            firstInk.fill(bottom)
            lastInk.fill(-1)
            val firstRun = runs.size
            var y = top
            while (y < bottom) {
                val lines = minOf(16, bottom - y)
                bitmap.getPixels(scan, 0, width, 0, y, width, lines)
                for (i in 0 until width * lines) if (scan[i] ushr 24 != 0) {
                    val x = i % width
                    val at = y + i / width
                    if (firstInk[x] == bottom) firstInk[x] = at
                    lastInk[x] = at
                }
                y += lines
            }
            anchors.sortBy { it.left }
            var start = 0
            var group = 0
            fun append(end: Int, until: Int) {
                var left = start
                var right = end
                while (left < right && lastInk[left] < 0) left++
                while (left < right && lastInk[right - 1] < 0) right--
                if (left < right) {
                    // Centre expansion on actual ink, not on the first/last
                    // line's paragraph padding. Keep a connected stroke intact.
                    var inkTop = bottom
                    var inkBottom = top
                    for (x in left until right) {
                        inkTop = minOf(inkTop, firstInk[x])
                        inkBottom = maxOf(inkBottom, lastInk[x] + 1)
                    }
                    val groupAnchors = anchors.subList(group, until)
                    val weights = if (groupAnchors.size <= 1) null else {
                        val widths = FloatArray(groupAnchors.size) {
                            val a = groupAnchors[it]
                            (a.right - a.left).coerceAtLeast(0f)
                        }
                        // Zero-advance components of a ligature share one cell.
                        val total = widths.sum()
                        if (widths.any { it == 0f }) null else widths.apply {
                            for (i in indices) this[i] /= total
                        }
                    }
                    val run = KaraokeRun(Rect(left, inkTop, right, inkBottom), groupAnchors.firstOrNull()?.rtl == true,
                        groupAnchors.map { it.timing }, weights)
                    if (runs.size > firstRun) {
                        val previous = runs.last()
                        val boundary = (previous.crop.right + left) * .5f
                        previous.glowRight = boundary
                        run.glowLeft = boundary
                    }
                    if (row > 0) run.glowTop = top.toFloat()
                    if (row < rows.lastIndex) run.glowBottom = bottom.toFloat()
                    runs += run
                }
                start = end
                group = until
            }
            for (i in 1 until anchors.size) {
                val previous = anchors[i - 1]
                val next = anchors[i]
                if (next.left < previous.right - 1f || next.right <= next.left || previous.right <= previous.left) continue
                val middle = ((previous.right + next.left) / 2).roundToInt()
                val reach = ceil(minOf(previous.right - previous.left, next.right - next.left) * .25f).toInt()
                for (d in 0..reach) {
                    val cut = when {
                        middle + d in start + 1 until width && lastInk[middle + d] < 0 -> middle + d
                        middle - d in start + 1 until width && lastInk[middle - d] < 0 -> middle - d
                        else -> continue
                    }
                    append(cut, i)
                    break
                }
            }
            append(width, anchors.size)
            top = bottom
        }
        return runs
    }
}
