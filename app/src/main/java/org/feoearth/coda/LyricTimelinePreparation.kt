// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.abs

private const val MaximumTime = 86_400_000L

internal val LyricLine.isInterlude: Boolean get() = isInterludeText(text)

internal fun isInterludeText(text: String): Boolean {
    var count = 0
    var allEllipsis = true
    for (i in text.indices) {
        val c = text[i]
        if (c.isWhitespace()) continue
        if (c != '.' && c != '…' && c != '．' && c != '。') return false
        if (c != '…') allEllipsis = false
        count++
    }
    return count >= 3 || (allEllipsis && count in 1..2)
}

internal object LyricTimelinePreparation {
    fun prepare(input: List<LyricLine>, duration: Long = 0): List<LyricLine> {
        val lastValid = if (duration > 0) minOf(MaximumTime, duration.coerceAtMost(MaximumTime) + 10_000) else MaximumTime
        val cleaned = input.asSequence().filter { it.time in 0..lastValid && it.text.isNotBlank() }
            .take(4_000).map { repair(it, lastValid) }.sortedBy(LyricLine::time).toList()
        val unique = if ((1 until cleaned.size).none { cleaned[it].time == cleaned[it - 1].time }) cleaned
        else cleaned.groupBy(LyricLine::time).values.flatMap { group ->
            if (group.size == 1) return@flatMap group
            // Two voices can start together and sing the same text with distinct timing.
            group.groupBy { it.copy(translation = null, romanization = null, romanizationSyllables = emptyList()) }.values.map { duplicates ->
                val best = duplicates.first()
                val reading = duplicates.firstNotNullOfOrNull { it.romanization?.takeIf(String::isNotBlank) }
                best.copy(
                    translation = duplicates.firstNotNullOfOrNull { it.translation?.takeIf(String::isNotBlank) },
                    romanization = reading,
                    romanizationSyllables = duplicates.firstOrNull {
                        it.romanization == reading && it.romanizationSyllables.isNotEmpty()
                    }?.romanizationSyllables.orEmpty(),
                )
            }
        }
        if (unique.none { it.isInterlude }) return unique
        return unique.mapIndexed { index, line ->
            if (!line.isInterlude) return@mapIndexed line
            val next = (index + 1 until unique.size).firstOrNull { unique[it].time > line.time }
                ?.let { unique[it].time } ?: duration.takeIf { it > line.time }
            val gap = next?.minus(line.time)
            val authored = line.duration?.takeIf { it >= 350 && (gap == null || it <= gap + 250) }
            val length = (authored ?: gap)?.takeIf { it >= 350 && it <= 120_000 }
            line.copy(duration = length, syllables = if (length == null) emptyList()
                else listOf(LyricSyllable(line.time, length, line.text, LyricTimingOrigin.Interlude)))
        }
    }

