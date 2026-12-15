package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression coverage for the policy fed by GlassController.sampleFrame(). */
class GlassPerformanceRegressionTest {
    private val budget = 16_666_667L

    @Test
    fun frameCauseSeparatesRenderPressureCpuBlockingAndUnrelatedLateFrames() {
        assertEquals(GlassFrameCause.RenderPressure,
            classifyGlassFrame(budget * 2, budget, budget, 0L))
        assertEquals(GlassFrameCause.CpuBlocking,
            classifyGlassFrame(budget * 2, budget, 0L, budget))
        assertEquals(GlassFrameCause.Other,
            classifyGlassFrame(budget * 2, budget, 0L, 0L))
        assertEquals(GlassFrameCause.OnTime,
            classifyGlassFrame(budget, budget, budget, budget))
    }

    @Test
    fun inlineMenuAndSubmenuSetupBurstsKeepTheCurrentMaterial() {
        for (tier in GlassTier.entries) {
            val timeline = Frames(GlassPerformance(tier))
            repeat(8) {
                // Same-window menus have no FIRST_DRAW_FRAME flag. Cover the old
                // four-frame trigger, a submenu switch and normal rendering between opens.
                repeat(4) { timeline.frame(duration = budget * 2, renderWork = budget) }
                repeat(2) { timeline.frame() }
                repeat(2) { timeline.frame(duration = budget * 2, renderWork = budget) }
                timeline.run(1_000L, duration = budget / 2)
            }
            assertEquals(tier, timeline.policy.preferred)
            assertEquals(tier, timeline.policy.stable)
        }
    }

    @Test
    fun cpuBlockingAndOtherApplicationWorkDoNotTriggerGlassDowngrade() {
        val blocked = Frames()
        blocked.run(30_000L, duration = budget * 2, cpuBlocking = budget)
        assertEquals(GlassTier.Full, blocked.policy.preferred)

        val unrelated = Frames()
        unrelated.run(30_000L, duration = budget * 2)
        assertEquals(GlassTier.Full, unrelated.policy.preferred)
    }

    @Test
    fun sustainedRenderPipelinePressureLowersOnlyOneTierAtATime() {
        val timeline = Frames()
        timeline.run(12_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)

        // The policy does not bank poor windows during its cooldown. It requires fresh sustained
        // evidence after the deadline before allowing a second step.
        timeline.run(24_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(8_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Blur, timeline.policy.preferred)
    }

    @Test
    fun dialogHandoffsSeparateSamplesButSustainedPressureStillLowersQuality() {
        val timeline = Frames()
        repeat(4) {
            timeline.policy.interrupt() // A new dialog or a return to the activity.
            timeline.frame(duration = budget * 3, renderWork = budget, firstDraw = true)
            timeline.run(2_500L, duration = budget * 2, renderWork = budget)
            assertEquals(GlassTier.Full, timeline.policy.preferred)
        }
        timeline.run(5_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.policy.interrupt()
        timeline.frame(duration = budget * 3, renderWork = budget, firstDraw = true)
        timeline.run(10_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
    }

    @Test
    fun recoveryWaitsForCooldownAndGoodWindowsWhileManualAndCompatibilityChoicesRemain() {
        val timeline = Frames()
        timeline.run(12_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(10_000L, duration = budget / 2)
        assertEquals(GlassTier.Reduced, timeline.policy.preferred)
        timeline.run(55_000L, duration = budget / 2)
        assertEquals(GlassTier.Full, timeline.policy.preferred)
        assertTrue(timeline.policy.stable == GlassTier.Full || timeline.policy.stable == GlassTier.Reduced)

        val off = Frames()
        off.run(30_000L, duration = budget * 2, renderWork = budget, mode = GlassMode.Off)
        assertEquals(GlassTier.Full, off.policy.preferred)

        val capped = Frames(cap = GlassTier.Haze)
        capped.run(30_000L, duration = budget * 2, renderWork = budget)
        assertEquals(GlassTier.Full, capped.policy.preferred)
        assertEquals(GlassTier.Haze, capped.policy.preferred.atMost(GlassTier.Haze))

        val manual = Frames(mode = GlassMode.On)
        manual.run(12_000L, duration = (budget * 105) / 100, renderWork = budget)
        assertEquals(GlassTier.Full, manual.policy.preferred)
    }

    private inner class Frames(
        val policy: GlassPerformance = GlassPerformance(GlassTier.Full),
        private val cap: GlassTier = GlassTier.Full,
        private val mode: GlassMode = GlassMode.Auto,
    ) {
        var time = 100L
            private set

        fun frame(
            duration: Long = budget / 2,
            renderWork: Long = 0L,
            cpuBlocking: Long = 0L,
            firstDraw: Boolean = false,
            mode: GlassMode = this.mode,
        ) {
            policy.frame(time, duration, budget, renderWork, cpuBlocking, cap, mode, firstDraw)
            time += budget / 1_000_000L
        }

        fun run(
            millis: Long,
            duration: Long,
            renderWork: Long = 0L,
            cpuBlocking: Long = 0L,
            mode: GlassMode = this.mode,
        ) {
            val end = time + millis
            while (time < end) frame(duration, renderWork, cpuBlocking, mode = mode)
        }
    }
}
