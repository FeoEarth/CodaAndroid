// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlin.math.abs

/**
 * Match spoken content in normalized coordinates, but slice only at grapheme boundaries in
 * the untouched display text. A provider's note is indivisible, including across line breaks.
 */
internal object LyricSpans {
    private val clusters = Regex("\\X")
    private data class Note(val start: Int, val end: Int, val word: LyricSyllable)

    private fun notes(words: List<LyricSyllable>, key: String): List<Note>? {
        val result = ArrayList<Note>(words.size)
        var at = 0
        for (word in words) {
            val part = LyricTextIdentity.sungKey(word.text)
            if (part.isEmpty()) continue
            if (!key.startsWith(part, at)) return null
            result += Note(at, at + part.length, word)
            at += part.length
        }
        return result.takeIf { at == key.length }
    }

    private fun project(raw: String, donor: List<Note>, start: Int, end: Int, offset: Long): List<LyricSyllable>? {
        val first = donor.binarySearchBy(start) { it.start }
        if (first < 0) return null
        val last = donor.binarySearchBy(end) { it.end }
        if (last < first) return null
        val cuts = IntArray(end - start + 1) { -1 }
        var pos = 0
        for (match in clusters.findAll(raw)) {
            val length = LyricTextIdentity.sungKey(match.value).length
            if (length > 0) {
                if (pos >= cuts.size) return null
                cuts[pos] = match.range.first
                pos += length
            }
        }
        if (pos != end - start) return null
        cuts[0] = 0
        cuts[pos] = raw.length
        val result = ArrayList<LyricSyllable>(last - first + 1)
        for (i in first..last) {
            val note = donor[i]
            val word = note.word
            if (!word.measured || word.time + offset < 0 || word.duration <= 0) return null
            val from = cuts[note.start - start]
            val to = cuts[note.end - start]
            if (from < 0 || to <= from) return null
            result += word.copy(time = word.time + offset, text = raw.substring(from, to),
                timing = LyricTimingOrigin.AlignedSource, authoredOnset = false)
        }
        return result
    }

    fun borrow(owner: LyricLine, donor: LyricLine, offset: Long): List<LyricSyllable> {
        val existing = owner.syllables
        if (!LyricAlignment.compatibleVoices(owner, donor)) return existing
        if (owner.isInterlude || donor.isPhraseEnvelope || donor.syllables.isEmpty() || owner.hasMeasuredTiming) return existing
        val key = LyricTextIdentity.sungKey(owner.text)
        if (key.isEmpty() || key != LyricTextIdentity.sungKey(donor.text)) return existing
        val external = notes(donor.syllables, key) ?: return existing
        if (existing.isEmpty() || owner.isPhraseEnvelope) {
            return project(owner.text, external, 0, key.length, offset) ?: existing
        }
        val local = notes(existing, key) ?: return existing
        var evidence = false
        var anchored = false
        for (note in local) {
            if (!note.word.measured) continue
            anchored = true
            val match = external.binarySearchBy(note.start) { it.start }
            if (match < 0 || !external[match].word.measured) continue
            if (abs(external[match].word.time + offset - note.word.time) > 260) return existing
            evidence = true
        }
        if (anchored && !evidence) return existing
        // A close match at the ends of a phrase cannot justify inserting a
        // displaced note across a measured neighbour. Compare onsets only,
        // since consecutive syllables may sustain across each other.
        val nextOnset = LongArray(existing.size)
        var next = Long.MAX_VALUE
        for (i in existing.indices.reversed()) {
            nextOnset[i] = next
            val word = existing[i]
            if (word.measured && word.spokenUnits > 0) next = word.time
        }
        var previous = 0L
        var cursor = 0
        val result = ArrayList<LyricSyllable>(existing.size)
        for ((index, word) in existing.withIndex()) {
            val width = LyricTextIdentity.sungKey(word.text).length
            val start = cursor
            cursor += width
            if (width == 0 || word.measured) {
                if (word.measured && word.spokenUnits > 0) previous = word.time
                result += word
                continue
            }
            val replacement = project(word.text, external, start, cursor, offset)
            if (replacement == null) {
                result += word
                continue
            }
            val first = replacement.first()
            val end = first.time + first.duration
            if (word.authoredOnset && (abs(first.time - word.time) > 120 || end <= word.time)) {
                result += word
                continue
            }
            val startTime = if (word.authoredOnset) word.time else first.time
            val limit = nextOnset[index]
            if (startTime !in previous..limit || (1 until replacement.size).any {
                    replacement[it].time !in startTime..limit
                }) {
                result += word
                continue
            }
            previous = if (replacement.size == 1) startTime else replacement.last().time
            result += if (word.authoredOnset) first.copy(time = word.time, duration = end - word.time, authoredOnset = true) else first
            for (i in 1 until replacement.size) result += replacement[i]
        }
        return result
    }

