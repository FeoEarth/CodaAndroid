// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test

class LyricPreferenceTest {
    private val duration = 40_000L
    private val phrases = listOf("晚風拂過", "燈影搖曳", "我們啟程", "山高水長", "晚風拂過", "向著星光", "心有回聲", "夜色未央")
    private val notes = phrases.mapIndexed { i, text ->
        val start = 1_000L + 5_000 * i
        LyricLine(start, text, syllables = text.mapIndexed { j, ch ->
            LyricSyllable(start + 250 * j, 250, ch.toString())
        }, duration = 1000)
    }

    private fun pick(source: LyricSource, rows: List<LyricLine>, native: Boolean = false, ms: Long = duration): LyricSelection {
        val doc = LyricDocument(rows)
        return LyricSelection(source, null, doc, if (native) LyricMatch(104.0, LyricConfidence.Direct)
            else LyricMatch(80.0, LyricConfidence.Recording), LyricQuality.evaluate(doc, ms))
    }

    @Test fun fullQQBeatsMixedNeteaseDespiteDifferentPhrasingNotesAndClockInEitherOrder() {
        val mixed = notes.mapIndexed { i, row ->
            val start = row.time + 150
            val groups = if (i == 3) emptyList() else row.text.chunked(2).mapIndexed { j, word ->
                LyricSyllable(start + 510 * j, 480, word)
            }
            row.copy(time = start, syllables = groups, translation = "verse $i")
        }.toMutableList()
        mixed[1] = LyricLine(mixed[1].time, phrases[1] + phrases[2])
        mixed.removeAt(2)
        for (native in listOf(true, false)) {
            val netease = pick(LyricSource.Netease, mixed, native)
            val qq = pick(LyricSource.QQ, notes, !native)
            val result = LyricCandidates.select(listOf(netease, qq), duration)
            assertEquals(qq.source, result.source)
            assertEquals(notes, result.document.lines.map { it.copy(translation = null) })
            assertEquals("verse 0", result.document.lines[0].translation)
            assertEquals("verse 4", result.document.lines[4].translation)
            assertNull(result.document.lines[1].translation)
            assertEquals(setOf(netease.source), result.supplementalSources)
            assertEquals(1.0, result.quality.wordCoverage, 0.0)
            assertEquals(result, LyricCandidates.select(listOf(qq, netease), duration))
            assertEquals(result, LyricCodec.decodeSelection(LyricCodec.encodeSelection(result)))
        }
    }

    @Test fun aNearlyCompleteAnnotatedSheetCannotWinByBorrowingTheLastNoteFromTheCompleteOne() {
        val rows = (0 until 5).flatMap { verse -> notes.map { line ->
            val offset = verse * duration
            line.copy(time = line.time + offset, syllables = line.syllables.map { it.copy(time = it.time + offset) })
        } }
        val full = pick(LyricSource.valueOf("plugin/unknown"), rows, ms = 5 * duration)
        val mixed = pick(LyricSource.QQ, rows.mapIndexed { i, row ->
            row.copy(translation = "line $i", syllables = if (i == 30) emptyList() else row.syllables)
        }, native = true, ms = 5 * duration)
        assertTrue(mixed.quality.wordCoverage > .97)
        val result = LyricCandidates.select(listOf(mixed, full), 5 * duration)
        assertEquals(full.source, result.source)
        assertEquals(rows, result.document.lines.map { it.copy(translation = null) })
        assertEquals("line 30", result.document.lines[30].translation)
    }

    @Test fun aReferenceAndUnverifiedExtraCuesCannotChangeCompleteLyricsOrClaimCredit() {
        val complete = pick(LyricSource.QQ, notes)
        val plain = notes.map { LyricLine(it.time + 120, it.text) }
        for (extra in listOf(null, phrases.first(), phrases[2].takeLast(2), "无关文字")) {
            val rows = plain.toMutableList()
            if (extra != null) rows.add(3, LyricLine(13_620, extra))
            val reference = pick(LyricSource.Netease, rows, true)
            val result = LyricCandidates.select(listOf(reference, complete), duration)
            assertEquals(complete, result)
            assertTrue(result.supplementalSources.isEmpty())
        }
    }

    @Test fun aProviderCannotReinsertStrayLrcWhenItAlreadySentACompleteWordTrack() {
        val plain = notes.map { LyricLine(it.time, it.text) }
        val noisy = (plain + LyricLine(13_500, "自由文本") + LyricLine(39_000, phrases.first())).sortedBy { it.time }
        assertEquals(notes, LyricAlignment.mergeProviderRows(noisy, notes, duration))
        val incomplete = notes.mapIndexed { i, row ->
            if (i == 3) plain[i] else row.copy(syllables = row.text.chunked(2).mapIndexed { j, pair ->
                LyricSyllable(row.time + 480 * j, 470, pair)
            })
        }
        assertEquals(notes, LyricAlignment.mergeProviderRows(notes, incomplete, duration))
    }

    @Test fun repeatedTrailingCueDoesNotTurnCompleteWordsIntoAMixedEdition() {
        val extra = notes.mapIndexed { i, line ->
            if (i == 2) LyricLine(line.time, line.text) else line.copy(translation = "line $i")
        } + LyricLine(39_500L, phrases.first())
        val complete = pick(LyricSource.QQ, notes)
        val direct = pick(LyricSource.Netease, extra, true)
        val result = LyricCandidates.select(listOf(direct, complete), duration)
        assertEquals(complete.source, result.source)
        assertEquals(notes, result.document.lines.map { it.copy(translation = null) })
        assertFalse(result.bodyFused)
    }

    @Test fun competingPartialSheetsReceiveCreditOnlyForActualRepairs() {
        val owner = pick(LyricSource.Netease, notes.mapIndexed { i, row ->
            if (i == 2) LyricLine(row.time, row.text) else row
        }, true)
        val plain = pick(LyricSource.Kugou, notes.map { LyricLine(it.time, it.text) })
        assertEquals(owner, LyricCandidates.select(listOf(owner, plain), duration))
        val donor = pick(LyricSource.QQ, notes.mapIndexed { i, row ->
            if (i == 2) row else LyricLine(row.time, row.text)
        })
        val winner = LyricCandidates.select(listOf(owner, plain, donor), duration)
        assertEquals(setOf(donor.source), winner.supplementalSources)
        assertTrue(winner.bodyFused)
        assertTrue(winner.fullyTimed)
        assertTrue(winner.score > owner.score)
        assertEquals(winner, LyricCodec.decodeSelection(LyricCodec.encodeSelection(winner)))
        assertEquals(winner, LyricCandidates.select(listOf(donor, owner, plain), duration))
    }

    @Test fun publishedMixedYrcAndCompleteQqKeepEveryQqInterval() {
        fun document(file: String) = Lyrics.document(TrackLyrics("", "",
            requireNotNull(javaClass.getResource("/lyrics/yongchun/$file")).readText(), ""), 271_036)
        val qq = pick(LyricSource.QQ, document("qq-timed.txt").lines, ms = 271_036)
        val netease = pick(LyricSource.Netease, document("netease.yrc").lines.mapIndexed { i, row ->
            if (i == 4) LyricLine(row.time, row.text) else row
        }, true, 271_036)
        assertTrue(LyricFusion.agrees(netease.document, qq.document))
        assertEquals("混合逐字歌词", netease.document.type)
        assertEquals("逐字歌词", qq.document.type)
        assertEquals(qq, LyricCandidates.select(listOf(netease, qq), 271_036))
    }
}
