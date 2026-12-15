// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.abs

internal object LyricFusion {
    private fun List<LyricSyllable>.shifted(offset: Long) = map { word ->
        word.copy(time = if (word.time < 0) word.time else word.time + offset, timing = if (word.timing == LyricTimingOrigin.Original)
            LyricTimingOrigin.AlignedSource else word.timing, authoredOnset = false)
    }

    fun agrees(primary: LyricDocument, secondary: LyricDocument, reject: (String) -> Unit = {}): Boolean =
        LyricClock.between(LyricRepair.clean(primary).lines, LyricRepair.clean(secondary).lines, reject) != null

    /** Only an authenticated gap or an excerpt missing an entire edge
     * disqualifies an otherwise complete transcript. A different number of
     * lines is common when a provider joins multiple phrases into one cue. */
    fun hasOmission(primary: LyricSelection, other: LyricSelection, clock: LyricClock): Boolean {
        val own = LyricRepair.clean(primary.document).lines
        val donor = LyricRepair.clean(other.document).lines
        if (own.isEmpty() || donor.isEmpty()) return false
        // Two or more additional distinct lines outside the excerpt indicate
        // a missing section. One line needs the stricter edge check below.
        if (primary.quality.units < other.quality.units * .90) {
            val first = own.first().time - clock.offset - 2_500
            val last = own.last().time - clock.offset + 2_500
            val outside = donor.filter { !it.isInterlude && it.time !in first..last }
            if (outside.size >= 2 && !LyricSpans.covers(donor, own, -clock.offset)) {
                val known = LyricAlignment.keys(own).toSet()
                if (LyricAlignment.keys(outside).any { it.length >= 2 && it !in known }) return true
            }
        }
        return additions(own, donor, clock, protectTimed = true).isNotEmpty()
    }

    /** Keep the chosen script, onset, syllables, voice and any existing
     * annotations. Only unambiguous occurrences may receive missing metadata. */
    private fun annotate(old: LyricLine, extra: LyricLine, offset: Long): LyricLine {
        if (!LyricAlignment.compatibleVoices(old, extra) ||
            LyricTextIdentity.sungKey(old.text) != LyricTextIdentity.sungKey(extra.text)) return old
        val translation = old.translation ?: extra.translation
        val reading = old.romanization ?: extra.romanization
        val agent = old.agent ?: extra.agent
        val addReadingNotes = old.romanizationSyllables.isEmpty() && reading != null && reading == extra.romanization &&
            extra.romanizationSyllables.isNotEmpty() && extra.romanizationSyllables.all { it.time + offset >= 0 }
        if (!addReadingNotes && translation == old.translation && reading == old.romanization && agent == old.agent) return old
        val notes = when {
            addReadingNotes -> extra.romanizationSyllables.shifted(offset)
            reading != null && old.romanization == null -> LyricReadings.aligned(old, reading, generated = false)
            else -> old.romanizationSyllables
        }
        return old.copy(translation = translation, romanization = reading, romanizationSyllables = notes, agent = agent)
    }

    fun supplement(
        primary: LyricSelection, secondary: LyricSelection, duration: Long,
        clock: LyricClock? = null, repair: Boolean = !primary.fullyTimed,
    ): LyricSelection {
        if (primary.match.confidence == LyricConfidence.Metadata || secondary.match.confidence == LyricConfidence.Metadata)
            return primary
        val clean = LyricRepair.clean(primary.document)
        val lines = clean.lines
        val other = LyricRepair.clean(secondary.document).lines
        val alignment = clock ?: LyricClock.between(lines, other) { lyricEvent(secondary.source, "exclude.$it") } ?: return primary
        val offset = alignment.offset
        val merged = lines.toMutableList()
        if (repair) {
            LyricSpans.bridge(lines, other, alignment.links, merged, offset, alignment.window)
            for (link in alignment.links) {
                val old = merged[link.primary]
                val tolerance = if (old.hasRenderableTiming) 120L else alignment.window
                if (abs(link.offset(lines, other) - offset) > tolerance) continue
                val words = LyricAlignment.borrowTiming(old, other[link.secondary], offset)
                if (words != old.syllables) merged[link.primary] = old.copy(syllables = words)
            }
            merged += additions(lines, other, alignment, protectTimed = primary.fullyTimed)
        }
        val changed = merged != lines
        if (secondary.quality.annotations > 0) {
            val marked = if (lines.any { it.background }) alignment.reversed().resolveParts(other, lines, -offset) else other
            val links = if (marked === other) alignment.links else LyricAlignment.exact(lines, marked, alignment.window, offset)
            for (link in links) {
                if (abs(link.offset(lines, marked) - offset) > alignment.window) continue
                merged[link.primary] = annotate(merged[link.primary], marked[link.secondary], offset)
            }
        }
        if (merged == lines) return primary
        val document = clean.copy(lines = if (changed)
            LyricTimelinePreparation.prepare(merged.sortedBy(LyricLine::time), duration) else merged)
        if (document == clean) return primary
        val quality = LyricQuality.evaluate(document, duration)
        if (changed) {
            val old = primary.quality
            val span = maxOf(quality.units, old.units)
            // Text may only grow in verified gaps. Translations alone cannot
            // justify a timing rewrite or a net loss of measured syllables.
            val gain = quality.measuredUnits > old.measuredUnits || quality.units > old.units && quality.lineCount > old.lineCount
            if (!gain || quality.measuredUnits < old.measuredUnits || quality.timeline + .01 < old.timeline ||
                quality.bodyScore(span) <= old.bodyScore(span) || quality.transcriptScore(span) <= old.transcriptScore(span)) {
                lyricEvent(secondary.source, "exclude.regression")
                return supplement(primary, secondary, duration, alignment, repair = false)
            }
        }
        return primary.copy(document = document, quality = quality, bodyFused = primary.bodyFused || changed,
            supplementalSources = (primary.supplementalSources + secondary.source) - primary.source)
    }

