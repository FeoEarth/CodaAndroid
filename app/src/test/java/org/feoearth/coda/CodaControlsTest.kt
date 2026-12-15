// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class CodaControlsTest {
    @Test fun qualityLabelsAndTapTargetsUseIdenticalCentresAtBothDensitiesAndInRtl() {
        val stops = playbackQualityStops.indices
        val scale = SliderScale(stops, 1)
        for (width in listOf(229, 263, 574, 899)) {
            for (rtl in listOf(false, true)) {
                val axis = SliderAxis(width, stops.count(), 16, 34, rtl)
                for (index in stops) {
                    val center = axis.x(scale.fraction(index)).roundToInt()
                    assertTrue(center in 16..width - 16)
                    assertEquals(index, scale.at(axis.fraction(center.toFloat())))
                    assertEquals(width.toFloat(), center + axis.x(scale.fraction(stops.last - index)), .51f)
                }
                assertEquals(if (rtl) stops.last else 0, scale.at(axis.fraction(-9f)))
                assertEquals(if (rtl) 0 else stops.last, scale.at(axis.fraction(width + 9f)))
            }
        }
    }

    @Test fun mediaStepsRespectTheRouteAndDontQuantizeTheFinger() {
        val route = MediaVolume(4, 2, 10, fixed = false)
        assertTrue(route.adjustable)
        assertEquals(.25f, route.fraction, 0f)
        assertEquals(2, route.at(-1f))
        assertEquals(10, route.at(1.1f))
        assertEquals(5, route.at(.37f))
        val slider = PlayerSliderState()
        slider.move(.37f)
        val changed = route.copy(level = 8)
        assertEquals(.37f, slider.position(changed.fraction), 0f)
        slider.release()
        assertEquals(.37f, slider.position(changed.fraction), 0f)
        slider.clear()
        assertEquals(.75f, slider.position(changed.fraction), 0f)
        assertTrue(!route.copy(fixed = true).adjustable)
        assertTrue(!route.copy(minimum = 10).adjustable)
    }

    @Test fun offsetSnapsToBothSidesOfZeroAndStaysInRange() {
        val scale = SliderScale(-5000..5000, 100)
        assertEquals(100, scale.intervals)
        assertEquals(-5000, scale.nearest(-7000f))
        assertEquals(-100, scale.nearest(-51f))
        assertEquals(0, scale.nearest(-49f))
        assertEquals(0, scale.nearest(49f))
        assertEquals(100, scale.nearest(51f))
        assertEquals(5000, scale.nearest(7000f))
        for (value in scale.range step scale.step) assertEquals(value, scale.at(scale.fraction(value)))
    }

    @Test fun qualityStopsRepresentStoredHighestWithoutMisreportingSpecialTiers() {
        for (tier in AudioQuality.entries) {
            assertEquals(6, PlaybackQualityTarget(tier, highest = true).stopIndex())
            val target = PlaybackQualityTarget(tier)
            if (tier == AudioQuality.Effect || tier == AudioQuality.Spatial) assertNull(target.stopIndex())
            else assertEquals(target, playbackQualityStops[requireNotNull(target.stopIndex())].target)
        }
    }

    @Test fun segmentedDraggingUsesTheVisualDirectionAndClampsOutsideTheTrack() {
        val positions = listOf(-1f, 0f, 50f, 100f, 168f, 249f, 251f)
        assertEquals(listOf(0, 0, 0, 1, 2, 2, 2), positions.map { segmentAt(it, 250, 3, false) })
        assertEquals(listOf(2, 2, 2, 1, 0, 0, 0), positions.map { segmentAt(it, 250, 3, true) })
    }
}
