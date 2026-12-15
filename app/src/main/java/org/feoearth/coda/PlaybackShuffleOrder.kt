package org.feoearth.coda

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ShuffleOrder
import kotlin.random.Random

internal fun shuffledPlaybackOrder(size: Int, current: Int, random: Random = Random.Default): List<Int> {
    val others = (0 until size).filter { it != current }.shuffled(random)
    return if (current in 0 until size) listOf(current) + others else others
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Timeline.playbackOrder(shuffled: Boolean): List<Int> = buildList(windowCount) {
    var index = getFirstWindowIndex(shuffled)
    while (index != C.INDEX_UNSET) {
        add(index)
        index = getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffled)
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Player.needsQueueContinuation(): Boolean {
    val timeline = currentTimeline
    val index = currentMediaItemIndex
    if (index !in 0 until timeline.windowCount) return false
    val next = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffleModeEnabled)
    return next == C.INDEX_UNSET ||
        timeline.getNextWindowIndex(next, Player.REPEAT_MODE_OFF, shuffleModeEnabled) == C.INDEX_UNSET
}

/**
 * Media3 traverses this permutation. Its normal insert clone appends to the end of the playback
 * order. The service can also supply the rank for the immediately following insert or replacement.
 */
@UnstableApi
internal class PlaybackShuffleOrder(
    private val order: List<Int>,
    private val insertionRank: Int = order.size,
    private val nextPlaylist: List<Int>? = null,
) : ShuffleOrder {
    private val rank = IntArray(order.size).also { positions ->
        order.forEachIndexed { index, item -> positions[item] = index }
    }

    override fun getLength() = order.size
    override fun getFirstIndex() = order.firstOrNull() ?: C.INDEX_UNSET
    override fun getLastIndex() = order.lastOrNull() ?: C.INDEX_UNSET
    override fun getNextIndex(index: Int) = order.getOrNull(rank[index] + 1) ?: C.INDEX_UNSET
    override fun getPreviousIndex(index: Int) = order.getOrNull(rank[index] - 1) ?: C.INDEX_UNSET

    override fun cloneAndInsert(insertionIndex: Int, insertionCount: Int): ShuffleOrder {
        if (insertionCount == 0) return PlaybackShuffleOrder(order)
        if (order.isEmpty() && nextPlaylist?.size == insertionCount) return PlaybackShuffleOrder(nextPlaylist)
        val shifted = order.mapTo(ArrayList(order.size + insertionCount)) {
            if (it < insertionIndex) it else it + insertionCount
        }
        shifted.addAll(insertionRank, (insertionIndex until insertionIndex + insertionCount).toList())
        return PlaybackShuffleOrder(shifted)
    }

    override fun cloneAndRemove(indexFrom: Int, indexToExclusive: Int): ShuffleOrder {
        val remaining = order.mapNotNull {
            when {
                it < indexFrom -> it
                it >= indexToExclusive -> it - (indexToExclusive - indexFrom)
                else -> null
            }
        }
        return PlaybackShuffleOrder(remaining, nextPlaylist = nextPlaylist.takeIf { remaining.isEmpty() })
    }

    override fun cloneAndClear(): ShuffleOrder = PlaybackShuffleOrder(emptyList(), nextPlaylist = nextPlaylist)
}
