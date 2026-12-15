// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.IdentityHashMap
import kotlin.math.abs

/** One offset per recording. Variation of line cues is not a licence to
 * stretch individual notes. All links are monotone, one occurrence at a time. */
internal class LyricClock private constructor(
    val links: List<LyricAlignment.Link>,
    val offset: Long,
    val window: Long,
) {
    fun reversed() = LyricClock(links.map { LyricAlignment.Link(it.secondary, it.primary) }, -offset, window)

    /** Plain LRC often has no vocal parts. Resolve an unmarked cue only after
     * the rest of the recording agrees, never when two voices can claim it.
     * Only the annotation donor is tagged. The sung timeline stays intact. */
    fun resolveParts(own: List<LyricLine>, shifted: List<LyricLine>, shift: Long = 0): List<LyricLine> {
        if (shifted.none { it.background }) return own
        var rows: MutableList<LyricLine>? = null
        for (index in 1 until links.size) {
            val left = links[index - 1]
            val right = links[index]
            if (right.primary - left.primary != 2 || right.secondary - left.secondary != 2) continue
            val i = left.primary + 1
            val j = left.secondary + 1
            val printed = own[i]
            val voice = shifted[j]
            if (!voice.background || !voice.hasMeasuredTiming || printed.agent != null || printed.background ||
                printed.duration != null || printed.syllables.isNotEmpty() || printed.isInterlude ||
                abs(voice.time + shift - printed.time) > 120) continue
            if (LyricAlignment.nearby(own, printed.time, 240).singleOrNull() != i ||
                LyricAlignment.nearby(shifted, printed.time - shift, 240).singleOrNull() != j) continue
            val key = LyricTextIdentity.sungKey(printed.text)
            if (key.length < 2 || key != LyricTextIdentity.sungKey(voice.text)) continue
            if (rows == null) rows = own.toMutableList()
            rows[i] = printed.copy(background = true)
        }
        return rows ?: own
    }

    companion object {
        private fun List<Long>.middle() = sorted()[size / 2]

        fun between(
            primary: List<LyricLine>, secondary: List<LyricLine>, reject: (String) -> Unit = {},
        ): LyricClock? {
            val required = minOf(primary.count { !it.isInterlude }, secondary.count { !it.isInterlude })
            fun fail(reason: String): LyricClock? {
                reject(reason)
                return null
            }
            if (required < 3) return fail("anchors")
            val offsets = mutableListOf<Long>()
            val keys = mutableSetOf<String>()
            fun anchor(a: IntRange, b: Int) {
                keys += a.joinToString("") { LyricTextIdentity.sungKey(primary[it].text) }
                offsets += primary[a.first].time - secondary[b].time
            }
            LyricSpans.phrases(primary, secondary, 0, 2_500) { a, b -> anchor(a, b.first) }
            if (offsets.size < 3 || offsets.size * 2 < required) {
                offsets.clear()
                keys.clear()
                for (link in LyricAlignment.exact(primary, secondary, 2_500, minKeyLength = 2))
                    anchor(link.primary..link.primary, link.secondary)
            }
            val n = offsets.size
            if (n < 3 || n * 2 < required) return fail("anchors")
            if (keys.size < 2) return fail("repeated")
            val median = offsets.middle()
            if (abs(median) > 1_500) return fail("lead")
            val residuals = offsets.map { abs(it - median) }
            // Sparse evidence or two measured clocks need close agreement.
            // For noisy LRC, use median absolute deviation bounded by cadence.
            val precise = primary.count { it.hasMeasuredTiming } * 2 >= primary.size &&
                secondary.count { it.hasMeasuredTiming } * 2 >= secondary.size
            val ceiling = if (n < 5 || precise) 240L else {
                val gaps = primary.zipWithNext { a, b -> b.time - a.time }.filter { it > 0 }
                ((gaps.takeIf { it.isNotEmpty() }?.middle() ?: 0L) / 4).coerceIn(240, 520)
            }
            val window = (residuals.middle() * 3 + 80).coerceIn(240, ceiling)
            if (residuals.count { it <= window } * 5 < n * 4) return fail("scatter")

            // A widening window must never legitimize different playback rates.
            // Compare the edges and the fitted drift over the entire anchor sequence.
            val edge = maxOf(1, n / 4)
            if (abs(offsets.take(edge).average() - offsets.takeLast(edge).average()) > 260)
                return fail("drift")
            val middle = (n - 1) / 2.0
            var trend = 0.0
            for (i in offsets.indices) trend += (i - middle) * (offsets[i] - median)
            if (abs(trend) * 12 / (n * (n + 1.0)) > 300) return fail("drift")

            val exact = LyricAlignment.exact(primary, secondary, window, median)
            return LyricClock(LyricAlignment.includingVariants(primary, secondary, exact, minOf(window, 350)),
                median, window)
        }
    }
}

// Per resolution only. A new clock (including a late native response) invalidates
// old evidence. Keep both positive and negative proofs for immutable documents.
internal class LyricClockChecks {
    private var reference: LyricDocument? = null
    private var lines = emptyList<LyricLine>()
    private val checks = IdentityHashMap<LyricDocument, LyricClock?>()

    fun check(anchor: LyricSelection, candidate: LyricSelection): LyricClock? {
        if (reference !== anchor.document) {
            reference = anchor.document
            lines = LyricRepair.clean(anchor.document).lines
            checks.clear()
        }
        if (checks.containsKey(candidate.document)) return checks[candidate.document]
        val clock = LyricClock.between(lines, LyricRepair.clean(candidate.document).lines) {
            lyricEvent(candidate.source, "exclude.$it")
        }
        checks[candidate.document] = clock
        return clock
    }
}
