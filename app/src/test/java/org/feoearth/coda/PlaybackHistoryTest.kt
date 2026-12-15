package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackHistoryTest {
    @Test
    fun mergedHistoryPreservesPlaybackOrderDeduplicatesAndCapsAtOneHundred() {
        val old = Track("old", "Old", "Artist")
        val repeated = Track("repeat", "Repeated", "Artist")
        val newest = Track("newest", "Newest", "Artist")

        assertEquals(
            listOf(newest, repeated, old),
            mergedPlaybackHistory(listOf(old, repeated), listOf(newest, repeated)),
        )
        assertEquals(
            listOf(repeated, old),
            mergedPlaybackHistory(listOf(repeated, old), listOf(repeated)),
        )

        val full = (0 until 100).map { Track("existing-$it", "Track $it", "Artist") }
        val capped = mergedPlaybackHistory(full, listOf(newest))
        assertEquals(100, capped.size)
        assertEquals(newest.id, capped.first().id)
        assertEquals(full.take(99), capped.drop(1))
    }
}
