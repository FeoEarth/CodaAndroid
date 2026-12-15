// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.pm.ActivityInfo
import android.hardware.SensorManager
import org.junit.Assert.*
import org.junit.Test

class ShakeDetectorTest {
    private val detector = ShakeDetector()
    private fun sample(ms: Long, x: Float = 0f, y: Float = 1f) = detector.update(ms,
        floatArrayOf(x * SensorManager.GRAVITY_EARTH, y * SensorManager.GRAVITY_EARTH, 0f))

    @Test fun twoDistinctJoltsOnlyAndCooldownSurvivesAnActivityRestart() {
        assertFalse(sample(0))
        assertFalse(sample(100, 2f))
        assertFalse(sample(120, 2f))
        assertFalse(sample(140))
        assertTrue(sample(200, -2f))
        assertFalse(sample(250))
        assertFalse(sample(400, 2f))
        val resumed = ShakeDetector(200)
        assertFalse(resumed.update(500, floatArrayOf(0f, 10f, 0f)))
        assertFalse(resumed.update(600, floatArrayOf(20f, 10f, 0f)))
        assertFalse(resumed.update(700, floatArrayOf(0f, 10f, 0f)))
        assertFalse(resumed.update(800, floatArrayOf(-20f, 10f, 0f)))
    }

    @Test fun aNormalTurnIsNotAShakeAndSettlesBeforeUnpinning() {
        val portrait = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        for (i in 0..100) {
            val angle = i * Math.PI / 200
            assertFalse(sample(i * 20L, kotlin.math.sin(angle).toFloat(), kotlin.math.cos(angle).toFloat()))
        }
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, detector.restingOrientation)
        assertTrue(detector.turned(2500, portrait))
        assertFalse(detector.turned(2500, detector.restingOrientation))
    }
}