    private fun repair(line: LyricLine, lastValid: Long): LyricLine {
        val authoredEnd = line.duration?.takeIf { it in 1..120_000 }
            ?.let { line.time + it }?.takeIf { it <= lastValid }
        val basic = line.copy(duration = authoredEnd?.minus(line.time), syllables = emptyList(),
            romanizationSyllables = LyricRepair.readingNotes(line, lastValid))
        if (line.isInterlude || line.syllables.isEmpty()) return basic
        // A missing interval is local. Missing display text makes the mapping
        // ambiguous for all following graphemes.
        if (line.syllables.joinToString("") { it.text }.trim() != line.text.trim()) return basic

        val words = line.syllables
        val n = words.size
        val envelope = authoredEnd?.let { end ->
            val slack = ((end - line.time) / 4).coerceIn(120, 900)
            (line.time - slack)..(end + slack)
        }
        val knownFlags = BooleanArray(n)
        var positiveCount = 0
        var inEnvelopeCount = 0
        var hasDuplicateStart = false
        val startCounts = HashMap<Long, Int>(n * 2)
        for (i in 0 until n) {
            val word = words[i]
            val units = word.spokenUnits
            val within = word.time in 0..lastValid
            val isKnown = word.wordTimed && within &&
                (word.duration in 1..minOf(120_000L, lastValid - word.time) || units == 0 && word.duration == 0L)
            knownFlags[i] = isKnown
            if (units > 0) {
                val prevCount = startCounts[word.time] ?: 0
                if (prevCount >= 1) hasDuplicateStart = true
                startCounts[word.time] = prevCount + 1
                if (isKnown) {
                    positiveCount++
                    if (envelope != null && word.time in envelope) inEnvelopeCount++
                }
            }
        }
        val envelopeConfirmed = envelope != null && inEnvelopeCount * 2 > positiveCount
        val checked = ArrayList<LyricSyllable>(n)
        for (index in 0 until n) {
            val word = words[index]
            val previous = if (index > 0 && knownFlags[index - 1]) words[index - 1] else null
            val following = if (index + 1 < n && knownFlags[index + 1]) words[index + 1] else null
            val outside = envelopeConfirmed && word.time !in requireNotNull(envelope)
            val displaced = previous != null && following != null && previous.time <= following.time &&
                (word.time + word.duration.coerceAtLeast(0) < previous.time ||
                    word.time > following.time + following.duration && word.time >= previous.time + previous.duration)
            val invalidEnd = envelopeConfirmed && word.duration > 0 &&
                word.duration > requireNotNull(envelope).last - word.time && following != null &&
                following.time in envelope && word.time <= following.time
            if (knownFlags[index] && !outside && !displaced && !invalidEnd) {
                checked.add(word)
            } else {
                val within = word.time in 0..lastValid
                val uniqueStart = !hasDuplicateStart || (startCounts[word.time] ?: 0) <= 1
                checked.add(word.copy(
                    timing = LyricTimingOrigin.Unresolved,
                    authoredOnset = word.authoredOnset && within && !outside && !displaced && uniqueStart,
                ))
            }
        }

        recoverIntervals(checked, line.time, authoredEnd)
        val voiced = checked.filter { it.wordTimed && it.spokenUnits > 0 }
        val first = voiced.minOfOrNull(LyricSyllable::time) ?: return basic.copy(syllables = checked)
        val end = voiced.maxOf { it.time + it.duration }
        val start = when {
            first < line.time && voiced.size > 1 && (authoredEnd == null || voiced.count { it.time < line.time } * 2 >= voiced.size) -> first
            first > line.time && authoredEnd != null && first > authoredEnd && voiced.size > 1 -> first
            else -> line.time
        }
        if (end <= start) return basic.copy(syllables = checked.map { it.copy(timing = LyricTimingOrigin.Unresolved) })
        val last = maxOf(authoredEnd ?: end, end)
        val phrases = buildList<LyricSyllable> {
            for (word in checked) {
                val previous = lastOrNull()
                if (word.wordTimed && word.duration > 0 && previous?.timing == word.timing &&
                    previous.time == word.time && previous.duration == word.duration) {
                    this[lastIndex] = previous.copy(text = previous.text + word.text)
                } else add(word)
            }
        }
        return basic.copy(time = start, duration = last - start, syllables = phrases)
    }

