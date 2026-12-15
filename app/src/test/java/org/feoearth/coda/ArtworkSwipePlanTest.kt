// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test

class ArtworkSwipePlanTest {
    private val both = ArtworkNeighbors("b", "a", "c")
    private val plan = ArtworkSwipePlan(300f, 1f, both)
    private val track = Track("song", "Title", "Artist")
    private val queue = PlaybackQueue(slots = listOf("c", "a", "b").map { QueueSlot(it, track) }, currentId = "a")

    @Test fun locksTheAxisBeforeTakingOverFromSheetAndTap() {
        assertFalse(artworkHorizontal(0f, 0f))
        assertFalse(artworkHorizontal(12f, 10f))
        assertTrue(artworkHorizontal(-13f, 10f))
        assertFalse(artworkHorizontal(13f, -40f))
        assertNull(plan.release(0f, 5000f))
    }

    @Test fun distanceAndSameDirectionVelocityUseIndependentThresholds() {
        assertNull(plan.release(-90f, 0f))
        assertEquals(ArtworkSkip.Next, plan.release(-91f, 0f))
        assertEquals(ArtworkSkip.Previous, plan.release(91f, -500f))
        assertNull(plan.release(20f, -1200f))
        assertNull(plan.release(20f, 720f))
        assertEquals(ArtworkSkip.Previous, plan.release(20f, 740f))
        assertEquals(ArtworkSkip.Next, plan.release(-20f, -740f))
        val wide = ArtworkSwipePlan(1200f, 2f, both)
        assertNull(wide.release(220f, 0f))
        assertEquals(ArtworkSkip.Previous, wide.release(221f, 0f))
        assertEquals(1360f, wide.travel, .001f)
    }

    @Test fun duplicatesUseSlotIdentityAndEffectiveOrder() {
        assertEquals(ArtworkNeighbors("a", "c", "b"), queue.artworkNeighbors(track.id, false, false))
        assertEquals(ArtworkNeighbors("a", null, "b"), queue.artworkNeighbors(track.id, true, true))
        assertEquals(ArtworkNeighbors(null, null, null), queue.artworkNeighbors("stale", false, true))
        assertEquals(ArtworkNeighbors(null, null, null), PlaybackQueue().artworkNeighbors(track.id, false, true))
        val single = queue.copy(slots = listOf(queue.slots[1]))
        assertEquals(ArtworkNeighbors("a", null, null), single.artworkNeighbors(track.id, false, true))
    }

    @Test fun unavailableDirectionResistsAndNeverCommitsEvenOnFling() {
        val first = queue.copy(currentId = "c")
        val last = queue.copy(currentId = "b")
        val start = ArtworkSwipePlan(300f, 1f, first.artworkNeighbors(track.id, false, false))
        val end = ArtworkSwipePlan(300f, 1f, last.artworkNeighbors(track.id, false, false))
        assertEquals(30f, start.offset(100f), .001f)
        assertEquals(-100f, start.offset(-100f), .001f)
        assertEquals(-30f, end.offset(-100f), .001f)
        assertNull(start.release(250f, 3000f))
        assertNull(end.release(-250f, -3000f))
        assertEquals("b", first.artworkNeighbors(track.id, false, true).previous)
        assertEquals("c", last.artworkNeighbors(track.id, false, true).next)
    }

    @Test fun visualFeedbackIsSymmetricAndBounded() {
        assertEquals(.96f, artworkSwipeScale(-.5f), .001f)
        assertEquals(.94f, artworkSwipeScale(2f), .001f)
        assertEquals(.5f, artworkSwipeAlpha(.575f), .001f)
        assertEquals(.5f, artworkSwipeAlpha(-.575f), .001f)
        assertEquals(0f, artworkSwipeAlpha(2f), .001f)
    }
}
