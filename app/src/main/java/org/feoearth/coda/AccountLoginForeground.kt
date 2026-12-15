package org.feoearth.coda

import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** An activity switch pauses polling without discarding the QR or a received confirmation. */
internal class AccountLoginForeground(initiallyActive: Boolean = false) {
    private val active = MutableStateFlow(initiallyActive)

    fun setActive(value: Boolean) { active.value = value }

    suspend fun awaitActive() {
        active.first { it }
        currentCoroutineContext().ensureActive()
    }

    suspend fun pause(milliseconds: Long) {
        withTimeoutOrNull(milliseconds) { active.first { !it } }
        awaitActive()
    }

    suspend fun <T> finish(operation: suspend () -> T): T {
        var retries = 0
        while (true) {
            awaitActive()
            try {
                return operation()
            } catch (error: Exception) {
                if (!error.isTransientLoginNetworkError() || retries >= 8) throw error
                retries++
                pause(1_000)
            }
        }
    }
}

internal fun Throwable.isTransientLoginNetworkError(): Boolean =
    this is SocketTimeoutException || this is ConnectException || this is SocketException || this is UnknownHostException
