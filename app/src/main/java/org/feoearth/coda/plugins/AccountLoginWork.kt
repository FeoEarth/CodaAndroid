// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** Main-thread ownership of a sign-in. A save can replace the plugin and its UI
 * before the directory has been published. Keep its lifetime independent of both. */
internal class AccountLoginWork {
    private val active = mutableMapOf<MusicProvider, Job>()
    private val saving = mutableStateMapOf<MusicProvider, Boolean>()
    private val completed = mutableStateMapOf<MusicProvider, Int>()

    fun saving(provider: MusicProvider) = saving[provider] == true
    fun revision(provider: MusicProvider) = completed[provider] ?: 0

    fun cancel(provider: MusicProvider) {
        if (!saving(provider)) active.remove(provider)?.cancel()
    }

    suspend fun run(provider: MusicProvider, expected: Int, action: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (saving(provider) || expected != revision(provider)) return
        val job = currentCoroutineContext().job
        active.put(provider, job)?.cancel()
        try {
            action()
        } finally {
            active.remove(provider, job)
        }
    }

    suspend fun save(provider: MusicProvider, commit: suspend () -> Unit) {
        currentCoroutineContext().ensureActive()
        if (saving(provider) || active[provider]?.isActive != true) throw CancellationException()
        saving[provider] = true
        try {
            // Once the encrypted write starts, publish success even if a new plugin
            // revision tears down the originating Compose effect during the write.
            withContext(NonCancellable) {
                commit()
                completed[provider] = revision(provider) + 1
                active.remove(provider)
            }
        } finally {
            saving.remove(provider)
        }
    }
}
