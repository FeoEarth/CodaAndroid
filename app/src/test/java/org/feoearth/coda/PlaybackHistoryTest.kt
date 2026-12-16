package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PlaybackHistoryTest {
    @Test fun singleReplayMovesOnlyThatIdAndKeepsCurrentMetadata() {
        val first = Track("1", "Old title", "Artist")
        val second = Track("2", "Second", "Artist")
        val updated = first.copy(title = "Updated")
        val history = listOf(first, second)
        assertSame(history, mergedPlaybackHistory(history, listOf(first)))
        assertEquals(listOf(updated, second), mergedPlaybackHistory(history, listOf(updated)))
        assertEquals(listOf(second, first), mergedPlaybackHistory(history, listOf(second)))
    }

    @Test
    fun mergedHistoryPreservesPlaybackOrderDeduplicatesAndCapsAtFiveHundred() {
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

        val full = (0 until 500).map { Track("existing-$it", "Track $it", "Artist") }
        assertEquals(full, mergedPlaybackHistory(full.takeLast(400), full.take(100)))
        assertEquals(full, mergedPlaybackHistory(full + old, emptyList()))
        assertEquals(full, mergedPlaybackHistory(emptyList(), full + old))
        assertEquals(listOf(newest, repeated, old),
            mergedPlaybackHistory(listOf(repeated, old), listOf(newest, repeated, newest)))
        val capped = mergedPlaybackHistory(full, listOf(newest))
        assertEquals(500, capped.size)
        assertEquals(newest.id, capped.first().id)
        assertEquals(full.take(499), capped.drop(1))
    }
}
