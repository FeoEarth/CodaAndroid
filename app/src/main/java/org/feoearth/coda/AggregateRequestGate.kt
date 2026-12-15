// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Like [runCatching], but lets cancellation leave the coroutine instead of becoming a failed result. */
internal inline fun <T> runRequest(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

/**
 * One in-flight request per slot. Starting a newer request cancels the previous one
 * and retires its token, so a finishing older task cannot clear the newer task's record
 * or publish over its result.
 */
internal class AggregateRequestGate {
    private var token = 0L
    var job: Job? = null
        private set

    fun begin(scope: CoroutineScope, block: suspend (Long) -> Unit): Long {
        job?.cancel()
        val id = ++token
        job = scope.launch {
            try {
                block(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                if (token == id) job = null
            }
        }
        return id
    }

    fun isCurrent(id: Long): Boolean = token == id

    fun cancel() {
        token++
        job?.cancel()
        job = null
    }
}
