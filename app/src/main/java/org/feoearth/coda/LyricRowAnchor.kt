// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.text.TextLayoutResult
import kotlin.math.roundToInt

/** Keep the sung text in the unmasked area. Translation below the main
 * paragraph must not move its anchor. Only wrapped paragraphs too tall for
 * the reading area need a new target as successive visual lines begin. */
internal class LyricRowAnchor(
    text: TextLayoutResult, mainTop: Int, timings: List<KaraokeGlyphTiming>, available: Int,
) {
    private val followWraps = text.lineCount > 1 && text.size.height > available * .8f && timings.isNotEmpty()
    private val targets = if (!followWraps) intArrayOf(mainTop + (text.size.height * LyricFocusAnchor).roundToInt())
        else IntArray(text.lineCount) { i ->
            val top = text.getLineTop(i)
            mainTop + (top + (text.getLineBottom(i) - top) * LyricFocusAnchor).roundToInt()
        }
    private val starts = DoubleArray(targets.size) { Double.POSITIVE_INFINITY }

    private var count = 1

    init {
        if (followWraps) for (glyph in timings) {
            if (glyph.start !in 0 until text.layoutInput.text.length || glyph.whitespace) continue
            val row = text.getLineForOffset(glyph.start)
            starts[row] = minOf(starts[row], glyph.startsAt)
        }
        // Empty visual lines have no cue. Compact them once so a paragraph
        // break cannot block the remaining lines, even after a backwards seek.
        starts[0] = Double.NEGATIVE_INFINITY
        for (row in 1 until starts.size) {
            if (!starts[row].isFinite() || starts[row] <= starts[count - 1]) continue
            starts[count] = starts[row]
            targets[count++] = targets[row]
        }
    }

    val followsTime get() = count > 1

    fun offset(time: Double): Int {
        if (count == 1) return targets[0]
        val index = starts.binarySearch(time, toIndex = count)
        return targets[if (index < 0) -index - 2 else index]
    }
}
