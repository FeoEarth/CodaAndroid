// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LyricRankingTest {
    private val duration = 36_000L
    private val text = listOf("first light", "the refrain", "we wait", "in silence", "another day", "the refrain", "we return")
    private fun row(i: Int, shift: Long = 0, measured: Boolean = false): LyricLine {
        val start = 2000L + i * 5000 + shift
        val first = text[i].substringBefore(' ') + " "
        val words = if (!measured) emptyList() else listOf(LyricSyllable(start, 400, first),
            LyricSyllable(start + 400, 650, text[i].removePrefix(first)))
        return LyricLine(start, text[i], syllables = words, duration = if (measured) 1050 else null)
    }
    private fun pick(source: LyricSource, confidence: LyricConfidence, rows: List<LyricLine>, length: Long = duration): LyricSelection {
        val doc = LyricDocument(rows)
        return LyricSelection(source, null, doc, LyricMatch(if (confidence == LyricConfidence.Direct) 104.0 else 78.0,
            confidence), LyricQuality.evaluate(doc, length))
    }
    private val direct get() = pick(LyricSource.Netease, LyricConfidence.Direct, text.indices.map { row(it) })
    private fun measured(offset: (Int) -> Long) =
        pick(LyricSource.QQ, LyricConfidence.Recording, text.indices.map { row(it, offset(it), true) })

    @Test fun measuredTranscriptWinsDespiteNoisyLrcAndAWeakerCatalogueScore() {
        val candidate = measured { listOf(300L, 620L, 50L, 280L, 620L, 10L, 250L)[it] }
        val winner = LyricCandidates.select(listOf(direct, candidate), duration)
        assertEquals(LyricSource.QQ, winner.source)
        assertEquals(1.0, winner.quality.wordCoverage, 0.0)
        assertEquals(text, winner.document.lines.map { it.text })
        val notes = candidate.document.lines.flatMap { it.syllables }
        val after = winner.document.lines.flatMap { it.syllables }
        assertEquals(notes.map { it.duration }, after.map { it.duration })
        assertEquals(1, notes.zip(after).map { (a, b) -> a.time - b.time }.distinct().size)
        assertEquals(winner, LyricCandidates.select(listOf(candidate, direct), duration))
    }

    @Test fun noNativeClockStillAllowsCorroboratedComplementsAndEachRefrainKeepsItsOwnData() {
        val base = pick(LyricSource.QQ, LyricConfidence.Recording, text.indices.map { row(it, measured = it != 3) })
        val voice = LyricAgent("v1", "Lead", false, false)
        val extra = pick(LyricSource.Kugou, LyricConfidence.Metadata, text.indices.map {
            row(it, 100, it == 3).copy(translation = "line $it", agent = voice, romanization = "reading $it")
        })
        val result = LyricCandidates.select(listOf(extra, base), duration)
        assertEquals(base.source, result.source)
        assertEquals(setOf(extra.source), result.supplementalSources)
        assertEquals(1.0, result.quality.wordCoverage, 0.0)
        assertEquals(listOf("line 1", "line 5"), result.document.lines.filter { it.text == text[1] }.map { it.translation })
        assertEquals("reading 5", result.document.lines[5].romanization)
        assertEquals(voice, result.document.lines[3].agent)
        assertEquals(17_000L, result.document.lines[3].syllables.first().time)
        val unrelated = extra.copy(document = LyricDocument(extra.document.lines.map { it.copy(text = "different") }))
        assertEquals(base, LyricCandidates.select(listOf(base, unrelated), duration))
    }

    @Test fun genuineMissingLineCanLowerTheRatioWithoutLosingOneMeasuredNote() {
        val full = measured { 0 }
        val sparse = pick(full.source, LyricConfidence.Recording, full.document.lines.filterIndexed { i, _ -> i != 3 })
        val merged = LyricCandidates.select(listOf(direct, sparse), duration)
        assertEquals(sparse.source, merged.source)
        assertEquals(text, merged.document.lines.map { it.text })
        assertTrue(merged.document.lines[3].syllables.isEmpty())
        assertEquals(sparse.document.lines.flatMap { it.syllables }.map { it.time },
            merged.document.lines.flatMap { it.syllables }.map { it.time })
        assertFalse(merged.canFinishEarly)
        assertEquals("混合逐字歌词", merged.document.type)
    }

    @Test fun lineOnlyGapRequiresASeparateCueAndCannotDuplicateItsNeighbour() {
        val owner = pick(LyricSource.QQ, LyricConfidence.Recording, text.indices.filter { it != 3 }.map { row(it) })
        fun combine(missing: LyricLine): List<LyricLine> {
            val donor = pick(LyricSource.Kugou, LyricConfidence.Recording,
                text.indices.map { if (it == 3) missing else row(it, 200) })
            return LyricFusion.supplement(owner, donor, duration).document.lines
        }
        assertEquals(direct.document.lines, combine(row(3, 200)))
        assertEquals(owner.document.lines, combine(row(3, 200).copy(text = text[2])))
        assertEquals(owner.document.lines, combine(row(3, 200).copy(time = row(2).time + 420)))
    }

    @Test fun tolerancePermitsAStrongImprovementButNotAClockOrCoverageRegression() {
        val old = LyricQuality(.48, .98, 1.0, .4, 28, 300)
        val better = old.copy(wordCoverage = .96, completeness = .96, timeline = .98)
        assertTrue(better.preserves(old))
        assertFalse(better.copy(timeline = .8).preserves(old))
        assertFalse(old.copy(annotations = 1.0, wordCoverage = .43).preserves(old))
    }

    @Test fun cumulativeDriftAndAmbiguousRepetitionsCannotDonateWords() {
        val drift = measured { it * 70L }
        assertFalse(LyricFusion.agrees(direct.document, drift.document))
        assertEquals(direct, LyricCandidates.select(listOf(direct, drift), duration))
        val duplicates = LyricDocument(text.indices.map { row(it).copy(text = "same refrain") })
        assertFalse(LyricFusion.agrees(duplicates, duplicates))
    }

    @Test fun oneUnmarkedLrcCueCanFollowASoloBackingPartWithoutDiscardingTheTimedOutro() {
        val lead = direct.document.lines
        val notes = text.indices.map { i ->
            row(i, if (i == 3) 230 else 200, true).copy(background = i == 3)
        } + row(1, 27_200, true)
        val singer = LyricAgent("lead", "Lead", false, false)
        val other = pick(LyricSource.QQ, LyricConfidence.Recording, notes)
        val winner = LyricCandidates.select(listOf(direct, other), duration)
        assertEquals(other.source, winner.source)
        assertEquals(notes.map { it.text }, winner.document.lines.map { it.text })
        assertTrue(winner.document.lines[3].background)
        assertTrue(winner.document.lines.all { it.hasMeasuredTiming })
        val clock = requireNotNull(LyricClock.between(lead, notes))
        val shifted = notes.map { it.copy(time = it.time + clock.offset) }
        val identified = lead.mapIndexed { i, line -> if (i == 3) line.copy(agent = singer) else line }
        assertSame(identified, clock.resolveParts(identified, shifted))
        val competing = (shifted + shifted[3].copy(background = false)).sortedBy { it.time }
        val competingClock = requireNotNull(LyricClock.between(lead, competing))
        assertSame(lead, competingClock.resolveParts(lead, competing))
    }

    @Test fun onlyCloseVerifiedIndependentChoicesReceiveTheAutomaticSourceBonus() {
        val qq = measured { 0 }
        val amll = qq.copy(source = LyricSource.Amll)
        val annotated = pick(LyricSource.valueOf("plugin/example"), LyricConfidence.Recording,
            qq.document.lines.mapIndexed { i, line -> if (i < 2) line.copy(translation = "line $i") else line })
        assertTrue(annotated.score > qq.score)
        assertEquals(qq.score, amll.score, 0.0)
        for (item in listOf(qq, amll)) {
            val options = listOf(item, annotated)
            val automatic = LyricCandidates.select(options, duration)
            assertEquals(item.source, automatic.source)
            assertEquals(annotated.document, automatic.document)
            assertEquals(annotated.quality, automatic.quality)
            assertEquals(annotated, LyricCandidates.select(options, duration, automatic = false))
        }
        assertEquals(annotated, LyricCandidates.select(listOf(qq.copy(source = LyricSource.Kugou), annotated), duration))
        val options = listOf(annotated, amll, qq)
        val winner = LyricCandidates.select(options, duration)
        assertEquals(qq.source, winner.source)
        assertEquals(winner, LyricCandidates.select(options.reversed(), duration))
        val better = pick(annotated.source, LyricConfidence.Recording, qq.document.lines.map {
            it.copy(translation = "translated", romanization = "reading")
        })
        assertTrue(better.score - qq.score > 2.5)
        assertEquals(better, LyricCandidates.select(options + better, duration))
    }

    @Test fun onePointOfRelativePreferenceCannotOverrideAStrongerAmllTranscript() {
        val qq = measured { 0 }
        val amll = pick(LyricSource.Amll, LyricConfidence.Recording, qq.document.lines.mapIndexed { i, line ->
            if (i < 4) line.copy(translation = "line $i") else line
        })
        // Four translations narrowly exceed the gap between 2.5 and 1.5.
        assertTrue(amll.score - qq.score in 1.01..1.49)
        assertEquals(amll, LyricCandidates.select(listOf(qq, amll), duration))
    }

    @Test fun incompleteWordExcerptDoesNotEraseOtherSectionsOrTheirTimings() {
        val rows = text.indices.map { row(it, measured = it != 1 && it != 3) }
        val owner = pick(LyricSource.Kugou, LyricConfidence.Recording, rows)
        val excerpt = pick(LyricSource.QQ, LyricConfidence.Recording, listOf(1, 2, 3).map { row(it, measured = true) })
        val chosen = LyricCandidates.select(listOf(owner, excerpt), duration)
        assertEquals(text, chosen.document.lines.map { it.text })
        assertTrue(chosen.document.lines.all { it.hasMeasuredTiming })
        assertEquals(rows.last(), chosen.document.lines.last())
    }

    @Test fun pluginDoesNotDiscardAnAlternativeWordTrackWhenMainHasHoles() {
        val main = "[1000,800](1000,200,0)前(,,0)中(1600,200,0)后"
        val other = "[1000,800](1000,250,0)前(1250,350,0)中(1600,200,0)后"
        val payload = JSONObject().put("main", JSONObject().put("format", "yrc").put("text", main))
            .put("yrc", other).put("lrc", "[00:01]前中后").pluginLyrics()
        val row = payload.providerDocument(5000).lines.single()
        assertEquals(listOf(1000L, 1250L, 1600L), row.syllables.map { it.time })
        assertEquals(200L, row.syllables.first().duration)
        assertEquals(LyricTimingOrigin.AlignedSource, row.syllables[1].timing)
    }

    // YOASOBI, Idol (English), NetEase 2048982668 and AMLL ncm-lyrics/2048982668.
    // 26 paired lead lines from three sections. Original clocks, note widths and rests,
    // masked words. No credits, account information, artwork or network dependency.
    @Test fun publishedLeadNotesSurvivePluginFusionCacheAndRenderer() {
        fun fixture(name: String) = requireNotNull(javaClass.getResource("/lyrics/idol/lead.$name")).readText()
        val ms = 211_000L
        val lrc = JSONObject().put("lrc", fixture("lrc")).pluginLyrics().providerDocument(ms)
        val ttml = JSONObject().put("main", JSONObject().put("format","ttml").put("text",fixture("ttml")))
            .pluginLyrics().providerDocument(ms)
        val first = pick(LyricSource.valueOf("plugin/example"), LyricConfidence.Direct, lrc.lines, ms)
        val other = pick(LyricSource.Amll, LyricConfidence.Recording, ttml.lines, ms)
        val winner = LyricCandidates.select(listOf(first, other), ms)
        val restored = LyricCodec.decodeSelection(LyricCodec.encodeSelection(winner))
        assertEquals(26, restored.document.lines.size)
        assertEquals(178, restored.document.lines.sumOf { it.syllables.count(LyricSyllable::measured) })
        assertEquals(1.0, restored.quality.wordCoverage, 0.0)
        assertEquals(LyricSource.Amll, restored.source)
        assertEquals(ttml.lines.map { it.syllables.map { word -> word.duration } },
            restored.document.lines.map { it.syllables.map { word -> word.duration } })
        assertTrue(restored.document.lines.all { LyricInkTiming(it, true).glyphs.isNotEmpty() })
    }
}
