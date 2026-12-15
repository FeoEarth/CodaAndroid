package org.feoearth.coda

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSharedMotionTest {
    // The reference animation uses smoothstep on the absolute open fraction for the two shells.
    // A quarter of a fade must reach 5/32, even when playing the transition backwards.
    @Test
    fun endpointFadesKeepTheOriginalWindowsAndEasing() {
        fun fade(start: Float, end: Float, alpha: (PlayerSharedFrame) -> Float) {
            val expected = listOf(0f, .15625f, .5f, .84375f, 1f)
            for (i in expected.indices) {
                val frame = PlayerSharedFrame(start + (end - start) * i / 4f)
                assertEquals(expected[i], alpha(frame), .00001f)
            }
        }
        fade(.04f, .51f) { 1f - it.miniContentAlpha }
        fade(.04f, .55f) { 1f - it.desktopDockAlpha }
        fade(.13f, .71f) { it.backgroundAlpha(hasDock = true) }
        for (style in PlayerMotionStyle.entries) {
            fade(if (style == PlayerMotionStyle.PhonePortrait) .48f else .56f, .95f) {
                it.contentAlpha(hasDock = true, style)
            }
            val detached = PlayerSharedFrame(.33f)
            assertEquals(.33f, detached.contentAlpha(hasDock = false, style), 0f)
            assertEquals(.33f, detached.backgroundAlpha(hasDock = false), 0f)
        }
    }

    @Test
    fun cornersAndGlassOverlapFollowTheShellInBothDirections() {
        fun radius(progress: Float) = PlayerSharedFrame(progress).cornerRadius(26f, 36f)
        assertEquals(26f, radius(.20f), .00001f)
        assertEquals(31f, radius(.425f), .00001f)
        assertEquals(36f, radius(.65f), .00001f)
        assertEquals(18f, radius(.825f), .00001f)
        assertEquals(0f, radius(1f), .00001f)
        val overlap = PlayerSharedFrame(.715f)
        assertEquals(1f, overlap.backgroundAlpha(hasDock = true), 0f)
        assertTrue(overlap.glassVisible)
        assertFalse(PlayerSharedFrame(.72f).glassVisible)
    }

    @Test
    fun pullingFromEitherEndCanReverseBeforeReleaseWithoutChangingAxes() {
        assertEquals(.5f, playerPullFraction(0f, -300f, 600f), .00001f)
        assertEquals(.5f, playerPullFraction(1f, 300f, 600f), .00001f)
        assertEquals(.35f, playerPullFraction(.5f, 90f, 600f), .00001f)
        assertEquals(.65f, playerPullFraction(.5f, -90f, 600f), .00001f)
        assertTrue(playerPullFraction(.5f, -900f, 0f) < 1f)
        assertTrue(playerPullFraction(.5f, 900f, 0f) > 0f)
    }

    @Test
    fun aRequestAgainstTheCurrentEndpointStillInterruptsAnActivePull() {
        assertFalse(playerRequestIsRedundant(
            open = true, targetOpen = true, reduceMotion = false, reduced = false, dragging = true,
        ))
        assertTrue(playerRequestIsRedundant(
            open = true, targetOpen = true, reduceMotion = false, reduced = false, dragging = false,
        ))
        assertFalse(playerRequestIsRedundant(
            open = true, targetOpen = true, reduceMotion = true, reduced = false, dragging = false,
        ))
    }

    @Test
    fun reversingAPullUsesTheSameAbsoluteAxis() {
        val opened = playerPullFraction(0f, -384f, 600f)
        val reversed = playerPullFraction(opened, 180f, 600f)
        assertEquals(.34f, reversed, .00001f)
        assertEquals(opened, playerPullFraction(reversed, -180f, 600f), .00001f)
    }

    @Test
    fun aCommittedCloseDeceleratesMonotonicallyAndLandsExactly() {
        val spring = PlayerSettle(PlayerSharedFrame(.7f), open = false, velocity = -1.2f)
        val samples = (0..100).map { spring.frame(spring.durationNanos * it / 100) }
        assertEquals(PlayerSharedFrame(.7f), samples.first())
        assertEquals(PlayerSharedFrame(0f), samples.last())
        assertTrue(samples.zipWithNext().all { (previous, next) -> previous.open >= next.open })
    }

    @Test
    fun reopeningMidCloseStartsAtTheRenderedFrame() {
        val close = PlayerSettle(PlayerSharedFrame(1f), open = false, velocity = 0f)
        val at = close.durationNanos * 60 / 100
        val interrupted = close.frame(at)
        val reopen = PlayerSettle(interrupted, open = true, velocity = close.velocity(at))
        assertEquals(interrupted, reopen.frame(0L))
        val next = reopen.frame(8_333_333L)
        assertTrue(next.open > interrupted.open)
        assertEquals(PlayerSharedFrame(1f), reopen.frame(reopen.durationNanos))
    }

    @Test
    fun releaseAndCancellationPreserveTheFingersVelocity() {
        val start = PlayerSharedFrame(.76f)
        val fling = PlayerSettle(start, open = false, velocity = -2f)
        val slow = PlayerSettle(start, open = false, velocity = 0f)
        assertTrue(fling.frame(8_333_333L).open < slow.frame(8_333_333L).open)
        val cancelled = PlayerSettle(start, open = true, velocity = -2f, returningFromPull = true)
        assertTrue(cancelled.frame(8_333_333L).open < start.open)
        assertTrue(cancelled.frame(cancelled.durationNanos / 2).open > start.open)
        assertEquals(PlayerSharedFrame(1f), cancelled.frame(cancelled.durationNanos))
    }

    @Test
    fun theDockMustBelongToTheCurrentWindowAndDismissalUsesSignedVelocity() {
        val window = IntSize(1280, 800)
        val anchor = PlayerDockAnchor(Rect(240f, 708f, 1260f, 772f), window)
        assertTrue(anchor.fits(window))
        assertFalse(anchor.fits(IntSize(800, 1280)))
        assertTrue(playerDismisses(80f, 700f, 1f))
        assertFalse(playerDismisses(80f, -700f, 1f))
        assertTrue(playerDismisses(111f, 0f, 1f))
    }

    @Test
    fun theFoldedAndUnfoldedWindowSelectTheCorrectCodaPresentation() {
        fun style(width: Int, height: Int, tablet: Boolean, desktop: Boolean = false): PlayerMotionStyle {
            val layout = NowPlayingLayout.forWindow(width.dp, height.dp, tablet)
            return PlayerMotionStyle.forWindow(layout, width.dp, height.dp, desktop)
        }
        assertEquals(PlayerMotionStyle.PhonePortrait, style(390, 844, false))
        assertEquals(PlayerMotionStyle.PhoneLandscape, style(844, 390, false))
        assertEquals(PlayerMotionStyle.Pad, style(820, 1080, true))
        assertEquals(PlayerMotionStyle.Pad, style(1080, 820, true))
        assertEquals(PlayerMotionStyle.Desktop, style(1400, 960, true))
        assertEquals(PlayerMotionStyle.Desktop, style(900, 680, true, desktop = true))
    }

    @Test
    fun desktopClipsTheFixedViewportToTheMeasuredDock() {
        val size = Size(1480f, 960f)
        val dock = Rect(350f, 880f, 1450f, 944f)
        val settled = playerZoomPose(0f, size, dock)
        assertEquals(dock.width, size.width * settled.scale, .001f)
        assertEquals(dock.height, settled.maskHeight * settled.scale, .001f)
        assertEquals(dock.center.x, size.width / 2 + settled.offset.x, .001f)
        assertEquals(dock.center.y, size.height / 2 + settled.offset.y, .001f)
        val expanded = playerZoomPose(1f, size, dock)
        assertEquals(1f, expanded.scale, 0f)
        assertEquals(size.height, expanded.maskHeight, 0f)
    }
}