    private fun additions(
        lines: List<LyricLine>, other: List<LyricLine>, clock: LyricClock, protectTimed: Boolean,
    ): List<LyricLine> {
        val matches = clock.links
        val offset = clock.offset
        val result = mutableListOf<LyricLine>()
        val gaps = LyricGapEvidence(lines)
        // At a document edge require a distinct cue continuing the local
        // cadence and a pair of adjacent exact matches. No free-form intro,
        // repeated chorus, producer credit or arbitrary trailing line.
        fun edge(leading: Boolean) {
            if (matches.size < 3) return
            val step = if (leading) -1 else 1
            val end = if (leading) matches.first() else matches.last()
            val neighbor = if (leading) matches[1] else matches[matches.lastIndex - 1]
            if (end.primary != (if (leading) 0 else lines.lastIndex) ||
                end.secondary + step != (if (leading) 0 else other.lastIndex) ||
                end.primary - neighbor.primary != step || end.secondary - neighbor.secondary != step) return
            for (link in listOf(end, neighbor)) {
                if (LyricTextIdentity.sungKey(lines[link.primary].text) != LyricTextIdentity.sungKey(other[link.secondary].text) ||
                    abs(link.offset(lines, other) - offset) > clock.window) return
            }
            val item = other[end.secondary + step]
            val key = LyricTextIdentity.sungKey(item.text)
            val anchor = lines[end.primary]
            val at = item.time + offset
            val gap = abs(anchor.time - lines[neighbor.primary].time)
            if (item.isInterlude || !gaps.distinct(key) || !LyricAlignment.compatibleVoices(item, anchor) ||
                !gaps.continues((at - anchor.time) * step, gap) ||
                item.syllables.any { it.wordTimed && it.time + offset < 0 } ||
                !LyricAlignment.fitsGap(item, offset, anchor.takeUnless { leading }, anchor.takeIf { leading })) return
            result += item.copy(time = at, syllables = item.syllables.shifted(offset),
                romanizationSyllables = item.romanizationSyllables.shifted(offset))
        }
        if (protectTimed) {
            edge(leading = true)
            edge(leading = false)
        }
        for ((left, right) in matches.zipWithNext()) {
            if (right.primary != left.primary + 1 || right.secondary - left.secondary !in 2..3 ||
                abs(left.offset(lines, other) - right.offset(lines, other)) > clock.window) continue
            var previous = lines[left.primary]
            val following = lines[right.primary]
            val before = LyricTextIdentity.sungKey(previous.text)
            val after = LyricTextIdentity.sungKey(following.text)
            if (before != LyricTextIdentity.sungKey(other[left.secondary].text) ||
                after != LyricTextIdentity.sungKey(other[right.secondary].text)) continue
            for (index in left.secondary + 1 until right.secondary) {
                val item = other[index]
                val key = LyricTextIdentity.sungKey(item.text)
                val at = item.time + offset
                if (item.isInterlude || key.isEmpty() || item.syllables.any { it.wordTimed && it.time + offset < 0 }) continue
                if (!item.hasMeasuredTiming) {
                    // One stray LRC cue during an ordinary pause, or an echo
                    // already sung in the paragraph, is not a missing line.
                    if (item.duration == null || protectTimed) {
                        if (!gaps.distinct(key) || before.endsWith(key) || after.startsWith(key) ||
                            at - previous.time < 900 || following.time - at < 900) continue
                        if (protectTimed && (!gaps.hasRoom(lines[left.primary], following) ||
                            right.secondary != left.secondary + 2 || item.syllables.isNotEmpty())) continue
                    }
                }
                if (!LyricAlignment.fitsGap(item, offset, previous, following)) {
                    // Plain LRC has no cue ends. Accept one independent cue
                    // bracketed by two matching occurrences on the same part.
                    if (previous.duration != null || previous.syllables.isNotEmpty() ||
                        item.duration != null || item.syllables.isNotEmpty() ||
                        right.secondary != left.secondary + 2 ||
                        !LyricAlignment.compatibleVoices(previous, item) ||
                        !LyricAlignment.compatibleVoices(following, item)) continue
                }
                previous = item.copy(time = at, syllables = item.syllables.shifted(offset),
                    romanizationSyllables = item.romanizationSyllables.shifted(offset))
                result += previous
            }
        }
        return result
    }
}
