// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryAndQueueLayoutTest {
    @Test fun searchSharesExtraSpaceButNeverShrinksLabelsOrTargets() {
        assertEquals(listOf(80, 80, 80), searchScopeWidths(listOf(48, 64, 48), 240))
        assertEquals(listOf(60, 120, 60), searchScopeWidths(listOf(48, 120, 48), 240))
        for (count in 1..24) {
            val minimums = List(count) { 48 + 13 * (it % 4) }
            for (width in 1..1200 step 13) {
                val tabs = searchScopeWidths(minimums, width)
                assertEquals(maxOf(width, minimums.sum()), tabs.sum())
                tabs.indices.forEach { assertTrue(tabs[it] >= minimums[it]) }
            }
        }
    }

    @Test fun selectedPlatformScrollsOnlyAsFarAsNeeded() {
        assertEquals(0, searchScopeScroll(0, 48, 220, 312))
        assertEquals(64, searchScopeScroll(80, 128, 220, 64))
        assertEquals(180, searchScopeScroll(320, 80, 220, 0))
        assertEquals(320, searchScopeScroll(320, 400, 220, 0))
    }

    @Test fun shortcutCaptionsYieldToFullSizeIconsWhenSpaceIsTight() {
        assertFalse(fitsLibraryShortcutLabels(280f, 1f))
        assertTrue(fitsLibraryShortcutLabels(320f, 1f))
        assertFalse(fitsLibraryShortcutLabels(320f, 2f))
        assertTrue(fitsLibraryShortcutLabels(400f, 2f))
    }

    private val repeated = Track("same", "歌曲", "歌手")
    private val queue = PlaybackQueue(5, listOf("a", "b", "c", "d", "e").map { QueueSlot(it, repeated) }, "b")

    @Test fun restoresRepeatedOccurrenceAndPartialOffsetAfterReorder() {
        val upcoming = queue.section(false)
        assertEquals(1 to 24, upcoming.restoreViewport(true, "b", "d", 24, nearTop = true))
        val moved = upcoming.copy(slots = upcoming.slots.moving(1, 2))
        assertEquals(2 to 24, moved.restoreViewport(true, "b", "d", 24, nearTop = true))
        assertEquals(0 to 0, upcoming.restoreViewport(true, "b", "removed", 24, nearTop = false))
    }

    @Test fun advancementFollowsPlaybackUnlessBrowsingFurtherAhead() {
        val advanced = queue.copy(currentId = "c")
        assertEquals(2 to 0, advanced.restoreViewport(false, "b", "e", 8, nearTop = false))
        val upcoming = advanced.section(false)
        assertEquals(0 to 0, upcoming.restoreViewport(true, "b", "e", 8, nearTop = true))
        assertEquals(1 to 8, upcoming.restoreViewport(true, "b", "e", 8, nearTop = false))
    }
}
