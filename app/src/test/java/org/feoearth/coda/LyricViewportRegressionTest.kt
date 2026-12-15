// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricViewportRegressionTest {
    @Test fun focusRemainsAboveTheControlFadeInBothLandscapeStates() {
        for ((w, h) in listOf(690 to 320, 780 to 360, 800 to 390, 980 to 430)) {
            val plan = PhoneLandscapePlayerPlan(w.dp, h.dp)
            val viewport = plan.contentHeight
            fun focus(hidden: Boolean) = lyricViewportPadding(viewport, plan.lyricInsets(hidden)).calculateTopPadding()
            assertEquals(focus(false), focus(true))
            for (hidden in listOf(true, false)) {
                val end = ((viewport - plan.lyricInsets(hidden).visible) / viewport).coerceIn(.12f, 1f)
                val fade = minOf(.10f, end * .2f)
                assertTrue("anchor $w x $h / $hidden", focus(hidden) / viewport in fade..(end - fade))
            }
        }
    }

    @Test fun timedReadingsAndTranslationsKeepTheMainInkAndLineClock() {
        val lead = phrase(1000, 1800, "风")
        val extra = lead.copy(translation = "Wind", romanization = "feng",
            romanizationSyllables = listOf(LyricSyllable(1010, 1600, "feng")))
        val glyphs = KaraokeTiming.glyphs(lead)
        val combined = LyricInkTiming(extra, true, glyphs)
        assertTrue(combined.readings.isNotEmpty())
        assertSame(glyphs, combined.glyphs)
        assertEquals(listOf(lead), lyricBody(listOf(extra)))
        val plain = extra.copy(syllables = emptyList())
        assertEquals(.2, LyricPlaybackTimeline(listOf(plain)).advance, 0.0)
        assertTrue(LyricInkTiming(extra, false).readings.isEmpty())
        assertEquals(0.0, LyricPlaybackTimeline(listOf(extra)).advance, 0.0)
    }

    @Test fun sharedFrameStaysContinuousOnResamplingRotationPauseAndShortSeeks() {
        val timeline = LyricPlaybackTimeline(listOf(phrase(1000, 3000, "长"),
            LyricLine(4000, "逐行"), phrase(5000, 90, "短"), phrase(5090, 1500, "尾")))
        for (hz in listOf(60L, 120L)) {
            var clock = LyricPlaybackClock().resample(1.0, 1.0, 20.0, 0, true, "one")
            var frame = LyricFrame(timeline, clock, 0, 0)
            val visited = mutableSetOf<Int>()
            for (n in 1..(hz * 6)) {
                val now = n * 1_000_000_000L / hz
                val previous = frame.inkTime
                if (n % (hz * 13 / 10) == 0L) {
                    clock = clock.resample(clock.position(now) - .18, 1.0, 20.0, now, false)
                }
                if (n == hz * 2) frame = LyricFrame(timeline, clock, 0, now)
                frame.sample(clock, 0, now)
                assertTrue("jump $hz/$n", frame.inkTime - previous in 0.0..1.01 / hz)
                assertEquals(timeline.position(frame.inkTime).focus, frame.cursor.focus)
                visited.add(frame.cursor.focus)
            }
            assertEquals(setOf(0, 1, 2, 3), visited)
            val frozen = frame.inkTime
            val paused = clock.resample(frozen, 0.0, 20.0, 6_000_000_000L, false)
            frame.sample(paused, 0, 7_000_000_000L)
            assertEquals(frozen, frame.inkTime, 0.0)
            val resume = paused.resample(frozen, 1.0, 20.0, 7_000_000_000L, false)
            frame.sample(resume, 0, 7_100_000_000L)
            val seek = resume.resample(frozen + .02, 1.0, 20.0, 7_100_000_000L, true)
            frame.sample(seek, 0, 7_100_000_000L)
            assertEquals(frozen + .02, frame.inkTime, 1e-9)
            frame.sample(seek, -80, 7_100_000_000L)
            assertEquals(frozen - .06, frame.inkTime, 1e-9)
        }
    }

    @Test fun measuredAndRewrappedRowsContinueFollowingWithoutCancellingOnEveryFrame() {
        val history = LyricFollowHistory()
        val first = LyricFollowRequest(2, 3, 0, null, false, layout = Any())
        assertFalse(history.update(first)!!.animated)
        val measured = first.copy(anchor = 30)
        assertTrue(history.update(measured)!!.animated)
        repeat(120) { assertNull(history.update(measured)) }
        assertTrue(history.update(measured.copy(anchor = 84))!!.animated)
        assertTrue(history.update(measured.copy(layout = Any()))!!.animated)
        assertNull(history.update(measured.copy(browsing = true))!!.target)
        assertNull(history.update(measured.copy(browsing = true, anchor = 66)))
    }

    private val secondary = LyricAgent("b", "B", group = false, flipped = true)

    @Test fun scrollBudgetTracksFocusChangesIncludingEarlyReturnToTheLongerLead() {
        val timeline = LyricPlaybackTimeline(listOf(
            phrase(1000, 4000, "主"),
            phrase(1200, 3500, "副").copy(agent = secondary),
            phrase(2000, 300, "短"),
            phrase(6000, 800, "尾"),
        ))
        assertEquals(1.2, timeline.position(1.0).nextTransition!!, 1e-9)
        assertEquals(.5, timeline.timeUntilFollowingLine(0, 1.0, 2.0)!!, 1e-9)
        assertEquals(setOf(0, 1, 2), timeline.position(2.1).active)
        assertEquals(.1, timeline.timeUntilFollowingLine(2, 2.1, 2.0)!!, 1e-9)
        assertEquals(0, timeline.position(2.3).focus)
        assertEquals(0.0, timeline.timeUntilFollowingLine(2, 2.3, 1.0)!!, 0.0)
        assertNull(timeline.timeUntilFollowingLine(0, 2.3, 0.0))
        assertNull(timeline.timeUntilFollowingLine(3, 6.2, 1.0))
    }

    @Test fun simultaneousMixedTimingRetainsProviderOrderAndHarmonyKeepsItsSoloist() {
        val timeline = LyricPlaybackTimeline(listOf(
            LyricLine(1000, "甲"),
            phrase(1000, 600, "乙"),
            phrase(3000, 2000, "伴").copy(background = true),
            phrase(3000, 500, "丙").copy(agent = secondary),
        ))
        assertEquals(1, timeline.position(1.1).focus)
        assertEquals(0, timeline.position(1.6).focus)
        assertEquals(3, timeline.position(3.1).focus)
        assertEquals(setOf(2), timeline.position(3.5).active)
        assertEquals(3, timeline.position(3.5).focus)
        assertEquals(3, timeline.position(4.9).focus)
    }

    @Test fun exactLineOffsetDoesNotMissTheBoundaryByOneFrame() {
        val timeline = LyricPlaybackTimeline(listOf(LyricLine(900, "甲"), LyricLine(1000, "乙")))
        assertEquals(-1, timeline.position(.699999).focus)
        assertEquals(0, timeline.position(.7).focus)
        assertEquals(1, timeline.position(.8).focus)
    }

    @Test fun pauseRateChangeAndAutoMixPromotionReplaceTheAnchorWithoutSlewing() {
        val first = LyricPlaybackClock().resample(3.0, 1.0, 100.0, 0L, false, "deck-a")
        val faster = first.resample(3.08, 2.0, 100.0, 100_000_000L, false)
        assertEquals(3.28, faster.position(200_000_000L), 1e-9)
        val paused = faster.resample(3.26, 0.0, 100.0, 200_000_000L, false)
        assertEquals(3.26, paused.position(5_000_000_000L), 0.0)
        val resumed = paused.resample(3.26, 1.0, 100.0, 5_000_000_000L, false)
        val promoted = resumed.resample(3.4, 1.0, 20.0, 5_100_000_000L, false, "deck-b")
        assertEquals(3.4, promoted.position(5_100_000_000L), 0.0)
        assertEquals(first.revision + 1, promoted.revision)
        assertSame(promoted, promoted.resample(5.0, 1.0, 100.0, 5_050_000_000L, true, "deck-a"))
    }

    @Test fun visibleRowsBeforeTheOriginDoNotDelayTheDestination() {
        val spring = LyricFollowSpring.LineChange
        val movement = LyricCascade(120f, (1..6).toList(), spring, null, origin = 4) { 0f }
        assertEquals(spring.duration + .05, movement.duration, 1e-9)
        assertEquals(0f, movement.offset(5, .5f), 0f)
        assertTrue(movement.offset(6, .5f) > 0f)
        assertEquals(0f, movement.offset(6, 1f), 0f)
    }

    @Test fun browsingSurvivesResizeAndResyncButAnExplicitJumpRestoresTheNewLine() {
        val history = LyricFollowHistory()
        val browsing = LyricFollowRequest(4, 1, 0L, null, true)
        assertNull(history.update(browsing)!!.target)
        assertNull(history.update(browsing.copy(revision = 2)))
        assertNull(history.update(browsing.copy(index = 5, revision = 2)))
        val jump = browsing.copy(index = 40, revision = 3)
        assertEquals(LyricFollowStep(40), history.update(jump))
        assertNull(history.update(jump.copy(browsing = false)))
        assertEquals(LyricFollowStep(41, 40, animated = true),
            history.update(jump.copy(index = 41, browsing = false)))
    }

    @Test fun resumeAfterReadingAndRepeatedTapsDoNotRestartOnAcknowledgement() {
        val history = LyricFollowHistory()
        val request = LyricFollowRequest(3, 10, 0L, null, false)
        assertFalse(history.update(request)!!.animated)
        assertNull(history.update(request.copy(browsing = true))!!.target)
        assertTrue(history.update(request)!!.animated)
        val tap = request.copy(index = 7, revision = 11, tap = LyricSeekFeedback(7, 11))
        assertTrue(history.update(tap)!!.manual)
        assertTrue(history.update(tap.copy(tap = LyricSeekFeedback(7, 11)))!!.manual)
        assertNull(history.update(tap.copy(tap = null)))
        assertNull(history.update(tap.copy(tap = null, revision = 12)))
        assertNull(history.update(null)!!.target)
        assertFalse(history.update(request)!!.animated)
    }

    @Test fun freshGestureResetsDistanceAndHonorsExternallyHiddenControls() {
        val tracker = LyricScrollVisibility()
        tracker.begin(true)
        assertNull(tracker.update(175f, 200f))
        tracker.begin(true)
        assertNull(tracker.update(30f, 200f))
        assertFalse(tracker.update(170f, 200f)!!)
        tracker.begin(false)
        assertNull(tracker.update(Float.NaN, 200f))
        assertTrue(tracker.update(-1f, 200f)!!)
    }

    private fun phrase(time: Long, duration: Long, text: String) =
        LyricLine(time, text, duration = duration, syllables = listOf(LyricSyllable(time, duration, text)))
}
