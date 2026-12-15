package org.feoearth.coda

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.AbstractConcatenatedTimeline
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import kotlin.random.Random

@OptIn(UnstableApi::class)
class PlaybackShuffleOrderTest {
    @Test
    fun keepsTheCurrentSlotFirstAndUsesAllUnweightedPermutations() {
        val random = Random(512)
        val frequencies = (1..600).map { shuffledPlaybackOrder(4, current = 2, random) }.groupingBy { it }.eachCount()
        assertEquals(6, frequencies.size)
        assertTrue(frequencies.keys.all { it.first() == 2 && it.toSet() == setOf(0, 1, 2, 3) })
        assertTrue(frequencies.values.all { it in 65..135 })
    }

    @Test
    fun nextAndAppendThenDeleteRetainNativePlaybackOrder() {
        val original = listOf(3, 1, 0, 2)
        val insertedNext = PlaybackShuffleOrder(original, insertionRank = original.indexOf(3) + 1).cloneAndInsert(4, 1)
        val appended = insertedNext.cloneAndInsert(5, 2)
        val labels = listOf("A", "B", "C", "Current", "Next", "Tail 1", "Tail 2")
        val native = playlist(appended)
        assertEquals(listOf("Current", "Next", "B", "A", "C", "Tail 1", "Tail 2"),
            native.playbackOrder(true).map(labels::get))
        assertEquals(4, native.getNextWindowIndex(3, Player.REPEAT_MODE_OFF, true))
        assertEquals(3, native.getPreviousWindowIndex(4, Player.REPEAT_MODE_OFF, true))
        assertEquals(3, native.getNextWindowIndex(6, Player.REPEAT_MODE_ALL, true))
        assertEquals(6, native.getNextWindowIndex(6, Player.REPEAT_MODE_ONE, true))

        val afterDeletion = playlist(appended.cloneAndRemove(1, 2))
        val remaining = labels.filter { it != "B" }
        assertEquals(listOf("Current", "Next", "A", "C", "Tail 1", "Tail 2"),
            afterDeletion.playbackOrder(true).map(remaining::get))
        assertEquals(remaining.indices.toList(), afterDeletion.playbackOrder(false))
    }

    @Test
    fun aUiMoveEditsOnlyTheNativePermutationAndKeepsTheCurrentOccurrence() {
        val song = Track("1", "重复歌曲", "歌手")
        val canonical = listOf("first", "middle", "second", "current").map { QueueSlot(it, song) }
        val original = listOf(3, 1, 0, 2)
        val queue = PlaybackQueue(4, original.map(canonical::get), "current")
        val command = requireNotNull(queue.move(3, 1))
        val (from, to) = requireNotNull(queue.indicesFor(command))
        val native = playlist(PlaybackShuffleOrder(original.moving(from, to)))
        assertEquals(listOf("current", "second", "middle", "first"), native.playbackOrder(true).map { canonical[it].id })
        assertEquals(2, native.getNextWindowIndex(3, Player.REPEAT_MODE_OFF, true))
        assertEquals(canonical.map(QueueSlot::id), native.playbackOrder(false).map { canonical[it].id })
    }

    @Test
    fun replacingAnAudioResourceKeepsItsSlotAndNativeSuccessor() {
        val original = listOf(3, 1, 0, 2)
        for (slot in original) {
            val rank = original.indexOf(slot) + 1
            val inserted = PlaybackShuffleOrder(original, insertionRank = rank).cloneAndInsert(slot + 1, 1)
            assertEquals(slot + 1, playlist(inserted).getNextWindowIndex(slot, Player.REPEAT_MODE_OFF, true))
            assertEquals(original, playlist(inserted.cloneAndRemove(slot, slot + 1)).playbackOrder(true))
        }
    }

    @Test
    fun restoresAPermutationWhileExoPlayerReplacesItsEntirePlaylist() {
        val wanted = listOf(2, 4, 1, 3, 0)
        val pending = PlaybackShuffleOrder(listOf(3, 1, 0, 2), nextPlaylist = wanted)
        assertEquals(wanted, playlist(pending.cloneAndRemove(0, 4).cloneAndInsert(0, 5)).playbackOrder(true))
        assertEquals(wanted, playlist(pending.cloneAndClear().cloneAndInsert(0, 5)).playbackOrder(true))
    }

    @Test
    fun automaticContinuationUsesTheLogicalTailEvenWhenRepeatAllIsOn() {
        val native = playlist(PlaybackShuffleOrder(listOf(3, 1, 0, 2)))
        assertFalse(playerAt(native, 3).needsQueueContinuation())
        assertTrue(playerAt(native, 0).needsQueueContinuation())
        assertTrue(playerAt(native, 2).needsQueueContinuation())
        assertFalse(playerAt(Timeline.EMPTY, 0).needsQueueContinuation())
    }

    private fun playerAt(timeline: Timeline, current: Int): Player =
        Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getCurrentTimeline" -> timeline
                "getCurrentMediaItemIndex" -> current
                "getShuffleModeEnabled" -> true
                "getRepeatMode" -> Player.REPEAT_MODE_ALL
                else -> error(method.name)
            }
        } as Player

    // Use Media3's native forward/backward and loop traversal with one window per source.
    private fun playlist(order: ShuffleOrder) = object : AbstractConcatenatedTimeline(false, order) {
        private val track = SinglePeriodTimeline(60_000_000L, true, false, false, null, MediaItem.EMPTY)
        override fun getWindowCount() = order.length
        override fun getPeriodCount() = order.length
        override fun getChildIndexByPeriodIndex(periodIndex: Int) = periodIndex
        override fun getChildIndexByWindowIndex(windowIndex: Int) = windowIndex
        override fun getChildIndexByChildUid(childUid: Any) = childUid as? Int ?: C.INDEX_UNSET
        override fun getTimelineByChildIndex(childIndex: Int) = track
        override fun getFirstPeriodIndexByChildIndex(childIndex: Int) = childIndex
        override fun getFirstWindowIndexByChildIndex(childIndex: Int) = childIndex
        override fun getChildUidByChildIndex(childIndex: Int): Any = childIndex
    }
}
