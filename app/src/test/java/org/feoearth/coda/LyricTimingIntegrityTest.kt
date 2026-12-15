// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricTimingIntegrityTest {
    private fun line(vararg parts: String): LyricLine =
        LyricLine(1000, parts.joinToString(""), syllables = parts.mapIndexed { i, text ->
            LyricSyllable(1000L + i * 300, 300, text)
        })

    @Test fun wholeLineSegmentationKeepsUtf16OffsetsWhenMarkersSplitClusters() {
        val row = line("你", "\uD840", "\uDC00", "👩🏽", "‍", "🎤", "e", "\u0301", "ᄒ", "ᅡ", "ᆫ", "🇯", "🇵🇰", "🇷", "呀")
        val glyphs = KaraokeTiming.glyphs(row)
        assertEquals(listOf("你", "𠀀", "👩🏽‍🎤", "é", "한", "🇯🇵", "🇰🇷", "呀"),
            glyphs.map { row.text.substring(it.start, it.end) })
        assertEquals(1.3, glyphs[1].startsAt, 1e-8)
        assertEquals(1.9, glyphs[1].endsAt, 1e-8)
        assertEquals(2.8, glyphs[2].endsAt, 1e-8)
        assertEquals(4.75, glyphs[5].endsAt, 1e-8)
        assertEquals(4.75, glyphs[6].startsAt, 1e-8)
        assertEquals(row.text.length, glyphs.last().end)
    }

    @Test fun visibleWhitespaceDoesNotShortenNotesAndPunctuationCannotBecomeAHold() {
        val row = LyricLine(1000, "我　don’t！ 好", syllables = listOf(
            LyricSyllable(1000, 300, "我　"), LyricSyllable(1300, 1400, "don’t！ "), LyricSyllable(2700, 200, "好"),
        ))
        val glyphs = KaraokeTiming.glyphs(row)
        assertEquals("我don’t！好", glyphs.joinToString("") { row.text.substring(it.start, it.end) })
        assertEquals(1.3, glyphs.first().endsAt, 1e-8)
        assertEquals(2.7, glyphs[6].endsAt, 1e-8)
        assertEquals(0f, glyphs[6].phase(2.69, false).emphasis, 0f)
        assertEquals(0f, glyphs.last().phase(2.69, false).reveal, 0f)
    }

    @Test fun holeFadesAtPreviousBoundaryOrItsOwnOnsetWithoutBorrowingAWipe() {
        val row = LyricLine(1000, "前缺字后", syllables = listOf(
            LyricSyllable(1000, 400, "前"), LyricSyllable(0, 0, "缺", LyricTimingOrigin.Unresolved),
            LyricSyllable(3300, 0, "字", LyricTimingOrigin.Unresolved, authoredOnset = true),
            LyricSyllable(4800, 400, "后"),
        ))
        val glyphs = KaraokeTiming.glyphs(row)
        assertEquals(KaraokeGlyphPhase.Unstarted, glyphs[1].phase(1.2, false))
        assertEquals(.5f, glyphs[1].phase(1.46, false).reveal, .0001f)
        assertEquals(KaraokeGlyphPhase.Sharp, glyphs[1].phase(1.6, false))
        assertEquals(KaraokeGlyphPhase.Unstarted, glyphs[2].phase(3.29, false))
        assertEquals(0f, glyphs[2].phase(3.36, false).glow, 0f)
        assertEquals(KaraokeGlyphPhase.Unstarted, glyphs[3].phase(4.79, false))
    }

    @Test fun exactHoldThresholdAndMutablePhaseRemainStableAfterBackwardSeek() {
        val row = LyricLine(10000, "啊", syllables = listOf(LyricSyllable(10000, 950, "啊")))
        val glyph = KaraokeTiming.glyphs(row).single()
        val phase = MutableKaraokeGlyphPhase()
        var previous = 0f
        for (millis in 9950..11600 step 5) {
            glyph.evaluatePhase(millis / 1000.0, false, phase)
            assertTrue(phase.reveal in previous..1f)
            previous = phase.reveal
        }
        glyph.evaluatePhase(10.5, false, phase)
        assertEquals(.7f, phase.emphasis, .00001f)
        assertEquals(.48f, phase.glow, .00001f)
        val reveal = phase.reveal
        glyph.evaluatePhase(9.0, false, phase)
        assertEquals(0f, phase.reveal, 0f)
        glyph.evaluatePhase(10.5, true, phase)
        assertEquals(reveal, phase.reveal, 0f)
        assertEquals(0f, phase.lift + phase.emphasis + phase.glow, 0f)
    }

    @Test fun readingTokensRespectWholeCantoneseKoreanAndEnglishNotes() {
        val row = line("你好，", "香港 ", "love ", "한글")
        val reading = "nei5　hou2 ， hoeng1 gong2 love han geul"
        val notes = LyricReadings.aligned(row, reading, generated = false)
        assertEquals(listOf("nei5　hou2 ， ", "hoeng1 gong2 ", "love ", "han geul"), notes.map { it.text })
        assertEquals(row.syllables.map { it.time }, notes.map { it.time })
        assertEquals(row.syllables.map { it.duration }, notes.map { it.duration })
        assertTrue(LyricReadings.aligned(row, "nei5 hou2 hoeng1", generated = false).isEmpty())
        assertTrue(LyricReadings.aligned(line("你", "好"), "nǐ // hǎo", generated = false).isEmpty())
    }

    @Test fun spacedPinyinKeepsTheSingleMeasuredSourceInterval() {
        val row = line("你好")
        val reading = "nǐ hǎo"
        val notes = LyricReadings.aligned(row, reading, generated = false)
        val annotation = LyricLine(row.time, reading, syllables = notes)
        val glyphs = KaraokeTiming.glyphs(annotation, reading = true)
        assertEquals(listOf("n", "ǐ", "h", "ǎ", "o"), glyphs.map { reading.substring(it.start, it.end) })
        assertEquals(1.0, glyphs.first().startsAt, 1e-8)
        assertEquals(1.3, glyphs.last().endsAt, 1e-8)
        assertTrue(KaraokeTiming.glyphs(annotation).isEmpty())
    }

    @Test fun generatedKanaRetainsContractionsDoubleConsonantsAndLongVowelsAcrossNotes() {
        val row = line("き", "ょ", "う", "き", "っ", "と", "ス", "ー", "パ", "ー")
        val reading = requireNotNull(LyricReadings.transcribe(row.text))
        val notes = LyricReadings.aligned(row, reading, generated = true)
        assertEquals(listOf("ky", "o", "u", "ki", "t", "to", "su", "u", "pa", "a"), notes.map { it.text })
        val glyphs = KaraokeTiming.glyphs(LyricLine(row.time, reading, syllables = notes), reading = true)
        assertEquals(1.3, glyphs[2].startsAt, 1e-8)
        assertTrue(glyphs.all { it.phase(2.5, false).emphasis == 0f })
    }
}
