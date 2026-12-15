package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricEngineTest {
    @Test
    fun normalGlyphFollowsSmootherStepAndLiftsPastTheEndOfTheNote() {
        val glyph = glyph("字", 300)
        assertEquals(KaraokeGlyphPhase.Unstarted, glyph.phase(-.01, false))
        val quarter = glyph.phase(.075, false)
        assertEquals(.103515625f, quarter.reveal, .000001f)
        assertEquals(0f, quarter.emphasis, 0f)
        assertTrue(quarter.lift > 0f)
        assertEquals(.30f, quarter.glow, .0001f)
        val justFinished = glyph.phase(.3, false)
        assertEquals(1f, justFinished.reveal, 0f)
        assertTrue(justFinished.lift < 1f)
        assertEquals(KaraokeGlyphPhase.Settled, glyph.phase(.851, false))
    }

    @Test
    fun heldGlyphAttacksInPointThreeSecondsAndFinishesWithPointSixteenSecondRelease() {
        val glyph = glyph("啊", 2_000)
        val attack = glyph.phase(.3, false)
        assertEquals(.832f, attack.reveal, .000001f)
        assertEquals(.8936f, glyph.phase(1.84, false).reveal, .000001f)
        assertEquals(.9468f, glyph.phase(1.92, false).reveal, .000001f)
        assertTrue(glyph.phase(1.0, false).emphasis > .85f)
        assertEquals(1f, glyph.phase(2.0, false).reveal, 0f)
        assertEquals(attack, glyph.phase(.3, false))
        val reduced = glyph.phase(.3, true)
        assertEquals(attack.reveal, reduced.reveal, 0f)
        assertEquals(0f, reduced.glow, 0f)
        assertEquals(0f, reduced.lift, 0f)
        assertEquals(0f, reduced.emphasis, 0f)
    }

    @Test
    fun latinWordSharesTheVowelEmphasisWithStaggeredGlyphPeaks() {
        val line = LyricLine(0, "so", syllables = listOf(
            LyricSyllable(0, 500, "s"), LyricSyllable(500, 1_500, "o"),
        ))
        val (s, o) = KaraokeTiming.glyphs(line)
        assertTrue(s.phase(1.0, false).emphasis > .85f)
        assertEquals(0f, o.phase(1.0, false).emphasis, 0f)
        assertTrue(o.phase(2.1, false).emphasis > .85f)
        assertEquals(0f, s.phase(2.1, false).emphasis, 0f)
    }

    @Test
    fun timingKeepsEmojiAndCombiningCharactersTogether() {
        val text = "👩‍🎤é字"
        val glyphs = KaraokeTiming.glyphs(LyricLine(1_000, text, syllables = listOf(LyricSyllable(1_000, 1_200, " $text "))))
        assertEquals(listOf("👩‍🎤", "é", "字"), glyphs.map { text.substring(it.start, it.end) })
        assertEquals(1.24, glyphs.first().startsAt, .000001)
        assertEquals(1.96, glyphs.last().endsAt, .000001)
        assertTrue(KaraokeTiming.glyphs(LyricLine(0, "错误", syllables = listOf(LyricSyllable(0, 500, "正确")))).isEmpty())
    }

    @Test
    fun exactLineIntervalsAllowOverlapsAndKeepFocusThroughGaps() {
        val lines = Lyrics.parse("", timed = """
            [1000,2400](1000,2400,0)甲
            [1600,400](1600,400,0)乙
            [3800,200]丙
        """.trimIndent())
        val timeline = LyricPlaybackTimeline(lines)
        assertEquals(0.0, timeline.advance, 0.0)
        assertEquals(LyricPlaybackPosition(-1, emptySet(), 1.0), timeline.position(.999))
        assertEquals(LyricPlaybackPosition(1, setOf(0, 1), 2.0), timeline.position(1.6))
        assertEquals(LyricPlaybackPosition(0, setOf(0), 3.4), timeline.position(2.0))
        assertEquals(LyricPlaybackPosition(1, setOf(1), 3.8), timeline.position(3.4))
        assertEquals(LyricPlaybackPosition(2, setOf(2), null), timeline.position(4.0))
        assertEquals(-1.8, timeline.timedWordGap(0, 1)!!, .000001)
    }

    @Test
    fun lineOnlyLyricsLeadTheMediaClockByTwoHundredMilliseconds() {
        val timeline = LyricPlaybackTimeline(listOf(LyricLine(1_000, "一"), LyricLine(2_000, "二")))
        assertEquals(-1, timeline.position(.7999).focus)
        assertEquals(0, timeline.position(.8).focus)
        assertEquals(.4, timeline.timeUntilFollowingLine(0, 1.0, 2.0)!!, .000001)
        assertEquals(1, timeline.position(1.8).focus)
        assertEquals(0, timeline.position(1.6).focus)
        assertNull(timeline.timeUntilFollowingLine(0, 1.0, 0.0))
    }

    @Test
    fun clockSlewsGoodSamplesAndSnapsEvenAShortExplicitSeek() {
        val start = LyricPlaybackClock().resample(2.0, 1.0, 10.0, 0, discontinuity = true)
        assertEquals(2.2, start.position(200_000_000), .000001)
        val jitter = start.resample(2.18, 1.0, 10.0, 200_000_000, discontinuity = false)
        assertEquals(2.1984, jitter.position(200_000_000), .000001)
        val seek = jitter.resample(2.12, 1.0, 10.0, 216_000_000, discontinuity = true)
        assertEquals(start.revision + 1, seek.revision)
        assertEquals(2.12, seek.position(216_000_000), .000001)
        val shortSample = seek.resample(2.07, 1.0, 10.0, 217_000_000, discontinuity = false)
        assertTrue(shortSample.position(217_000_000) > seek.position(216_000_000))
    }

    @Test
    fun clockPausesDuringBufferingAndUsesTheEffectiveMediaRate() {
        val buffered = LyricPlaybackClock().resample(7.0, 0.0, 10.0, 1_000_000_000, false)
        assertEquals(7.0, buffered.position(2_000_000_000), .000001)
        val resumed = buffered.resample(7.0, 2.0, 10.0, 2_000_000_000, false)
        assertEquals(9.0, resumed.position(3_000_000_000), .000001)
        assertEquals(10.0, resumed.position(4_000_000_000), .000001)
        val jump = resumed.resample(1.0, 2.0, 10.0, 4_000_000_000, false)
        assertEquals(1.0, jump.position(4_000_000_000), .000001)
    }

    @Test
    fun cascadeCarriesPreviousOffsetsAndFitsTheNextLyricBoundary() {
        val spring = LyricFollowSpring.LineChange
        assertEquals(.680964774, spring.duration, .000001)
        assertEquals(0f, spring.progress(0.0), 0f)
        assertEquals(1f, spring.progress(1.0), 0f)
        assertTrue(LyricFollowSpring.timedWord(.2).duration < LyricFollowSpring.timedWord(.75).duration)
        val forward = LyricCascade(100f, listOf(0, 1, 2, 3), spring, .4) { 0f }
        assertEquals(.32, forward.duration, .000001)
        assertEquals(0f, forward.offset(0, .5f), 0f)
        assertTrue(forward.offset(3, .5f) > forward.offset(2, .5f))
        assertEquals(0f, forward.offset(3, 1f), 0f)
        val backward = LyricCascade(-100f, listOf(3, 2, 1, 0), spring, null) { forward.offset(it, .5f) }
        assertEquals(forward.offset(3, .5f), backward.offset(3, 0f), 0f)
        assertTrue(backward.offset(0, .5f) < 0f)
        assertTrue(-backward.offset(0, .5f) < forward.offset(3, .5f))
        assertEquals(0f, backward.offset(0, 1f), 0f)
    }

    @Test
    fun rowAppearanceUsesOriginalDistanceAndBrowsingValues() {
        assertEquals(LyricRowAppearance(1f, 0f, 1f), LyricRowAppearance.resolve(0, true, false, false, false))
        assertEquals(LyricRowAppearance(.72f, 0f, 1f), LyricRowAppearance.resolve(2, false, true, false, false))
        assertEquals(LyricRowAppearance(.30f, 3.5f, .98f), LyricRowAppearance.resolve(-12, false, false, false, false))
        val following = LyricRowAppearance.resolve(1, false, false, false, false)
        assertEquals(.525f, following.alpha, .000001f)
        assertEquals(.65f, following.blur, .000001f)
        assertEquals(1f, LyricRowAppearance.resolve(8, false, false, true, false).alpha, 0f)
    }

    @Test
    fun controlsHideAtTwoHundredPointsAndRevealWhenTheReaderScrollsBack() {
        val tracker = LyricScrollVisibility()
        tracker.begin(true)
        assertNull(tracker.update(120f, 200f))
        assertNull(tracker.update(-5f, 200f))
        assertNull(tracker.update(199f, 200f))
        assertFalse(tracker.update(1f, 200f)!!)
        assertNull(tracker.update(0f, 200f))
        assertTrue(tracker.update(-1f, 200f)!!)
    }

    private fun glyph(text: String, milliseconds: Long) =
        KaraokeTiming.glyphs(LyricLine(0, text, syllables = listOf(LyricSyllable(0, milliseconds, text)))).single()
}
