// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.roundToInt

/** Only transcript evidence belongs here. All ratios refer to sung content, not instrumental gaps. */
internal data class LyricQuality(
    val wordCoverage: Double,
    val completeness: Double,
    val timeline: Double,
    val annotations: Double,
    val lineCount: Int,
    val units: Int = 0,
) {
    val measuredUnits get() = (units * wordCoverage).roundToInt()

    // A fully timed excerpt or a sheet with broken clocks is not a full song.
    // Count real notes on mixed rows, discount their bonus on a short/invalid sheet.
    private val contentScore get() = if (lineCount == 0) 0.0 else
        24 * wordCoverage * (.25 + .75 * completeness) * timeline +
            10 * completeness + 6 * timeline
    val score get() = contentScore + 3 * annotations

    // Compare the same amount of sung content. A genuinely missing verse
    // costs more than the maximum bonus for timing only the remaining text.
    fun bodyScore(referenceUnits: Int): Double {
        val missing = (referenceUnits - units).coerceAtLeast(0)
        return contentScore - 32.0 * missing / referenceUnits.coerceAtLeast(1)
    }

    fun transcriptScore(referenceUnits: Int) = bodyScore(referenceUnits) + 3 * annotations

    val fullyMeasured get() = lineCount > 0 && wordCoverage == 1.0 && timeline == 1.0

    /** For progressive replacement, not for identifying a recording. One small
     * metric change may accompany a net improvement. A verified extra verse
     * can lower the ratio without taking any timed words away. */
    fun preserves(base: LyricQuality): Boolean {
        if (base.lineCount == 0) return true
        if (lineCount == 0 || timeline + .06 < base.timeline || completeness + .07 < base.completeness) return false
        if (base.fullyMeasured && !fullyMeasured) return false
        if (units > 0 && units < base.units * .90) return false
        if (fullyMeasured && !base.fullyMeasured) return true
        if (wordCoverage + .025 < base.wordCoverage) return false
        val reference = maxOf(base.units, units)
        return transcriptScore(reference) + .001 >= base.transcriptScore(reference)
    }

    val high get() = fullyMeasured && completeness >= .90 && lineCount >= 4

    companion object {
        fun evaluate(document: LyricDocument, duration: Long): LyricQuality {
            val lines = document.lines.filterNot(LyricLine::isInterlude)
            if (lines.isEmpty()) return LyricQuality(0.0, 0.0, 0.0, 0.0, 0)
            var characterCount = 0
            var timed = 0
            var invalid = 0
            for (row in lines) {
                characterCount += countSpokenUnits(row.text)
                if (row.syllables.isEmpty()) continue
                if (row.syllables.joinToString("") { it.text }.trim() != row.text.trim()) {
                    invalid++
                    continue
                }
                if (row.isPhraseEnvelope) continue
                var latest = -1L
                var broken = false
                for (note in row.syllables) {
                    if (!note.measured || note.spokenUnits == 0) continue
                    // Overlapping releases are common. Reversed onsets and notes
                    // outside the track are not additional evidence of coverage.
                    if (note.time < latest - 50 || note.time < row.time - 900 ||
                        duration > 0 && note.time + note.duration > duration + 2_000) {
                        broken = true
                        continue
                    }
                    latest = maxOf(latest, note.time)
                    timed += note.spokenUnits
                }
                if (broken) invalid++
            }
            val length = (lines.last().time - lines.first().time).coerceAtLeast(0L)
            val textCoverage = minOf(1.0, characterCount / (duration.takeIf { it > 0 }?.times(.00048) ?: 35.0).coerceAtLeast(10.0))
            val span = if (duration > 0) minOf(1.0, length / (duration * .62)) else minOf(1.0, length / 20_000.0)
            val repeatStarts = lines.zipWithNext().count { (a, b) -> b.time < a.time ||
                b.time == a.time && a.background == b.background && a.agent == b.agent && (a.duration == null || b.duration == null) }
            val endWithinTrack = duration <= 0 || lines.last().time <= duration + 2_000
            val timing = (1.0 - (invalid + repeatStarts).coerceAtMost(lines.size).toDouble() / lines.size) * if (endWithinTrack) 1.0 else .55
            val annotations = lines.count { !it.translation.isNullOrBlank() } * .6 +
                lines.count { !it.romanization.isNullOrBlank() } * .3 + lines.count { it.agent != null || it.background } * .1
            return LyricQuality(timed.toDouble() / characterCount.coerceAtLeast(1), .60 * textCoverage + .40 * span, timing,
                annotations / lines.size, lines.size, characterCount)
        }
    }
}

internal data class LyricSelection(
    val source: LyricSource,
    val recording: Track?,
    val document: LyricDocument,
    val match: LyricMatch,
    val quality: LyricQuality,
    val supplementalSources: Set<LyricSource> = emptySet(),
    val binding: String? = null,
    val outdated: Boolean = false,
    val contributor: String? = null,
    // An assembled preview is never an independent recording reference.
    val bodyFused: Boolean = false,
) {
    // Metadata has already passed the recording gate. Bound its contribution so
    // an exact catalogue id cannot outweigh measured notes. Credit an attributed human
    // transcription only among otherwise close, complete renditions.
    val score get() = rank(quality.units)
    fun rank(referenceUnits: Int) = quality.transcriptScore(referenceUnits) + match.rankBonus +
        (if (!contributor.isNullOrBlank() && quality.high) 1.0 else 0.0)
    val fullyTimed get() = quality.fullyMeasured && document.lines.all { it.isInterlude || it.hasMeasuredTiming }
    val canFinishEarly get() = !outdated && !bodyFused && when {
        document.instrumental -> match.confidence == LyricConfidence.Direct || match.confidence == LyricConfidence.Manual
        match.confidence == LyricConfidence.Metadata -> false
        else -> quality.high && fullyTimed
    }
}