    private fun recoverIntervals(words: MutableList<LyricSyllable>, start: Long, end: Long?) {
        val adjacent = words.filter { it.spokenUnits > 0 }.zipWithNext().filter { (left, right) ->
            left.wordTimed && right.wordTimed && left.timing != LyricTimingOrigin.Inferred && right.timing != LyricTimingOrigin.Inferred
        }
        val continuous = adjacent.size >= 3 &&
            adjacent.count { (left, right) -> abs(left.time + left.duration - right.time) <= 2 } * 5 >= adjacent.size * 4
        var index = 0
        while (index < words.size) {
            val word = words[index]
            if (word.wordTimed || word.spokenUnits == 0) {
                index++
                continue
            }
            var stop = index + 1
            while (stop < words.size && (!words[stop].wordTimed || words[stop].spokenUnits == 0)) stop++
            val before = words.subList(0, index).lastOrNull { it.wordTimed && it.spokenUnits > 0 }
            val after = words.getOrNull(stop)
            val interval = words.subList(index, stop)
            val measured = listOfNotNull(before, after).filter { it.measured }
            val units = interval.sumOf(LyricSyllable::spokenUnits)
            if (measured.isNotEmpty() && units > 0) {
                val leftBound = before?.let { it.time + it.duration } ?: start
                val voiced = interval.filter { it.spokenUnits > 0 }
                val knownStarts = voiced.map(LyricSyllable::time)
                val first = knownStarts.first()
                val hasFirstOnset = voiced.first().authoredOnset
                // Overlap is legal. Never move an authored onset to the end of
                // the previous note, or recover a note beyond the next onset.
                val left = if (hasFirstOnset) first else leftBound
                val right = after?.time ?: end
                if (right != null && right > left && left >= (before?.time ?: start) && (before != null || end != null)) {
                    val pace = measured.sortedBy { it.duration.toDouble() / it.spokenUnits }
                        .let { values -> values[values.size / 2] }.let { it.duration.toDouble() / it.spokenUnits }
                    val available = right - left
                    val typical = pace * units
                    val individualAnchors = voiced.all(LyricSyllable::authoredOnset) && knownStarts.all { it in left until right } &&
                        knownStarts.zipWithNext().all { (a, b) -> a < b }
                    // Some providers delimit every sung note with the next
                    // onset. If that pattern is established and the missing
                    // note has its own matching onset, the following onset
                    // also bounds a sustained note, regardless of its length.
                    val explicitBoundary = continuous && voiced.size == 1 && before != null && after != null &&
                        voiced.single().duration == 0L && hasFirstOnset && abs(first - leftBound) <= 2 && first >= 0 &&
                        end != null && right <= end
                    val bounded = individualAnchors || measured.size == 2 ||
                        (before != null && end != null || after != null && end != null) && hasFirstOnset
                    val consistent = bounded && (voiced.size == 1 || individualAnchors) && available >= voiced.size &&
                        (explicitBoundary || available.toDouble() in (typical * .33)..(typical * 2.4))
                    if (consistent) {
                        var singer = 0
                        for (position in index until stop) {
                            val entry = words[position]
                            if (entry.wordTimed || entry.spokenUnits == 0) continue
                            val at = if (individualAnchors) knownStarts[singer] else left
                            val next = knownStarts.getOrNull(singer + 1) ?: right
                            singer++
                            if (next > at) words[position] = entry.copy(time = at, duration = next - at,
                                timing = LyricTimingOrigin.Inferred, authoredOnset = entry.authoredOnset && at == entry.time)
                        }
                    }
                }
            }
            index = stop
        }
    }
}

internal object LyricAlignment {
    data class Link(val primary: Int, val secondary: Int) {
        fun offset(primary: List<LyricLine>, secondary: List<LyricLine>) =
            primary[this.primary].time - secondary[this.secondary].time
    }

