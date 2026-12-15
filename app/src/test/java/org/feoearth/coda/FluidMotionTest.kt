package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidMotionTest {
    @Test
    fun flowingAtDifferentRefreshRatesUsesTheSameRealTime() {
        for (rate in intArrayOf(60, 90, 120, 144)) {
            val motion = FluidMotion()
            repeat(rate * 2) { motion.advance(1f / rate, null, flowing = true) }
            assertEquals(2.94, motion.time, .00001)
            assertTrue(motion.atRest)
        }
    }

    @Test
    fun impulsesRiseThroughBothStagesAndPauseHoldsTheFlowClock() {
        val motion = FluidMotion()
        val input = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f)
        motion.advance(1f / 60f, input, .8f, .6f, flowing = true)
        assertTrue(motion.bands[3] in .02f..0.08f)
        assertTrue(motion.bands.indices.filter { it != 3 }.all { motion.bands[it] == 0f })
        assertTrue(motion.pulse in .12f..0.27f)
        val time = motion.time
        repeat(600) { motion.advance(1f / 120f, null, flowing = false) }
        assertEquals(time, motion.time, 0.0)
        assertTrue(motion.atRest)
    }

    @Test
    fun atlasInputBelowTheFloorOrInvalidDoesNotMoveAnyLens() {
        val motion = FluidMotion()
        repeat(120) { motion.advance(1f / 120f, floatArrayOf(Float.NaN, -1f, .12f), flowing = false) }
        assertTrue(motion.bands.all { it == 0f })
        motion.silence()
        assertTrue(motion.atRest)
    }

    @Test
    fun sustainedMissesLowerQualityAndRecoveryRequiresMultipleWindows() {
        val quality = FluidFrameQuality()
        val budget = 8_333_333L
        var now = 1_000_000_000L
        quality.resume(now)
        repeat(30) {
            now += budget * 2
            quality.frame(now, budget * 2, budget, FluidQuality.Shader)
        }
        assertEquals(FluidQuality.Shader, quality.preferred)
        repeat(320) {
            now += budget * 2
            quality.frame(now, budget * 2, budget, FluidQuality.Shader)
        }
        assertEquals(FluidQuality.Mesh, quality.preferred)
        repeat(100) {
            now += budget
            quality.frame(now, budget, budget, FluidQuality.Shader)
        }
        assertEquals(FluidQuality.Mesh, quality.preferred)
        repeat(2400) {
            now += budget
            quality.frame(now, budget, budget, FluidQuality.Shader)
        }
        assertEquals(FluidQuality.Shader, quality.preferred)
    }
}