    private fun samePart(lines: List<LyricLine>, first: Int, last: Int): Boolean {
        for (index in first + 1..last) {
            val row = lines[index]
            if (row.background != lines[first].background || row.agent != lines[first].agent ||
                row.time - lines[index - 1].time !in 1..12_000) return false
        }
        return true
    }

    /** Check the actual transcript too. A fully timed excerpt can score very
     * highly on its own without covering the whole recording. */
    fun covers(owner: List<LyricLine>, donor: List<LyricLine>, offset: Long = 0): Boolean {
        val a = LyricAlignment.keys(owner).joinToString("")
        val b = LyricAlignment.keys(donor).joinToString("")
        if (a.isEmpty() || b.length < a.length) return false
        if (a == b) return true
        if (a.length != b.length) {
            // Allow additions between phrases only if all earlier occurrences
            // survive at the same time, including repeated choruses.
            var covered = 0
            phrases(owner, donor, offset, 350) { run, _ -> covered += run.count() }
            return covered == owner.count { !it.isInterlude }
        }
        var differences = 0
        for (i in a.indices) if (a[i] != b[i] && ++differences > a.length / 100) return false
        return true
    }

    /** Monotone, bounded phrase joins. Stop at the shortest complete match so that a
     * repeated refrain cannot be folded into the preceding occurrence. */
    fun phrases(
        own: List<LyricLine>, other: List<LyricLine>, offset: Long, window: Long,
        block: (IntRange, IntRange) -> Unit,
    ) {
        val a = LyricAlignment.keys(own)
        val b = LyricAlignment.keys(other)
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            val delta = own[i].time - other[j].time - offset
            if (a[i].isEmpty() || delta < -window) { i++; continue }
            if (b[j].isEmpty() || delta > window) { j++; continue }
            var x = i
            var y = j
            var left = a[i]
            var right = b[j]
            while (left != right) {
                if (left.length < right.length && right.startsWith(left) && x - i < 3 &&
                    x + 1 < a.size && a[x + 1].isNotEmpty()) left += a[++x]
                else if (right.length < left.length && left.startsWith(right) && y - j < 3 &&
                    y + 1 < b.size && b[y + 1].isNotEmpty()) right += b[++y]
                else break
            }
            if (left == right && left.length >= 2 && LyricAlignment.compatibleVoices(own[i], other[j]) &&
                samePart(own, i, x) && samePart(other, j, y)) {
                block(i..x, j..y)
                i = x + 1
                j = y + 1
            } else if (delta < 0) i++ else j++
        }
    }

    /** A timing file can skip a whole verse while splitting every remaining
     * sentence differently from the LRC. Keep the author's note boundaries
     * and add only rows that fit real pauses between identified phrases. */
    fun missingRows(timed: List<LyricLine>, base: List<LyricLine>): List<LyricLine> {
        val missing = mutableListOf<LyricLine>()
        val gaps = LyricGapEvidence.forComplete(timed)
        var a = 0
        var b = 0
        var anchors = 0
        fun gap(end: Int) {
            if (end <= b) return
            val previous = timed.getOrNull(a - 1)
            val next = timed.getOrNull(a)
            for (i in b until end) if (LyricAlignment.fitsGap(base[i], 0, previous, next) &&
                gaps?.accepts(base[i], previous, next) != false) missing += base[i]
        }
        phrases(timed, base, 0, 350) { x, y ->
            if (x.first == a) gap(y.first)
            a = x.last + 1
            b = y.last + 1
            anchors++
        }
        if (anchors < 2) return emptyList()
        if (a == timed.size) gap(base.size)
        return missing
    }

    /** Try only the unpaired, bounded runs between the same two occurrences. */
    fun bridge(
        owner: List<LyricLine>, donor: List<LyricLine>, links: List<LyricAlignment.Link>,
        merged: MutableList<LyricLine>, offset: Long, tolerance: Long,
    ) {
        var a = 0
        var b = 0
        for (index in 0..links.size) {
            val next = links.getOrNull(index)
            val aEnd = next?.primary ?: owner.size
            val bEnd = next?.secondary ?: donor.size
            if (aEnd > a && bEnd > b && (aEnd - a > 1 || bEnd - b > 1)) {
                val left = owner.subList(a, aEnd)
                val right = donor.subList(b, bEnd)
                phrases(left, right, offset, tolerance) { x, y ->
                    if (x.first != x.last || y.first != y.last) {
                        bridgeRun(left.subList(x.first, x.last + 1), right.subList(y.first, y.last + 1),
                            merged, a + x.first, offset, tolerance)
                    }
                }
            }
            a = aEnd + 1
            b = bEnd + 1
        }
    }

    private fun bridgeRun(
        own: List<LyricLine>, other: List<LyricLine>, merged: MutableList<LyricLine>,
        first: Int, offset: Long, tolerance: Long,
    ) {
        if (own.all { it.hasMeasuredTiming } || other.none { it.hasRenderableTiming } || abs(own.first().time - other.first().time - offset) > tolerance) return
        for (run in listOf(own, other)) {
            if (run.any { it.isInterlude || it.background != run.first().background || it.agent != run.first().agent } ||
                run.zipWithNext().any { (x, y) -> y.time - x.time !in 1..12_000 }) return
        }
        val keys = LyricAlignment.keys(own)
        val key = keys.joinToString("")
        if (key.length < 3 || keys.any { it.isEmpty() } || key != LyricAlignment.keys(other).joinToString("")) return
        val words = notes(other.flatMap { it.syllables }, key) ?: return
        var at = 0
        for ((i, line) in own.withIndex()) {
            val start = at
            at += keys[i].length
            if (line.hasMeasuredTiming) continue
            val parts = project(line.text, words, start, at, offset) ?: continue
            if (abs(parts.first().time - line.time) > tolerance) continue
            merged[first + i] = line.copy(syllables = if (line.syllables.isEmpty()) parts
                else borrow(line, line.copy(syllables = parts), 0))
        }
    }
}