    /** Binary search followed by a narrow local scan, including simultaneous lines. */
    fun nearby(lines: List<LyricLine>, time: Long, tolerance: Long): IntRange {
        var low = 0
        var high = lines.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (lines[mid].time < time - tolerance) low = mid + 1 else high = mid
        }
        val start = low
        while (low < lines.size && lines[low].time <= time + tolerance) low++
        return start until low
    }

    fun keys(lines: List<LyricLine>) = lines.map { LyricTextIdentity.sungKey(it.text) }

    fun exact(
        primary: List<LyricLine>, secondary: List<LyricLine>, window: Long,
        offset: Long = 0, minKeyLength: Int = 1,
    ): List<Link> {
        val a = keys(primary)
        val b = keys(secondary)
        var next = 0
        return buildList {
            for (i in primary.indices) {
                val key = a[i]
                if (key.length < minKeyLength) continue
                val j = nearest(secondary, primary[i].time - offset, window) {
                    b[it] == key && compatibleVoices(primary[i], secondary[it])
                } ?: continue
                if (j < next || nearest(primary, secondary[j].time + offset, window) {
                    a[it] == key && compatibleVoices(primary[it], secondary[j])
                } != i) continue
                add(Link(i, j))
                next = j + 1
            }
        }
    }

    fun compatibleVoices(a: LyricLine, b: LyricLine) =
        a.background == b.background && (a.agent == null || b.agent == null || a.agent.id == b.agent.id)

    private inline fun nearest(lines: List<LyricLine>, time: Long, window: Long, accept: (Int) -> Boolean): Int? {
        var best: Int? = null
        var distance = Long.MAX_VALUE
        for (i in nearby(lines, time, window)) {
            if (!accept(i)) continue
            val delta = abs(lines[i].time - time)
            if (delta < distance) {
                distance = delta
                best = i
            } else if (delta == distance) best = null
        }
        return best
    }

    /** Only a single unmatched row on each side of two exact anchors can be a text variant. */
    fun includingVariants(
        primary: List<LyricLine>, secondary: List<LyricLine>, anchors: List<Link>, tolerance: Long,
    ): List<Link> = buildList {
        for ((left, right) in anchors.zipWithNext()) {
            add(left)
            if (right.primary != left.primary + 2 || right.secondary != left.secondary + 2) continue
            val candidate = Link(left.primary + 1, left.secondary + 1)
            val expected = (left.offset(primary, secondary) + right.offset(primary, secondary)) / 2
            if (abs(candidate.offset(primary, secondary) - expected) <= tolerance &&
                compatibleVoices(primary[candidate.primary], secondary[candidate.secondary]) &&
                minorVariant(LyricTextIdentity.sungKey(primary[candidate.primary].text),
                    LyricTextIdentity.sungKey(secondary[candidate.secondary].text))) add(candidate)
        }
        anchors.lastOrNull()?.let(::add)
    }

    private fun minorVariant(a: String, b: String): Boolean {
        val shorter = minOf(a.length, b.length)
        if (shorter < 6) return false
        val allowed = if (shorter >= 10) 2 else 1
        if (abs(a.length - b.length) > allowed) return false
        val prefix = a.commonPrefixWith(b).length
        val suffix = a.substring(prefix).commonSuffixWith(b.substring(prefix)).length
        return maxOf(a.length, b.length) - prefix - suffix <= allowed
    }

    private fun sungEnd(line: LyricLine): Long? {
        val words = line.syllables.takeIf { line.hasPlayableWordTiming }
        return words?.filter { it.spokenUnits > 0 }?.maxOfOrNull { it.time + it.duration }
            ?: line.duration?.takeIf { it > 0 }?.let { line.time + it }
    }

    /** Only an independently identified part can share an occupied interval with the lead. */
    fun fitsGap(line: LyricLine, offset: Long, previous: LyricLine?, following: LyricLine?): Boolean {
        val time = line.time + offset
        if (time < 0) return false
        if (previous != null) {
            val end = sungEnd(previous) ?: return false
            if (time <= previous.time || time < end) {
                if (time < previous.time - 120 || previous.background || line.isInterlude) return false
                val otherSinger = line.agent != null && previous.agent != null &&
                    line.agent.id != previous.agent.id && !line.agent.group && !previous.agent.group
                if (!line.background && !otherSinger) return false
                // An inline echo may already be part of the timed lead.
                val key = LyricTextIdentity.sungKey(line.text)
                if (key.isEmpty()) return false
                if (line.background && previous.text.lastOrNull() in listOf(')', '）') &&
                    LyricTextIdentity.sungKey(previous.text).endsWith(key)) return false
                return following == null || time < following.time
            }
        }
        if (following != null && time >= following.time) return false
        val end = sungEnd(line)
        if (end != null) return following == null || end + offset <= following.time
        val key = LyricTextIdentity.sungKey(line.text)
        return listOfNotNull(previous, following).none { neighbor ->
            if (abs(neighbor.time - time) >= 900) return@none false
            val other = LyricTextIdentity.sungKey(neighbor.text)
            key.isNotEmpty() && (key == other || minorVariant(key, other))
        }
    }

    fun borrowTiming(owner: LyricLine, donor: LyricLine, offset: Long) =
        LyricSpans.borrow(owner, donor, offset)

    fun mergeProviderRows(base: List<LyricLine>, timed: List<LyricLine>, duration: Long): List<LyricLine> {
        if (base.isEmpty()) return timed
        if (timed.isEmpty()) return base
        if (base.any { it.hasMeasuredTiming } && timed.any { !it.hasMeasuredTiming && !it.isInterlude } &&
            base.all { it.isInterlude || it.hasMeasuredTiming } && LyricSpans.covers(timed, base)) {
            // A complete alternate format from the same response owns its
            // intervals too. Do not project a partial format onto its notes.
            val full = LyricDocument(base)
            if (LyricQuality.evaluate(full, duration).fullyMeasured && LyricFusion.agrees(LyricDocument(timed), full)) {
                return base
            }
        }
        val anchors = exact(timed, base, 4_000)
        if (anchors.isEmpty() || anchors.size * 2 < minOf(base.size, timed.size)) {
            val timedQuality = LyricQuality.evaluate(LyricDocument(timed), duration)
            val baseQuality = LyricQuality.evaluate(LyricDocument(base), duration)
            val bridged = timed.toMutableList()
            LyricSpans.bridge(timed, base, anchors, bridged, 0, 350)
            val extra = LyricSpans.missingRows(timed, base)
            if (extra.isNotEmpty()) return (bridged + extra).sortedBy(LyricLine::time)
            if (bridged != timed) return bridged
            return if (timedQuality.score >= baseQuality.score) timed else base
        }
        val matches = includingVariants(timed, base, anchors, 900)
        val merged = timed.toMutableList()
        LyricSpans.bridge(timed, base, matches, merged, 0, 350)
        for (link in matches) {
            val line = timed[link.primary]
            val alternate = base[link.secondary]
            if ((!line.hasPlayableWordTiming || line.syllables.any { it.timing == LyricTimingOrigin.Inferred }) &&
                alternate.syllables.isNotEmpty() &&
                abs(link.offset(timed, base)) <= 350) {
                // Both provider formats already use the same recording's media clock.
                val words = borrowTiming(line, alternate, 0)
                merged[link.primary] = line.copy(syllables = words)
            }
        }
        val gaps = if (matches.size < base.size) LyricGapEvidence.forComplete(timed) else null
        fun allowed(row: LyricLine, left: LyricLine?, right: LyricLine?) =
            fitsGap(row, 0, left, right) && gaps?.accepts(row, left, right) != false
        val first = matches.first()
        if (first.primary == 0 && abs(first.offset(timed, base)) <= 900) {
            merged += base.take(first.secondary).filter { allowed(it, null, timed.first()) }
        }
        for ((left, right) in matches.zipWithNext()) {
            if (right.primary != left.primary + 1 || abs(left.offset(timed, base) - right.offset(timed, base)) > 900) continue
            merged += base.subList(left.secondary + 1, right.secondary).filter {
                allowed(it, timed[left.primary], timed[right.primary])
            }
        }
        val last = matches.last()
        if (last.primary == timed.lastIndex && abs(last.offset(timed, base)) <= 900) {
            merged += base.drop(last.secondary + 1).filter { allowed(it, timed.last(), null) }
        }
        return merged.sortedBy(LyricLine::time)
    }

    /** Explicit parts can be reordered or missing in a translation. Positional
     * matching is safe only for a complete set of unlabelled simultaneous rows. */
    fun annotationRows(primary: List<LyricLine>, secondary: List<LyricLine>, tolerance: Long): Map<Int, LyricLine> {
        if (primary.isEmpty() || secondary.isEmpty()) return emptyMap()
        val result = mutableMapOf<Int, LyricLine>()
        for ((time, group) in secondary.groupBy(LyricLine::time)) {
            val slots = nearby(primary, time, 0)
            val byPosition = group.size > 1 && slots.count() == group.size &&
                group.none { it.agent != null || it.background }
            for ((i, line) in group.withIndex()) {
                if (line.isInterlude || line.text.isBlank() || line.text == "//") continue
                if (!byPosition && group.size > 1 && line.agent == null && !line.background) continue
                val index = if (byPosition) slots.first + i else nearest(primary, time, tolerance) {
                    val target = primary[it]
                    (line.agent == null || line.agent.id == target.agent?.id) && (!line.background || target.background)
                } ?: continue
                val target = primary[index]
                if (target.isInterlude || line.text.trim() == target.text.trim()) continue
                val old = result[index]
                if (old == null || abs(time - target.time) < abs(old.time - target.time)) result[index] = line
            }
        }
        return result
    }

    fun annotations(
        primary: List<LyricLine>, original: List<LyricLine>, secondary: List<LyricLine>, tolerance: Long,
        requireSameText: Boolean = false,
    ): Map<Int, String> {
        if (primary.isEmpty() || secondary.isEmpty()) return emptyMap()
        fun direct(rows: List<LyricLine>, annotations: List<LyricLine>, window: Long) =
            annotationRows(rows, annotations, window).mapValues { it.value.text }
        if (original.isEmpty()) return direct(primary, secondary, tolerance)
        val values = direct(original, secondary, tolerance)
        val anchors = exact(primary, original, 4_000)
        val links = if (requireSameText) anchors else includingVariants(primary, original, anchors, 900)
        val canonical = links.mapNotNull { link -> values[link.secondary]?.let { link.primary to it } }.toMap()
        // Some providers supply annotations at the authored onset even when
        // the corresponding line is absent from their independently edited LRC.
        val unreferenced = secondary.filter { nearby(original, it.time, tolerance).isEmpty() }
        return direct(primary, unreferenced, minOf(tolerance, 180)) + canonical
    }
}
