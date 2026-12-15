package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricFusionTest {
    private val duration = 271_036L

    @Test
    fun publishedYongchunVariantsUseTheAuthoredOnsetsAndDoNotAddFocusChanges() {
        val original = fixture("netease.lrc")
        val timed = fixture("netease.yrc")
        val document = Lyrics.document(TrackLyrics(original, "[00:44.160]Spring", timed,
            "[00:41.030]Original reading\n[00:44.160]Reading for different text"), duration)
        val authored = Lyrics.document(TrackLyrics("", "", timed, ""), duration).lines
        assertEquals(9, document.lines.size)
        assertEquals(authored.map(LyricLine::syllables), document.lines.map(LyricLine::syllables))
        assertEquals(authored.map(LyricLine::time), document.lines.map(LyricLine::time))
        assertEquals("Spring", document.lines[1].translation)
        assertEquals("Original reading", document.lines[0].romanization)
        assertNull(document.lines[1].romanization)
        assertEquals(document.lines[1].text, document.lines[7].text)
        assertEquals(1.0, LyricQuality.evaluate(document, duration).wordCoverage, 0.0)

        val timeline = LyricPlaybackTimeline(document.lines)
        assertEquals(0, timeline.position(44.160).focus)
        assertEquals(1, timeline.position(44.850).focus)
        assertEquals(3, timeline.position(136.210).focus)
        assertEquals(4, timeline.position(136.450).focus)
        assertEquals(7, timeline.position(171.360).focus)
        val glyph = KaraokeTiming.glyphs(document.lines[1]).first()
        assertEquals(44.850, glyph.startsAt, .000001)
        assertEquals(45.080, glyph.endsAt, .000001)
        assertEquals(0f, glyph.phase(44.849, false).reveal, 0f)
        assertTrue(glyph.phase(44.965, false).reveal in .48f.. .52f)
    }

    @Test
    fun qqYongchunDoesNotAcceptDuplicateLrcOccurrencesFromAnotherSource() {
        val qq = Lyrics.document(TrackLyrics("", "", fixture("qq-timed.txt"), ""), duration)
        val netease = Lyrics.document(TrackLyrics("", "", fixture("netease.yrc"), ""), duration)
        // Recreate the old provider merge using the three rows observed in its output.
        val leftover = Lyrics.parse(fixture("netease.lrc")).filter { it.time in setOf(44_160L, 136_210L, 171_360L) }
        val contaminated = netease.copy(lines = (netease.lines + leftover).sortedBy(LyricLine::time))
        val winner = selection(LyricSource.QQ, qq)
        assertTrue(LyricFusion.agrees(qq, contaminated))
        assertEquals(winner, LyricFusion.supplement(winner, selection(LyricSource.Netease, contaminated), duration))
    }

    @Test
    fun aDistinctRepeatInAnUnoccupiedIntervalCanSupplementAnEarlierOccurrence() {
        val repeated = LyricLine(3_000, "又是这句副歌", duration = 1_100)
        val primary = LyricDocument(listOf(LyricLine(1_000, "前面的歌声", duration = 800), repeated,
            LyricLine(7_000, "后面的歌声", duration = 900), LyricLine(10_000, "更后的歌声", duration = 900)))
        val secondary = primary.copy(lines = (primary.lines + repeated.copy(time = 5_000)).sortedBy(LyricLine::time))
        val merged = LyricFusion.supplement(selection(LyricSource.Netease, primary), selection(LyricSource.QQ, secondary), duration)
        assertEquals(listOf(3_000L, 5_000L), merged.document.lines.filter { it.text == repeated.text }.map(LyricLine::time))
    }

    @Test
    fun simultaneousVoicesWithTheSameTextKeepTheirOwnWordIntervals() {
        val lyrics = Lyrics.parse("", timed = """
            [1000,1200](1000,450,0)合(1450,750,0)声
            [1000,1500](1000,650,0)合(1650,850,0)声
            [1000,1200](1000,450,0)合(1450,750,0)声
        """.trimIndent())
        assertEquals(listOf(1_450L, 1_650L), lyrics.map { it.syllables.last().time })
        assertEquals(setOf(0, 1), LyricPlaybackTimeline(lyrics).position(1.8).active)
    }

    @Test
    fun providerFallbackFillsMissingTimingOnTheSharedMediaClock() {
        val modern = "[1000,7500](1000,220,0)前(,0,0)字(8300,200,0)后"
        val fallback = "[990,7520](990,220,0)前(1210,7090,0)字(8300,200,0)后"
        val line = Lyrics.document(TrackLyrics("", "", modern, "", additionalTiming = listOf(fallback)), duration)
            .lines.single()
        assertEquals(listOf(1_000L, 1_210L, 8_300L), line.syllables.map(LyricSyllable::time))
        assertEquals(listOf(LyricTimingOrigin.Original, LyricTimingOrigin.AlignedSource, LyricTimingOrigin.Original),
            line.syllables.map(LyricSyllable::timing))
    }

    // The three affected sections of 七朵组合《咏春》 from NetEase 372359 and QQ 1114857.
    // The fixtures retain the recorded timestamps, syllable layout, text differences,
    // and repeated phrases. Catalogue text is replaced by consistent neutral glyphs.
    private fun fixture(name: String): String = requireNotNull(javaClass.getResource("/lyrics/yongchun/$name")).readText()

    private fun selection(source: LyricSource, document: LyricDocument) = LyricSelection(source, null, document,
        LyricMatch(104.0, LyricConfidence.Direct, 0), LyricQuality.evaluate(document, duration))
}
