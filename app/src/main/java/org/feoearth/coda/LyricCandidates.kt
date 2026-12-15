// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Identity and audio-clock evidence admit a candidate. Neither grants
 * ownership of the displayed text, segmentation or sung timestamps. */
internal object LyricCandidates {
    private fun order(units: Int) = compareByDescending<LyricSelection> { it.rank(units) }
        .thenByDescending { it.quality.measuredUnits }
        .thenByDescending { it.match.confidence }
        .thenBy { it.source.name }
        .thenBy { it.recording?.id.orEmpty() }

    fun reference(items: List<LyricSelection>) = items.asSequence().filter {
        !it.bodyFused && it.match.confidence == LyricConfidence.Direct && it.quality.lineCount >= 3
    }.minWithOrNull(order(0))

    fun select(
        items: List<LyricSelection>, duration: Long, clocks: LyricClockChecks = LyricClockChecks(),
        automatic: Boolean = true,
    ) = prefer(items, clocks, automatic).finish(duration)

    fun prefer(items: List<LyricSelection>, clocks: LyricClockChecks, automatic: Boolean = true): Preference {
        val vocal = items.filterNot { it.document.instrumental }
        if (vocal.isEmpty()) return Preference(items.minWith(order(0)))
        items.filter { it.document.instrumental && it.match.confidence == LyricConfidence.Direct }
            .minWithOrNull(order(0))?.let { return Preference(it) }
        if (vocal.size == 1) return Preference(vocal.single())
        val reliable = vocal.filter { it.match.confidence != LyricConfidence.Metadata }
        val anchor = reference(vocal) ?: reliable.filter { it.quality.lineCount >= 3 }.minWithOrNull(order(0))
            ?: return Preference(reliable.ifEmpty { vocal }.minWith(order(0)))
        val verified = vocal.mapNotNull { item ->
            if (item === anchor) return@mapNotNull item
            if (clocks.check(anchor, item) == null) return@mapNotNull null
            if (item.match.confidence != LyricConfidence.Metadata) item else
                item.copy(match = item.match.copy(confidence = LyricConfidence.Recording))
        }
        val largest = verified.maxOf { it.quality.units }
        val ranked = verified.sortedWith(order(largest))
        for (item in ranked) lyricEvent(item.source, "rank", (item.rank(largest) * 100).toLong())

        fun clock(a: LyricSelection, b: LyricSelection): LyricClock? = when {
            a === anchor -> clocks.check(anchor, b)
            b === anchor -> clocks.check(anchor, a)?.reversed()
            else -> LyricClock.between(LyricRepair.clean(a.document).lines, LyricRepair.clean(b.document).lines)
        }
        // A fully timed excerpt is not a full song. Require concrete missing
        // content, not different line counts, punctuation or note boundaries.
        fun isComplete(item: LyricSelection) = item.fullyTimed && ranked.none { other ->
            other.quality.units > item.quality.units && other.quality.timeline >= .94 &&
                clock(item, other)?.let { LyricFusion.hasOmission(item, other, it) } == true
        }
        val complete = ranked.firstOrNull(::isComplete)
        val leader = complete ?: ranked.first()
        val primary = if (!automatic) leader else LyricSourcePreference.choose(leader, ranked, largest) {
            complete == null || isComplete(it)
        }
        // Repair with available measured notes before considering plain rows.
        val ordered = if (complete != null) ranked else ranked.sortedByDescending { it.quality.measuredUnits > 0 }
        val donors = ordered.asSequence().filter { it !== primary && (complete == null || it.quality.annotations > 0) }
            .mapNotNull { other -> clock(primary, other)?.let { other to it } }
        return Preference(primary, complete == null, largest, leader, donors)
    }

    /** Only the independent winner is published during discovery. A composite
     * cannot win the race, terminate a search or become the next reference. */
    class Preference(
        val primary: LyricSelection,
        val needsRepair: Boolean = false,
        private val units: Int = primary.quality.units,
        private val objectiveLeader: LyricSelection = primary,
        private val donors: Sequence<Pair<LyricSelection, LyricClock>> = emptySequence(),
    ) {
        fun finish(duration: Long): LyricSelection {
            var best = primary
            for ((donor, proof) in donors) {
                val before = best
                val clock = if (before === primary) proof else null
                best = LyricFusion.supplement(before, donor, duration, clock, needsRepair)
                if (before !== best) {
                    before.quality.log(before.source, "fusion.before")
                    best.quality.log(best.source, "fusion.after")
                }
            }
            if (!best.bodyFused) return best
            // A preference must never lower the objective bar for accepting a repair.
            val span = maxOf(units, best.quality.units)
            val benchmark = maxOf(primary.rank(span), objectiveLeader.rank(span))
            return if (best.rank(span) > benchmark && best.quality.measuredUnits >= primary.quality.measuredUnits)
                best else primary
        }
    }
}
