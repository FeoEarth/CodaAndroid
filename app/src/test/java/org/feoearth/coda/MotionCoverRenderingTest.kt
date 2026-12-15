package org.feoearth.coda

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionCoverRenderingTest {
    @Test fun bottomStripIsAveragedAndDarkColorsAreUnchanged() {
        assertEquals(Color(0xff102030), readableMotionColor(intArrayOf(0xff002040.toInt(), 0xff202020.toInt())))
        assertEquals(Color.Black, readableMotionColor(intArrayOf(0)))
    }

    @Test fun whiteTextKeepsFiveToOneContrastEvenOnSaturatedFrames() {
        for (red in 0..255 step 17) for (green in 0..255 step 17) for (blue in 0..255 step 17) {
            val base = readableMotionColor(intArrayOf((red shl 16) or (green shl 8) or blue))
            assertTrue(base.luminance() <= .16f)
        }
        val gray = readableMotionColor(intArrayOf(-1))
        assertTrue(gray.luminance() >= .15f)
        assertEquals(gray.red, gray.green, 0f)
        assertEquals(gray.green, gray.blue, 0f)
    }

    @Test fun coverWaitsForFirstFrameAndPausesBehindPanelsAndDuringDismissal() {
        assertEquals(MotionDisplay.Hidden, motionCoverDisplay(false, true, true, true))
        assertEquals(MotionDisplay.Hidden, motionCoverDisplay(true, false, true, true))
        assertEquals(MotionDisplay.Frozen, motionCoverDisplay(true, true, false, true))
        assertEquals(MotionDisplay.Frozen, motionCoverDisplay(true, true, true, false))
        assertEquals(MotionDisplay.Running, motionCoverDisplay(true, true, true, true))
    }

    @Test fun lifecycleAndPowerConstraintsSuppressTheDecoder() {
        assertTrue(motionCoverAllowed(true, FluidPower(), true))
        assertFalse(motionCoverAllowed(false, FluidPower(), true))
        assertFalse(motionCoverAllowed(true, FluidPower(), false))
        assertFalse(motionCoverAllowed(true, FluidPower(lowPower = true), true))
        assertFalse(motionCoverAllowed(true, FluidPower(overheated = true), true))
        assertFalse(motionCoverAllowed(true, FluidPower(critical = true), true))
    }

    @Test fun sharedArtworkReturnsWhenClosingAndNeverHidesTheDock() {
        assertEquals(1f, stillCoverAlpha(1f, 0f), 0f)
        assertEquals(0f, stillCoverAlpha(1f, 1f), 0f)
        assertEquals(.5f, stillCoverAlpha(.85f, 1f), .001f)
        assertEquals(1f, stillCoverAlpha(0f, 1f), 0f)
    }
}
