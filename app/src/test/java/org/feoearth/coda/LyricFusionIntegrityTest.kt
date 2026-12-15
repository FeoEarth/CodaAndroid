// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricFusionIntegrityTest {
    private fun selection(rows: List<LyricLine>, source: LyricSource): LyricSelection {
        val document = LyricDocument(rows)
        return LyricSelection(source, null, document, LyricMatch(104.0, LyricConfidence.Direct, 0),
            LyricQuality.evaluate(document, 12_000))
    }

    @Test fun aMissingEndNeverMovesAnOverlappingOnsetOrInventsAReversedOne() {
        fun repair(onset: Long) = LyricTimelinePreparation.prepare(listOf(
            LyricLine(1000, "听见你", duration = 1200, syllables = listOf(
                LyricSyllable(1000, 500, "听"), LyricSyllable(onset, 0, "见"), LyricSyllable(1800, 400, "你")
            ))
        )).single()
        val overlap = repair(1400)
        assertEquals(LyricSyllable(1000, 500, "听"), overlap.syllables.first())
        assertEquals(LyricSyllable(1400, 400, "见", LyricTimingOrigin.Inferred, true), overlap.syllables[1])
        val reversed = repair(1880)
        assertEquals(LyricTimingOrigin.Unresolved, reversed.syllables[1].timing)
        assertEquals(1880L, reversed.syllables[1].time)
        assertFalse(reversed.hasPlayableWordTiming)
        assertEquals(reversed, LyricTimelinePreparation.prepare(listOf(reversed)).single())
    }

    @Test fun replacementNotesMayOverlapButCannotCrossMeasuredNeighbours() {
        val line = LyricLine(1000, "가나다", syllables = listOf(
            LyricSyllable(1000, 500, "가"), LyricSyllable(-1, 0, "나", LyricTimingOrigin.Unresolved),
            LyricSyllable(1600, 200, "다")))
        fun borrow(at: Long) = LyricAlignment.borrowTiming(line, line.copy(syllables = listOf(
            line.syllables.first(), LyricSyllable(at, 220, "나"), line.syllables.last())), 0)
        assertEquals(line.syllables, borrow(1700))
        val filled = borrow(1400)
        assertEquals(1400L, filled[1].time)
        assertEquals(LyricTimingOrigin.AlignedSource, filled[1].timing)
        assertEquals(line.syllables.first(), filled.first())
        assertEquals(line.syllables.last(), filled.last())
    }

    @Test fun alternateReadingsNeverShareNotesWhenDeduplicatingOrRepairingCaches() {
        val first = LyricLine(1000, "明日", romanization = "ashita")
        val second = first.copy(romanization = "asu", romanizationSyllables = listOf(LyricSyllable(1010, 340, "asu")))
        val output = LyricTimelinePreparation.prepare(listOf(first, second))
        assertEquals(listOf(first), output)
        val corrupt = first.copy(romanizationSyllables = second.romanizationSyllables)
        assertEquals(first, LyricRepair.clean(LyricDocument(listOf(corrupt))).lines.single())
        assertEquals(second, LyricTimelinePreparation.prepare(listOf(second, first)).single())
    }

    @Test fun simultaneousDuetAnnotationsFollowExplicitPartsEvenWhenListedBackwards() {
        val rows = Lyrics.parse("[00:01]A: 你好\n[00:01]B: 你好",
            translation = "[00:01]B: Greetings\n[00:01]A: Hello",
            romanization = "[00:01]B: ni hao")
        assertEquals(listOf("A", "B"), rows.map { it.agent?.name })
        assertEquals(listOf("Hello", "Greetings"), rows.map { it.translation })
        assertEquals(listOf(null, "ni hao"), rows.map { it.romanization })
        assertTrue(LyricAlignment.annotationRows(rows, listOf(LyricLine(1000, "ambiguous")), 100).isEmpty())
    }

    @Test fun lyricsDistinguishPhonemicMarksAndSupportCanonicalEquivalence() {
        for ((original, different) in listOf("かき" to "がき", "कल" to "काल", "cote" to "côté", "سلام" to "سَلام")) {
            val line = LyricLine(1000, original)
            val other = LyricLine(1000, different, syllables = listOf(LyricSyllable(1000, 320, different)))
            assertTrue(LyricAlignment.borrowTiming(line, other, 0).isEmpty())
            val readings = LyricAlignment.annotations(listOf(line), listOf(other),
                listOf(LyricLine(1000, "other reading")), 100, requireSameText = true)
            assertTrue(readings.isEmpty())
        }
        val original = LyricLine(1000, "か\u3099、き")
        val donor = LyricLine(1000, "がき", syllables = listOf(LyricSyllable(1000, 240, "が"), LyricSyllable(1240, 330, "き")))
        val words = LyricAlignment.borrowTiming(original, donor, 0)
        assertEquals(listOf("か\u3099、", "き"), words.map { it.text })
        assertTrue(LyricAlignment.borrowTiming(original, donor.copy(background = true), 0).isEmpty())
    }

    @Test fun aBetterTranscriptKeepsItsOwnScriptTimingAndAnnotations() {
        val direct = listOf(LyricLine(1000, "聽，見！"), LyricLine(4000, "君は", translation = "你",
            romanization = "kimi wa", romanizationSyllables = listOf(
                LyricSyllable(4040, 340, "kimi "), LyricSyllable(4380, 130, "wa"))), LyricLine(8000, "再会"))
        val timed = listOf("听见", "君は", "再会").mapIndexed { i, text ->
            val start = direct[i].time + 100
            LyricLine(start, text, translation = "translation $i", romanization = if (i == 1) "kimi ha" else null,
                syllables = text.mapIndexed { j, ch -> LyricSyllable(start + j * 300, 300, ch.toString()) })
        }
        fun chosen(base: List<LyricLine>, preferred: List<LyricLine>) = LyricCandidates.select(listOf(
            selection(base, LyricSource.Netease), selection(preferred, LyricSource.QQ)), 12_000)
        for (base in listOf(direct, direct.toMutableList().apply { this[0] = LyricLine(1000, "听见") })) {
            val winner = chosen(base, timed)
            assertEquals(timed, winner.document.lines)
            assertTrue(winner.supplementalSources.isEmpty())
            val missing = timed.map { it.copy(translation = null, romanization = null) }
            val enriched = chosen(base, missing)
            assertEquals(timed.map { it.syllables }, enriched.document.lines.map { it.syllables })
            val annotated = enriched.document.lines[1]
            assertEquals("你", annotated.translation)
            assertEquals("kimi wa", annotated.romanization)
            assertEquals(listOf(4140L, 4480L), annotated.romanizationSyllables.map { it.time })
            assertEquals(direct[1].romanizationSyllables.map { it.duration }, annotated.romanizationSyllables.map { it.duration })
            assertNull(enriched.document.lines[2].romanization)
            assertFalse(enriched.bodyFused)
        }
    }
}
