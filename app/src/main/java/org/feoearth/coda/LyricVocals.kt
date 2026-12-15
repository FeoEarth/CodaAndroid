// SPDX-License-Identifier: GPL-3.0-only
// Adapted from Coda 0.1.5 LyricDuetParser and LyricModels. See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import kotlin.math.abs
import org.feoearth.coda.LyricLabels.Kind

/** Ordinary LRC frequently carries the singers while the matching YRC carries only notes. */
internal class LyricVocals(
    original: List<LyricLine>, timed: List<LyricLine>, private val track: Track? = null,
) {
    private val agents = mutableMapOf<String, LyricAgent>()
    val basic: List<LyricLine>
    val detailed: List<LyricLine>

    init {
        val plain = LyricLabels.scan(original, track)
        val words = LyricLabels.scan(timed, track)
        val performers = buildSet {
            track?.artists?.forEach { add(LyricTextIdentity.key(it.name)) }
            track?.artist?.split('/', '、', '&', ',', '，')?.forEach { add(LyricTextIdentity.key(it)) }
        }
        // Never count the LRC and its word-timed copy as two separate appearances.
        val labels = cast(plain, performers).ifEmpty { cast(words, performers) }
        var count = 0
        for (role in labels) agents.getOrPut(role.id) {
            val group = role.kind == Kind.Group
            LyricAgent(role.id, role.name, group, !group && count++ % 2 == 1)
        }
        basic = assign(original, plain, emptyList())
        detailed = assign(timed, words, basic)
    }

    private fun cast(labels: List<LyricLabels.Label?>, performers: Set<String>): List<LyricLabels.Label> {
        val candidates = labels.filterNotNull().filter { it.kind in vocalKinds }
        val counts = candidates.groupingBy { it.id }.eachCount()
        val group = candidates.any { it.kind == Kind.Group }
        val supported = candidates.filter { role ->
            role.kind != Kind.Name || role.bracketed || role.id in performers ||
                role.id.length >= 2 && (group || counts.getValue(role.id) > 1)
        }
        val people = supported.filter { it.kind != Kind.Group }.map { it.id }.distinct()
        return if (people.size >= 2 || people.size == 1 && group) supported else emptyList()
    }

    fun apply(rows: List<LyricLine>) = assign(rows, LyricLabels.scan(rows, track), basic)

    fun annotations(rows: List<LyricLine>) = assign(rows, LyricLabels.scan(rows, track), emptyList(), annotation = true)

    private fun assign(
        rows: List<LyricLine>, labels: List<LyricLabels.Label?>, source: List<LyricLine>, annotation: Boolean = false,
    ): List<LyricLine> {
        if (rows.isEmpty()) return rows
        val matchSource = source.isNotEmpty() && (agents.isNotEmpty() || source.any { it.background })
        val used = BooleanArray(source.size)
        var active: LyricAgent? = null
        var nextIsBacking = false
        return buildList<LyricLine> {
            for ((index, line) in rows.withIndex()) {
                val label = labels[index]
                val previous = lastOrNull()
                val gap = previous?.let { line.time - (it.time + (it.duration ?: 0L)) } ?: 0L
                if (label?.kind in boundaries || line.isInterlude || gap >= 5000) {
                    active = null
                    nextIsBacking = false
                }
                if (label?.kind == Kind.Credit) continue
                if (label?.kind == Kind.Interlude) {
                    if (!annotation) add(LyricLine(line.time, "… … …", duration = line.duration))
                    continue
                }
                val role = label?.takeIf { it.kind == Kind.Backing || it.kind == Kind.Section || it.id in agents }
                if (role != null && role.body.isEmpty()) {
                    if (role.kind == Kind.Section) continue
                    val next = rows.getOrNull(index + 1)
                    if (next != null && next.time - line.time in 0..4000) {
                        nextIsBacking = role.kind == Kind.Backing
                        if (!nextIsBacking) active = agents[role.id]
                        continue
                    }
                    if (role.bracketed) continue
                }
                val row = if (role == null || role.body.isEmpty()) line else
                    line.slice(line.text.length - role.body.length, line.text.length)
                if (row.isInterlude) {
                    active = null
                    nextIsBacking = false
                    if (!annotation) add(row)
                    continue
                }
                val singer = agents[role?.id]
                if (annotation) {
                    // Only an explicit label can identify an annotation in a
                    // simultaneous duet. Inherited lead parts are ambiguous.
                    add(row.copy(agent = singer ?: row.agent,
                        background = row.background || nextIsBacking || role?.kind == Kind.Backing))
                    nextIsBacking = false
                    continue
                }
                if (label?.kind == Kind.Name && role == null) active = null
                val match = if (!matchSource) null else {
                    val key = LyricTextIdentity.sungKey(row.text)
                    LyricAlignment.nearby(source, row.time, 1_000).filter {
                        !used[it] && LyricTextIdentity.sungKey(source[it].text) == key &&
                            (singer == null || source[it].agent == null || source[it].agent?.id == singer.id)
                    }.minByOrNull { abs(source[it].time - row.time) }?.let { used[it] = true; source[it] }
                }
                val harmony = nextIsBacking || role?.kind == Kind.Backing || match?.background == true ||
                    (parenthesized(row.text) && (overlaps(rows.getOrNull(index - 1), row) || overlaps(row, rows.getOrNull(index + 1))))
                nextIsBacking = false
                // Unlabelled timed rows inherit only a matching occurrence of the LRC,
                // never the most recent label from an unrelated provider or section.
                if (!harmony && singer != null) active = singer
                val agent = singer ?: if (match != null) match.agent else active
                add(if (agent == null && !harmony) row else row.copy(agent = agent, background = harmony))
            }
        }
    }

    companion object {
        private val vocalKinds = setOf(Kind.Part, Kind.Name, Kind.Group)
        private val boundaries = setOf(Kind.Credit, Kind.Section, Kind.Interlude)

        private fun overlaps(a: LyricLine?, b: LyricLine?) = a != null && b != null &&
            (a.time == b.time || a.duration?.let { a.time + it > b.time } == true)

        private fun parenthesized(text: String) = text.length > 2 &&
            (text.first() == '(' && text.last() == ')' || text.first() == '（' && text.last() == '）')

        /** Strip only display characters. The provider's onset is retained even if a label shares the first note. */
        private fun LyricLine.slice(from: Int, to: Int): LyricLine {
            val source = syllables.joinToString("") { it.text }
            var cursor = -source.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            val parts = syllables.mapNotNull { word ->
                val first = maxOf(0, from - cursor)
                val end = minOf(word.text.length, to - cursor)
                cursor += word.text.length
                if (end <= first) null else word.copy(text = word.text.substring(first, end))
            }
            return copy(text = text.substring(from, to), syllables = parts)
        }

        /** Split an inline backing phrase only at a real note boundary. Keep literal parentheses otherwise. */
        fun separate(row: LyricLine): List<LyricLine> {
            if (row.background || row.syllables.size < 2 || !row.hasPlayableWordTiming ||
                row.romanization != null || row.text.none { it == '(' || it == '（' }) return listOf(row)
            val before = row.text.first() in "(（"
            val boundary = if (before) row.text.indexOfAny(charArrayOf(')', '）')) + 1 else row.text.lastIndexOfAny(charArrayOf('(', '（'))
            if (boundary !in 1 until row.text.length) return listOf(row)
            val first = row.text.take(boundary).trimEnd()
            val second = row.text.drop(boundary).trimStart()
            if (first.isEmpty() || second.isEmpty() || !parenthesized(if (before) first else second)) return listOf(row)
            var cursor = 0
            if (row.syllables.none { cursor += it.text.length; cursor in first.length..row.text.length - second.length }) return listOf(row)
            fun part(start: Int, text: String, background: Boolean): LyricLine? {
                val line = row.slice(start, start + text.length)
                val sung = line.syllables.filter { it.spokenUnits > 0 && it.wordTimed }
                val at = sung.minOfOrNull { it.time } ?: return null
                return line.copy(time = at, duration = sung.maxOf { it.time + it.duration } - at,
                    background = background, translation = row.translation.takeUnless { background })
            }
            val a = part(0, first, before) ?: return listOf(row)
            val b = part(row.text.length - second.length, second, !before) ?: return listOf(row)
            return listOf(a, b)
        }
    }
}
