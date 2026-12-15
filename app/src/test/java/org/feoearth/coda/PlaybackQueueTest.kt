package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackQueueTest {
    private val repeated = Track("1", "重复歌曲", "歌手")
    private val other = Track("2", "另一首歌", "歌手")
    private val queue = PlaybackQueue(4, listOf(
        QueueSlot("first", repeated), QueueSlot("middle", other), QueueSlot("last", repeated),
    ), "first")

    @Test
    fun reordersTheDraggedOccurrenceEvenWhenSongsAreIdentical() {
        assertEquals(listOf("last", "first", "middle"), queue.preview(2, 0).map(QueueSlot::id))
        assertEquals(listOf("middle", "last", "first"), queue.preview(0, 2).map(QueueSlot::id))
        assertEquals(listOf("first", "middle", "last"), queue.slots.map(QueueSlot::id))
        assertEquals(QueueMove(4, "last", "middle"), queue.move(2, 1))
    }

    @Test
    fun advanceAndResourceUpdatesDoNotInvalidateAReorderOfTheSameSlots() {
        val move = requireNotNull(queue.move(0, 2))
        val advanced = queue.updated(queue.slots, "last")
        assertEquals(2, advanced.currentIndex)
        assertEquals(4L, advanced.generation)
        assertEquals(0 to 2, advanced.indicesFor(move))
    }

    @Test
    fun cancelledOrStaleDropsDoNotMoveThePlaybackQueue() {
        val move = requireNotNull(queue.move(0, 2))
        val reordered = queue.updated(queue.preview(1, 2), "first")
        assertEquals(5L, reordered.generation)
        assertNull(reordered.indicesFor(move))
        assertNull(queue.move(0, 0))
        assertNull(queue.move(2, 3))
    }
}
