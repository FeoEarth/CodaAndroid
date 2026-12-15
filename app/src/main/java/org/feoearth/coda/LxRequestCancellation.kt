// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** A socket deadline or coroutine timeout belongs to that attempt. It must not
 * signal cancellation of the parent race, unrelated sources or a pending download. */
internal fun Exception.asLxInterruption(): Exception =
    if (classifyPlaybackFailure(this) == PlaybackFailureKind.Timeout) LxRequestTimeout().also { it.initCause(this) }
    else LxQueryCancelled()

/**
 * Cancellation hooks for the one shared producer, not for any individual subscriber.
 * A producer registers its live network operation; the scheduler invokes [cancel]
 * only after its final subscriber detaches.
 */
internal class LxRequestCancellation {
    private val gate = Any()
    private val actions = linkedMapOf<Long, () -> Unit>()
    private var nextId = 0L
    private var cancelled = false

    fun isCancelled(): Boolean = synchronized(gate) { cancelled }

    fun register(action: () -> Unit): () -> Unit {
        val id = synchronized(gate) {
            if (cancelled) null else (nextId++).also { actions[it] = action }
        }
        if (id == null) {
            runCatching(action)
            return {}
        }
        return { synchronized(gate) { actions.remove(id) }; Unit }
    }

    fun cancel() {
        val pending = synchronized(gate) {
            if (cancelled) return
            cancelled = true
            actions.values.toList().also { actions.clear() }
        }
        pending.forEach { runCatching(it) }
    }

    companion object {
        private val current = ThreadLocal<LxRequestCancellation?>()

        fun <T> with(cancellation: LxRequestCancellation?, block: () -> T): T {
            val previous = current.get()
            if (cancellation == null) current.remove() else current.set(cancellation)
            return try {
                block()
            } finally {
                if (previous == null) current.remove() else current.set(previous)
            }
        }

        fun current(): LxRequestCancellation? = current.get()

        fun track(action: () -> Unit): () -> Unit = current.get()?.register(action) ?: {}
    }
}
