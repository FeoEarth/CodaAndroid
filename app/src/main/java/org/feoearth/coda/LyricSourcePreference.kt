// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.abs

/** Applied to automatic choices only. Never changes recording evidence,
 * objective quality, donor ordering or the score used to accept a repair. */
internal object LyricSourcePreference {
    private val weights = mapOf(LyricSource.QQ to 2.5, LyricSource.Amll to 1.5)
    val priority get() = weights.keys

    private fun eligible(item: LyricSelection) = !item.outdated && !item.bodyFused &&
        !item.document.instrumental && item.quality.units > 0 &&
        (item.match.confidence == LyricConfidence.Direct || item.match.confidence == LyricConfidence.Recording)

    // Use a single objective leader as the comparison point. Pairwise sorting
    // with a sliding "close enough" window would depend on arrival order.
    private fun comparable(a: LyricSelection, b: LyricSelection, units: Int): Boolean {
        if (!eligible(a) || !eligible(b)) return false
        val x = a.quality
        val y = b.quality
        return abs(x.wordCoverage - y.wordCoverage) <= .025 &&
            abs(x.completeness - y.completeness) <= .07 && abs(x.timeline - y.timeline) <= .06 &&
            abs(x.transcriptScore(units) - y.transcriptScore(units)) <= 2.5 &&
            a.fullyTimed == b.fullyTimed
    }

    private fun weight(item: LyricSelection) = weights[item.source] ?: 0.0

    fun choose(
        leader: LyricSelection, ranked: List<LyricSelection>, units: Int,
        admissible: (LyricSelection) -> Boolean,
    ): LyricSelection {
        var best = leader
        val leaderBonus = weight(leader)
        var highest = leader.rank(units) + leaderBonus
        for (item in ranked) {
            val bonus = weight(item)
            if (bonus <= leaderBonus) continue
            val score = item.rank(units) + bonus
            if (score <= highest || !comparable(leader, item, units) || !admissible(item)) continue
            best = item
            highest = score
        }
        if (best !== leader) lyricEvent(best.source, "preference.bonus", (weight(best) * 100).toLong())
        return best
    }

    /** A preview has not gone through this round's clock checks. It must not
     * confer identity on a new result or gain a preference across editions. */
    fun replacesPreview(old: LyricSelection, next: LyricSelection, clocks: LyricClockChecks): Boolean? {
        if (weight(old) == weight(next)) return null
        val units = maxOf(old.quality.units, next.quality.units)
        if (!comparable(old, next, units)) return null
        val proof = clocks.check(old, next) ?: return null
        if (old.fullyTimed && next.quality.units < old.quality.units && LyricFusion.hasOmission(next, old, proof.reversed()))
            return false
        if (next.fullyTimed && old.quality.units < next.quality.units && LyricFusion.hasOmission(old, next, proof))
            return true
        val delta = next.rank(units) + weight(next) - (old.rank(units) + weight(old))
        return if (delta == 0.0) null else delta > 0.0
    }
}
