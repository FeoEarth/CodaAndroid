// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Bounded random-access reads for one remote container probe. */
internal class BoundedAudioRangeReader(
    prefix: ByteArray,
    private val length: Long,
    private val deadlineNs: Long,
    private val fetchRange: (Long, Long) -> ByteArray?,
) {
    var rangeRequests: Int = 0
        private set
    var fetchedBytes: Long = 0
        private set
    var budgetExhausted: Boolean = false
        private set

    // Format sniffers share this reader. A forward scan must not evict the header
    // or index that the next sniffer needs. Keep at most the prefix plus four
    // non-overlapping windows, in file order, for the lifetime of this probe.
    private class Window(val start: Long, val bytes: ByteArray) {
        val endExclusive = start + bytes.size
    }

    private val extraPrefixBytes = (prefix.size - 4096L).coerceAtLeast(0L)
    private val windows = ArrayList<Window>(1 + MAX_RANGE_REQUESTS).apply {
        add(Window(0, prefix))
    }

    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (offset < 0 || size < 0 || offset > buffer.size - size ||
            position < 0 || position >= length || Thread.currentThread().isInterrupted) return -1

        var index = 0
        while (index < windows.size && windows[index].endExclusive <= position) index++
        val nextStart = windows.getOrNull(index)?.start ?: length
        if (position < nextStart && !fillGap(index, position, size, nextStart)) return -1

        // Copy contiguous cached bytes only. A gap is a short read, never a
        // reason to issue a second network request in the same callback.
        val limit = minOf(size.toLong(), length - position).toInt()
        var copied = 0
        while (copied < limit && index < windows.size) {
            val window = windows[index++]
            val cursor = position + copied
            if (cursor < window.start) break
            val from = (cursor - window.start).toInt()
            val count = minOf(limit - copied, window.bytes.size - from)
            window.bytes.copyInto(buffer, offset + copied, from, from + count)
            copied += count
        }
        return copied
    }

    private fun fillGap(index: Int, position: Long, size: Int, nextStart: Long): Boolean {
        val remaining = MAX_RANGE_BYTES - extraPrefixBytes - fetchedBytes
        if (rangeRequests >= MAX_RANGE_REQUESTS || System.nanoTime() > deadlineNs || remaining <= 0) {
            budgetExhausted = true
            return false
        }
        // A frame sniffer may briefly look ahead and then resume its scan.
        // Include a small intervening gap when a full window still fits the read.
        val capacity = minOf(MAX_RANGE_CHUNK_BYTES, remaining)
        val previousEnd = windows[index - 1].endExclusive
        val gap = position - previousEnd
        val start = if (gap < size && size <= capacity - gap && nextStart - previousEnd >= capacity) {
            previousEnd
        } else {
            position
        }
        val span = minOf(capacity, nextStart - start)
        rangeRequests++
        val fetched = fetchRange(start, start + span - 1) ?: return false
        if (fetched.isEmpty() || fetched.size > span) return false
        fetchedBytes += fetched.size
        val window = Window(start, fetched)
        windows.add(index, window)
        return position < window.endExclusive
    }

    private companion object {
        const val MAX_RANGE_REQUESTS = 4
        const val MAX_RANGE_BYTES = 128 * 1024L
        const val MAX_RANGE_CHUNK_BYTES = 32_768L
    }
}
