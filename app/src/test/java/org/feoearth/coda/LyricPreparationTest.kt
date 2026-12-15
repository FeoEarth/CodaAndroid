package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricPreparationTest {
    @Test
    fun publishedNeteaseFastSyllablesFollowTheirOwnRevealWindows() {
        // Song 1983230711 returned this 40 ms row from /song/lyric/v1.
        // Use neutral text with the same glyph runs for the phase assertions.
        val input = "[63310,40](63310,20,0)12甲(63330,20,0)乙"
        val line = Lyrics.parse("", timed = input).single()
        assertEquals(listOf(20L, 20L), line.syllables.map { it.duration })
        assertTrue(line.syllables.all { it.timing == LyricTimingOrigin.Original })
        val glyphs = KaraokeTiming.glyphs(line)
        val second = glyphs.last()
        assertEquals(63.33, second.startsAt, .000001)
        assertEquals(63.35, second.endsAt, .000001)
        assertEquals(0f, second.phase(63.329, false).reveal, 0f)
        assertTrue(second.phase(63.340, false).reveal in .48f.. .52f)
        assertEquals(1f, second.phase(63.351, false).reveal, 0f)
    }

    @Test
    fun publishedZeroStampBurstDoesNotGenerateAGlyphRevealOrLift() {
        // Numeric layout of the seven-word 0/0 record in the same response.
        val raw = "[0,0]" + List(7) { "(0,0,0)${'甲' + it}" }.joinToString("")
        val result = Lyrics.parse("", timed = "$raw\n[1000,460](1000,230,0)前(1230,230,0)进")
        val broken = result.first()
        assertEquals(7, broken.text.length)
        assertTrue(broken.syllables.all { it.timing == LyricTimingOrigin.Unresolved })
        assertTrue(KaraokeTiming.glyphs(broken).isEmpty())
        assertTrue(KaraokeTiming.glyphs(result.last()).last().phase(1.32, false).lift > 0f)
    }

    @Test
    fun publishedLrcxSustainedNoteRecoversFromItsOwnAndTheNextAuthoredOnset() {
        // Bodian 275594931, published LRCX at 03:13.206. Keep the
        // returned factor and every numeric word marker; anonymize the text.
        val input = "[kuwo:116]\n[03:13.206]<1624,-1624>甲<3437,-595>乙<6033,337>丙<7717,3637>丁" +
            "<7462,7462>戊<17968,14736>己<19782,15750>庚<24794,14266>辛<29792,18480>壬<30373,27797>癸"
        val line = Lyrics.document(TimedLyricFormats.decodeLyrics(input)).lines.single()
        val before = line.syllables[3]
        val restored = line.syllables[4]
        val after = line.syllables[5]
        assertEquals(194_017L, before.time)
        assertEquals(255L, before.duration)
        assertEquals(194_272L, restored.time)
        assertEquals(1_270L, restored.duration)
        assertEquals(LyricTimingOrigin.Inferred, restored.timing)
        assertTrue(restored.authoredOnset)
        assertEquals(195_542L, after.time)
        assertEquals(LyricTimingOrigin.Original, after.timing)

        val glyphs = KaraokeTiming.glyphs(line)
        assertEquals(0f, glyphs[4].phase(194.271, false).reveal, 0f)
        assertTrue(glyphs[4].phase(194.422, false).reveal in .2f.. .8f)
        assertTrue(glyphs[4].phase(194.70, false).emphasis > 0f)
        assertEquals(0f, glyphs[5].phase(195.50, false).reveal, 0f)
        assertTrue(glyphs[5].phase(195.63, false).reveal > 0f)
    }

    @Test
    fun fillsTheHoleBetweenSoundAnchorsAndKeepsTheRecordedFastSyllable() {
        val line = Lyrics.parse("", timed = "[5000,900](5000,20,0)一(5020,280,0)二(,0,0)三(5580,320,0)四").single()
        val recovered = line.syllables[2]
        assertEquals(LyricTimingOrigin.Inferred, recovered.timing)
        assertFalse(recovered.authoredOnset)
        assertEquals(5_300L, recovered.time)
        assertEquals(280L, recovered.duration)
        assertEquals(20L, line.syllables.first().duration)
        val glyphs = KaraokeTiming.glyphs(line)
        assertEquals(0f, glyphs[2].phase(5.299, false).reveal, 0f)
        assertTrue(glyphs[2].phase(5.440, false).reveal in .48f.. .52f)
        assertEquals(0f, glyphs[3].phase(5.440, false).reveal, 0f)
    }

    @Test
    fun aLongSilenceWithoutEvidenceLeavesOnlyTheHoleUntimed() {
        val line = Lyrics.parse("", timed = "[1000,7500](1000,220,0)前(,0,0)字(8300,200,0)后").single()
        assertEquals("前字后", line.text)
        assertEquals(listOf(LyricTimingOrigin.Original, LyricTimingOrigin.Unresolved, LyricTimingOrigin.Original),
            line.syllables.map { it.timing })
        assertFalse(line.hasPlayableWordTiming)
        val glyphs = KaraokeTiming.glyphs(line)
        assertEquals(3, glyphs.size)
        assertEquals(1.0, glyphs.first().startsAt, 0.0)
        assertEquals(8.3, glyphs.last().startsAt, 0.0)
        assertEquals(0f, glyphs[1].phase(4.0, false).lift, 0f)
        assertEquals(0f, glyphs[2].phase(8.299, false).reveal, 0f)
        assertEquals(2.0 / 3, LyricQuality.evaluate(LyricDocument(listOf(line)), 9000).wordCoverage, .0001)
        assertEquals(7_500L, line.duration)
    }

    @Test
    fun overlapAndNaturalRestKeepAuthoredIntervals() {
        val lyrics = Lyrics.parse("", timed = """
            [1000,3300](1000,950,0)主(1730,1000,0)唱(4000,300,0)声
            [1430,1150](1430,500,0)和(1930,650,0)音
        """.trimIndent())
        assertEquals(listOf(1000L, 1730L, 4000L), lyrics.first().syllables.map { it.time })
        assertTrue(lyrics.flatMap { it.syllables }.all { it.timing == LyricTimingOrigin.Original })
        assertEquals(setOf(0, 1), LyricPlaybackTimeline(lyrics).position(1.8).active)
        assertEquals(0f, KaraokeTiming.glyphs(lyrics.first()).last().phase(3.6, false).reveal, 0f)
    }

    @Test
    fun interludeUsesItsBoundedIntervalWithoutSungNoteEmphasis() {
        val lines = Lyrics.parse("[00:01]前句\n[00:02.500]……\n[00:07.500]后句")
        val rest = lines[1]
        assertEquals(5_000L, rest.duration)
        assertEquals(LyricTimingOrigin.Interlude, rest.syllables.single().timing)
        val (start, end) = KaraokeTiming.glyphs(rest)
        assertTrue(start.phase(3.75, false).reveal in .48f.. .52f)
        assertEquals(0f, end.phase(3.75, false).reveal, 0f)
        assertEquals(0f, start.phase(4.0, false).emphasis, 0f)
        assertEquals(.2, LyricPlaybackTimeline(lines).advance, 0.0)
    }

    @Test
    fun mixedKrcAndLrcxKeepAnnotatedAndUntimedLines() {
        val kugou = Lyrics.document(KugouLyrics.parse("[1000,300]<0,150,0>首<150,150,0>句\n[3000,500]仅逐行"))
        assertEquals(listOf(true, false), kugou.lines.map(LyricLine::hasPlayableWordTiming))
        val bodian = Lyrics.document(TimedLyricFormats.decodeLyrics(
            "[kuwo:13]\n[00:01.000]<300,0>头<500,0>句\n[00:03.000]无逐字\n[00:04.000]<300,0>末<650,0>句"))
        assertEquals(listOf(true, false, true), bodian.lines.map(LyricLine::hasPlayableWordTiming))
        val qishui = Lyrics.document(TimedLyricFormats.adaptLyrics("[1000,400]<0,200,0>文<200,200,0>字\n[00:03]保留", ""))
        assertEquals(listOf("文字", "保留"), qishui.lines.map(LyricLine::text))
    }

    @Test
    fun annotationKeepsProvidedReadingAndTranscribesOnlyUnambiguousKana() {
        val response = TrackLyrics("[00:01]きょう\n[00:02]きっと\n[00:04]歩く", "", "", "[00:04]aruku")
        val document = Lyrics.document(response)
        assertEquals(listOf("kyou", "kitto", "aruku"), document.lines.map { it.romanization })
        assertNull(LyricRomanization.kana("明日へ"))
        assertNotNull(LyricRomanization.kana("ミュージック"))
    }
}
