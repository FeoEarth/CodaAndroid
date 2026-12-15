// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Old caches stored a stripped credit value and then repeated its agent on every
 * subsequent line. Discard the value only at an identifiable credit transition.
 * Keep later notes intact even if the original prefix is no longer recoverable. */
internal object LyricRepair {
    private fun invalid(agent: LyricAgent) = LyricLabels.invalidAgent(agent.name) ||
        agent.id != agent.name && LyricLabels.invalidAgent(agent.id)

    fun readingNotes(line: LyricLine, lastValid: Long = 86_400_000L): List<LyricSyllable> {
        val notes = line.romanizationSyllables
        if (notes.isEmpty()) return notes
        val reading = line.romanization?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyList()
        if (line.isInterlude || notes.joinToString("") { it.text }.trim() != reading) return emptyList()
        if (notes.any { it.wordTimed && (it.time !in 0..lastValid ||
                it.duration !in 0..minOf(120_000L, lastValid - it.time) || it.spokenUnits > 0 && it.duration == 0L) })
            return emptyList()
        return notes
    }

    fun clean(document: LyricDocument, legacy: Boolean = false, track: Track? = null): LyricDocument {
        val lines = document.lines
        val labels = if (legacy) LyricLabels.scan(lines, track) else null
        val bad = lines.mapNotNull { it.agent }.distinct().filter(::invalid).toSet()
        val kept = ArrayList<LyricLine>(lines.size)
        for ((index, line) in lines.withIndex()) {
            val agent = line.agent
            val contaminated = agent != null && agent in bad
            val label = if (labels != null) labels[index] else LyricLabels.classify(line.text)
            if (label?.kind == LyricLabels.Kind.Interlude) {
                kept += LyricLine(line.time, "… … …", duration = line.duration)
                continue
            }
            if (label?.kind == LyricLabels.Kind.Credit ||
                label?.kind == LyricLabels.Kind.Section && label.body.isEmpty()) continue
            if (legacy && contaminated && lines.getOrNull(index - 1)?.agent != agent &&
                LyricLabels.productionLabel(agent.name) && line.text.length <= 48 &&
                (index == 0 || lines[index - 1].agent in bad ||
                    lines.getOrNull(index + 1)?.agent?.let { it in bad && it != agent } == true)) continue
            val translation = line.translation?.takeIf(String::isNotBlank)?.takeUnless(Lyrics::isCredit)
            val reading = line.romanization?.takeIf(String::isNotBlank)?.takeUnless(Lyrics::isCredit)
            val notes = if (reading == null) emptyList() else readingNotes(line)
            kept += if (contaminated || translation != line.translation || reading != line.romanization ||
                notes !== line.romanizationSyllables)
                line.copy(agent = if (contaminated) null else agent, translation = translation, romanization = reading,
                    romanizationSyllables = notes)
            else line
        }
        if (bad.isNotEmpty()) {
            val agents = kept.mapNotNull { it.agent }.distinctBy { it.id }
            var count = 0
            val normalized = if (agents.size < 2) emptyMap() else agents.associate {
                it.id to it.copy(flipped = !it.group && count++ % 2 == 1)
            }
            for ((i, row) in kept.withIndex()) {
                if (row.agent != null) kept[i] = row.copy(agent = normalized[row.agent.id])
            }
        }
        val plain = document.plain?.let { LyricLabels.plain(it, track) }
        return if (plain == document.plain && kept == lines) document else document.copy(lines = kept, plain = plain)
    }
}