/** Extra plain cues need space in the local cadence and independent text.
 * The same checks apply to two formats in one reply and to different providers. */
internal class LyricGapEvidence(private val rows: List<LyricLine>) {
    companion object {
        fun forComplete(rows: List<LyricLine>) = if (rows.size >= 3 && rows.all { it.isInterlude || it.hasMeasuredTiming })
            LyricGapEvidence(rows) else null
    }

    private val keys by lazy(LazyThreadSafetyMode.NONE) { LyricAlignment.keys(rows).toHashSet() }
    private val cadence by lazy(LazyThreadSafetyMode.NONE) {
        val gaps = rows.zipWithNext { a, b -> b.time - a.time }.filter { it > 0 }.sorted()
        gaps.getOrNull((gaps.size - 1) / 2) ?: Long.MAX_VALUE
    }

    fun distinct(key: String) = key.length >= 2 && key !in keys
    fun continues(delta: Long, interval: Long) = delta in maxOf(900L, interval / 2)..(interval * 3 / 2)
    fun hasRoom(left: LyricLine, right: LyricLine) = right.time - left.time >= cadence * 1.6

    fun accepts(line: LyricLine, left: LyricLine?, right: LyricLine?): Boolean {
        if (line.isInterlude || line.hasRenderableTiming) return true
        val key = LyricTextIdentity.sungKey(line.text)
        if (!distinct(key)) return false
        return when {
            left == null -> continues(rows.first().time - line.time, rows[1].time - rows.first().time)
            right == null -> continues(line.time - left.time, left.time - rows[rows.lastIndex - 1].time)
            else -> hasRoom(left, right) && line.time - left.time >= 900 && right.time - line.time >= 900 &&
                !LyricTextIdentity.sungKey(left.text).endsWith(key) && !LyricTextIdentity.sungKey(right.text).startsWith(key)
        }
    }
}
