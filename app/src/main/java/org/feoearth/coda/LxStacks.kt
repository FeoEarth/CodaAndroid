// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Timeout reports use the same short, sanitized history as the source probe. */
internal object LxStacks {
    val last: String get() = CodaLogger.sourceHistory().lastOrNull { it.name == "lx.stacks" }?.detail.orEmpty()

    fun capture(reason: String): String {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return ""
        CodaLogger.sourceStacks(reason)
        return last
    }

    @Suppress("DEPRECATION")
    internal fun snapshot(reason: String): String {
        val threads = Thread.getAllStackTraces()
        return LogEntry.bounded(buildString {
            append("reason=").append(when {
                reason.startsWith("load-timeout") -> "load-timeout"
                reason.startsWith("probe") -> "probe"
                else -> "other"
            })
            append(" threads=").append(threads.size)
            for ((thread, stack) in threads.entries.sortedByDescending { it.key.name.startsWith("coda-lx") }) {
                if (length >= LogEntry.MAX_DETAIL) break
                append(" thread=").append(thread.id).append(" state=").append(thread.state)
                with(LogEntry) { frames(stack) }
            }
        })
    }
}
