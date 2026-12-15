// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackQualityStopsTest {
    @Test
    fun sourcePickerExposesExactlySevenDisplayStops() {
        assertEquals(
            listOf("标准", "较高", "极高", "无损", "Hi-Res", "母带", "最高"),
            playbackQualityStops.map(PlaybackQualityStop::label),
        )
    }

    @Test
    fun higherAndExtraRoundTripIndependently() {
        val higher = PlaybackQualityTarget(AudioQuality.Higher)
        val extra = PlaybackQualityTarget(AudioQuality.Extra)
        assertEquals(1, higher.stopIndex())
        assertEquals(2, extra.stopIndex())
        assertEquals(higher, playbackQualityStops[1].target)
        assertEquals(extra, playbackQualityStops[2].target)
    }

    @Test
    fun highestStopRemainsDistinctFromTheMasterStop() {
        val master = playbackQualityStops[5].target
        val highest = playbackQualityStops[6].target

        assertEquals(AudioQuality.Master, master.quality)
        assertFalse(master.highest)
        assertEquals(AudioQuality.Master, highest.quality)
        assertTrue(highest.highest)
    }
}
