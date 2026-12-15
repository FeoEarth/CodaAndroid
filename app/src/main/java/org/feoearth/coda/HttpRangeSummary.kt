// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Job

/** Resetting the writer must not load a network client or retain its callbacks. */
internal object HttpRangeSummary {
    // A process-wide window bounds unrelated range probes too. Attribute only the sample
    // to a request. The summary covers the omitted responses across all traces.
    private var scheduled: Job? = null
    private var epoch = -1L
    private var omitted = 0L
    private var durationNs = 0L

    @Synchronized fun reset() {
        scheduled?.cancel()
        scheduled = null
        epoch = -1L
        omitted = 0L
        durationNs = 0L
    }

    @Synchronized fun drain(generation: Long) {
        if (generation != epoch) return
        if (generation == CodaLogger.generation && CodaLogger.enabled() && omitted > 0L) {
            CodaLogger.event(LogModule.NETWORK, "http.206.aggregate", value = omitted,
                trace = CodaLogger.child(null), elapsedMs = durationNs / 1_000_000L)
        }
        reset()
    }

    @Synchronized fun sample(generation: Long, elapsedNs: Long): Boolean {
        if (!CodaLogger.enabled() || generation != CodaLogger.generation) return false
        if (generation != epoch) {
            reset()
            epoch = generation
            scheduled = CodaLogger.scheduleRangeSummary(epoch, if (CodaLogger.enabled(LogLevel.DEBUG)) 1_000 else 10_000)
            return true
        }
        omitted++
        durationNs += elapsedNs
        return false
    }
}
