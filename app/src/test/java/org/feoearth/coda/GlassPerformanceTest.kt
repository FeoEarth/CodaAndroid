package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class GlassPerformanceTest {
    @Test fun platformCeilingsRespectApiAndGpuCapabilities() {
        assertEquals(GlassTier.Haze, glassPlatformTier(26, hardware = true, blur = false, shader = false))
        assertEquals(GlassTier.Haze, glassPlatformTier(30, hardware = true, blur = false, shader = false))
        assertEquals(GlassTier.Blur, glassPlatformTier(31, hardware = true, blur = true, shader = false))
        assertEquals(GlassTier.Blur, glassPlatformTier(32, hardware = true, blur = true, shader = true))
        assertEquals(GlassTier.Blur, glassPlatformTier(33, hardware = true, blur = true, shader = false))
        assertEquals(GlassTier.Full, glassPlatformTier(33, hardware = true, blur = true, shader = true))
        assertEquals(GlassTier.Translucent, glassPlatformTier(35, hardware = false, blur = true, shader = true))
    }

    @Test fun sustainedGpuPressureLowersOneLevelAndRecoveryWaitsForCooldown() {
        val timeline = Frames()
        timeline.run(2_500, lateEverySecond = true)
        assertEquals(GlassTier.Full, timeline.policy.preferred)
        timeline.run(4_000, lateEverySecond = true)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(11_000)
        assertEquals(GlassTier.Reduced, timeline.policy.stable)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(20_000)
        assertEquals(GlassTier.Full, timeline.policy.preferred)
    }

    @Test fun sustainedCpuBlockingDoesNotCountAsGlassRenderingPressure() {
        val timeline = Frames()
        timeline.run(12_000, lateEverySecond = true, cpuOnly = true)
        assertEquals(GlassTier.Full, timeline.policy.preferred)
    }

    @Test fun firstDrawAndCpuBoundPopupInitializationDoNotOverreact() {
        val firstDraw = GlassPerformance(GlassTier.Full)
        firstDraw.frame(100L, 2_000_000L, 1_000_000L, 900_000L, 0L, GlassTier.Full, GlassMode.Auto, firstDraw = true)
        assertEquals(GlassTier.Full, firstDraw.preferred)

        val popup = GlassPerformance(GlassTier.Full)
        repeat(4) { index ->
            popup.frame(100L + index * 16L, 1_500_000L, 1_000_000L, 200_000L, 800_000L,
                GlassTier.Full, GlassMode.Auto, firstDraw = index == 0)
        }
        assertEquals("CPU blocking during popup setup is not attributed to glass rendering",
            GlassTier.Full, popup.preferred)
    }

    @Test fun isolatedInitializationSpikeAndManualModeDoNotOverreact() {
        val isolated = GlassPerformance(GlassTier.Full)
        isolated.frame(100L, 1_500_000L, 1_000_000L, 200_000L, 800_000L, GlassTier.Full, GlassMode.Auto)
        repeat(11) { index ->
            isolated.frame(116L + index * 16L, 700_000L, 1_000_000L, 200_000L, 100_000L,
                GlassTier.Full, GlassMode.Auto)
        }
        assertEquals(GlassTier.Full, isolated.preferred)

        val manual = GlassPerformance(GlassTier.Full)
        repeat(4) { index ->
            manual.frame(100L + index * 16L, 1_500_000L, 1_000_000L, 200_000L, 800_000L,
                GlassTier.Full, GlassMode.On, firstDraw = index == 0)
        }
        assertEquals(GlassTier.Full, manual.preferred)
    }

    @Test fun manualModeNeedsSevereEvidenceAndDoesNotOverwriteAutoProfile() {
        val timeline = Frames(mode = GlassMode.On, budget = 8_333_333L)
        timeline.run(9_000, lateEverySecond = true)
        assertEquals(GlassTier.Full, timeline.policy.preferred)
        timeline.run(8_000, alwaysLate = true)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(18_000)
        assertEquals(GlassTier.Full, timeline.policy.stable)
    }

    @Test fun samplingRespectsOffModeAndTemporaryHardwareLimits() {
        val disabled = Frames(mode = GlassMode.Off)
        disabled.run(30_000, alwaysLate = true)
        assertEquals(GlassTier.Full, disabled.policy.preferred)
        val limited = Frames(cap = GlassTier.Haze)
        limited.run(30_000, alwaysLate = true)
        assertEquals(GlassTier.Full, limited.policy.preferred)
        assertEquals(GlassTier.Haze, limited.policy.preferred.atMost(GlassTier.Haze))
    }

    private class Frames(
        private val mode: GlassMode = GlassMode.Auto,
        private val budget: Long = 16_666_667L,
        private val cap: GlassTier = GlassTier.Full,
    ) {
        val policy = GlassPerformance(GlassTier.Full)
        private var time = 100L

        fun gap(millis: Long) { time += millis }

        fun run(millis: Long, lateEverySecond: Boolean = false, alwaysLate: Boolean = false, cpuOnly: Boolean = false) {
            val interval = budget / 1_000_000L
            val end = time + millis
            var index = 0
            while (time < end) {
                val late = alwaysLate || lateEverySecond && index % 2 == 0
                policy.frame(time, if (late) budget * 2 else budget / 2, budget,
                    if (late && !cpuOnly) budget else budget / 4, if (late && cpuOnly) budget else 0L, cap, mode)
                time += interval
                index++
            }
        }
    }
}
