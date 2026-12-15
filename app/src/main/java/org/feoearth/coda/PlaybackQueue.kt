package org.feoearth.coda

import java.util.UUID

internal data class QueueSlot(
    val id: String, val track: Track, val source: Long = 0, val intent: PlaybackIntent = PlaybackIntent.Normal,
    val offlineScope: String? = null, val radio: RadioState? = null,
    // A missing catalog duration can be filled by the decoder for this occurrence only.
    val measuredDuration: Long? = null,
) {
    companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}

internal data class QueueMove(val generation: Long, val from: String, val to: String, val expectedCurrent: String? = null)

internal data class PlaybackQueue(
    val generation: Long = 0, val slots: List<QueueSlot> = emptyList(), val currentId: String? = null,
) {
    val currentIndex: Int get() = slots.indexOfFirst { it.id == currentId }

    /** Already in playback order, including shuffle and play-next insertions. */
    fun upcoming(wrap: Boolean): Sequence<QueueSlot> {
        val index = currentIndex
        if (index < 0) return emptySequence()
        val following = slots.subList(index + 1, slots.size).asSequence()
        return if (wrap) following + slots.subList(0, index).asSequence() else following
    }

    fun move(from: Int, to: Int): QueueMove? {
        if (from == to || from !in slots.indices || to !in slots.indices) return null
        return QueueMove(generation, slots[from].id, slots[to].id)
    }

    fun indicesFor(move: QueueMove): Pair<Int, Int>? {
        if (move.generation != generation || move.expectedCurrent != null && move.expectedCurrent != currentId) return null
        val from = slots.indexOfFirst { it.id == move.from }
        val to = slots.indexOfFirst { it.id == move.to }
        return (from to to).takeIf { from >= 0 && to >= 0 && from != to }
    }

    fun preview(from: Int, to: Int): List<QueueSlot> =
        if (move(from, to) == null) slots else slots.moving(from, to)

    /** A view in effective playback order. Moves stay keyed to the original
     * occurrence IDs and generation, even in shuffle mode. */
    fun section(played: Boolean): PlaybackQueue {
        val index = currentIndex
        val section = if (played) slots.subList(0, index.coerceAtLeast(0))
            else slots.subList(index + 1, slots.size)
        return copy(slots = section)
    }

    fun nextMove(id: String): QueueMove? {
        val from = slots.indexOfFirst { it.id == id }
        val current = currentIndex
        if (current < 0 || from == current) return null
        // Removing an earlier occurrence shifts the current item back by one.
        return move(from, if (from < current) current else current + 1)?.copy(expectedCurrent = currentId)
    }

    fun updated(order: List<QueueSlot>, current: String?): PlaybackQueue {
        val changed = slots.size != order.size || slots.indices.any { slots[it].id != order[it].id }
        return PlaybackQueue(generation + if (changed) 1 else 0, order, current)
    }
}

internal fun <T> List<T>.moving(from: Int, to: Int): List<T> =
    toMutableList().apply { add(to, removeAt(from)) }

internal data class QueueArrangement(val slots: List<QueueSlot>, val permutation: List<Int>, val shuffled: Boolean) {
    val order: List<Int> get() = if (shuffled) permutation else slots.indices.toList()
}

internal fun QueueArrangement.withMeasuredDuration(index: Int, duration: Long): QueueArrangement {
    val slot = slots.getOrNull(index) ?: return this
    if (duration <= 0 || slot.track.duration > 0 || slot.measuredDuration == duration) return this
    return copy(slots = slots.toMutableList().also { it[index] = slot.copy(measuredDuration = duration) })
}

internal data class QueueCheckpoint(
    val arrangement: QueueArrangement, val currentId: String?, val position: Long, val repeat: QueueRepeat,
)

internal enum class QueueRepeat(val wire: String) {
    Off("off"), All("all"), One("one");

    companion object {
        fun fromWire(value: String?) = entries.firstOrNull { it.wire == value } ?: Off
    }
}

internal fun List<Int>.isQueuePermutation(size: Int): Boolean {
    if (this.size != size) return false
    val seen = BooleanArray(size)
    return all { it in seen.indices && !seen[it] && run { seen[it] = true; true } }
}

/** Keep both the physical order and the saved permutation when removing inaccessible resources. */
internal fun QueueCheckpoint.retaining(allowed: (QueueSlot) -> Boolean): QueueCheckpoint {
    val slots = arrangement.slots
    val keep = slots.indices.filter { allowed(slots[it]) }
    if (keep.size == slots.size) return this
    val indices = IntArray(slots.size) { -1 }
    keep.forEachIndexed { new, old -> indices[old] = new }
    val order = arrangement.order
    val previous = order.indexOfFirst { slots[it].id == currentId }.coerceAtLeast(0)
    val selected = order.drop(previous).firstOrNull { indices[it] >= 0 } ?: order.firstOrNull { indices[it] >= 0 }
    val newCurrent = selected?.let { slots[it].id }
    return copy(
        arrangement = QueueArrangement(keep.map(slots::get),
            arrangement.permutation.mapNotNull { indices[it].takeIf { index -> index >= 0 } }, arrangement.shuffled),
        currentId = newCurrent, position = if (newCurrent != null && newCurrent == currentId) position else 0,
    )
}
