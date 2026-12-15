// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import java.io.IOException

/** Crash markers are advisory. Neither disk failure nor a stale completion may own the
 * runtime state machine. All load-time I/O runs outside the runtime lock. */
internal class LxAttemptJournal(private val prefs: SharedPreferences) {
    private val active = mutableMapOf<String, Long>()
    private val interrupted = mutableSetOf<String>()

    /** A stopped app is not proof of a bad script. Allow the next authorized use one
     * recovery. Two consecutive hard exits for the same source still trip isolation. */
    fun recover(): Set<String> {
        var repeated = emptySet<String>()
        persist {
            val previous = prefs.getStringSet(ATTEMPTS, emptySet()).orEmpty().toSet()
            val retries = prefs.getStringSet(RETRIES, emptySet()).orEmpty()
            repeated = previous.intersect(retries)
            interrupted.addAll((previous + retries) - repeated)
            if (previous.isNotEmpty()) write()
        }
        return repeated
    }

    @Synchronized fun begin(id: String, generation: Long, current: () -> Boolean) {
        if (!current()) return
        active[id] = generation
        persist { write() }
    }

    @Synchronized fun end(id: String, generation: Long) {
        if (active[id] != generation) return
        active.remove(id)
        interrupted.remove(id)
        // A cancelled worker may still carry an interrupt. apply updates memory in
        // order without awaiting a disk latch on that interrupted thread.
        persist { write(async = true) }
    }

    private fun write(async: Boolean = false) {
        val edit = prefs.edit().putStringSet(ATTEMPTS, active.keys.toSet())
            .putStringSet(RETRIES, interrupted.toSet())
        if (async) edit.apply() else if (!edit.commit()) throw IOException("音源启动标记写入失败")
    }

    private inline fun persist(write: () -> Unit) {
        try {
            write()
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            if (CodaLogger.enabled(LogLevel.WARN)) {
                CodaLogger.event(LogModule.QUICKJS, "init.marker.failed", LogLevel.WARN, error = failure)
            }
        }
    }

    private companion object {
        const val ATTEMPTS = "lx-attempts"
        const val RETRIES = "lx-recovery-attempts"
    }
}
