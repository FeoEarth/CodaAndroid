// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

internal enum class UidtPhase { Pending, Starting, Running, Finishing }

internal data class UidtSession(val token: String, val phase: UidtPhase = UidtPhase.Pending, val systemRestarts: Int = 0) {
    fun owns(attempt: String?): Boolean = attempt?.startsWith("uidt:$token:") == true
    fun attemptId(uniqueId: String): String = "uidt:$token:$uniqueId"
}

internal fun isUidtAttempt(attempt: String?): Boolean = attempt?.startsWith("uidt:") == true || attempt?.startsWith("uidt-") == true

internal fun DownloadTaskRecord.nextUidtRetry(now: Long): DownloadTaskRecord? =
    takeIf { retries < DownloadSchedulePolicy.MAX_TRANSFER_RETRIES }?.copy(
        status = DownloadStatus.Queued, retries = retries + 1, speedBytesPerSec = 0L, updatedAt = now,
    )

/** The download coordinator serializes these transitions with queue mutations. */
internal class DownloadUidtSession {
    @Volatile var current: UidtSession? = null
        private set
    private var userDispatchUntil = Long.MIN_VALUE

    fun deferUserDispatch(now: Long) { userDispatchUntil = now + 5_000L }

    fun takeDeferredUserDispatch(now: Long): Boolean {
        val isFresh = now < userDispatchUntil
        userDispatchUntil = Long.MIN_VALUE
        return isFresh
    }

    fun reserve(token: String): UidtSession? {
        if (current != null) return null
        return UidtSession(token).also { current = it }
    }

    fun starting(token: String): UidtSession? = transition(token, UidtPhase.Pending, UidtPhase.Starting)

    fun running(token: String): UidtSession? = transition(token, UidtPhase.Starting, UidtPhase.Running)

    fun restart(token: String): UidtSession? {
        val session = current?.takeIf { it.token == token && it.systemRestarts == 0 && it.phase != UidtPhase.Finishing }
            ?: return null
        return session.copy(phase = UidtPhase.Pending, systemRestarts = 1).also { current = it }
    }

    fun finishing(token: String) {
        val session = current?.takeIf { it.token == token } ?: return
        current = session.copy(phase = UidtPhase.Finishing)
    }

    fun finish(token: String): UidtSession? {
        val session = current?.takeIf { it.token == token } ?: return null
        current = null
        return session
    }

    fun expire(waiting: UidtSession): UidtSession? =
        if (current === waiting && (waiting.phase == UidtPhase.Pending || waiting.phase == UidtPhase.Starting)) {
            finish(waiting.token)
        } else null

    private fun transition(token: String, from: UidtPhase, to: UidtPhase): UidtSession? {
        val session = current?.takeIf { it.token == token && it.phase == from } ?: return null
        return session.copy(phase = to).also { current = it }
    }
}

internal val DownloadTaskRecord.occupiesDownloadSlot: Boolean
    get() = status.isWorking || (attemptId != null && status.isInProgress)

internal fun DownloadTaskRecord.isDispatchable(scopes: Set<String>, network: DownloadNetworkState): Boolean =
    scope in scopes && status == DownloadStatus.Queued && attemptId == null && network.permits(allowsMetered)

internal fun UidtSession.releaseAttempts(tasks: List<DownloadTaskRecord>, scopes: Set<String>, network: DownloadNetworkState,
    pausedBySystemUser: Boolean, now: Long,
): List<DownloadTaskRecord> = tasks.map { task ->
    val stopQueued = pausedBySystemUser && task.scope in scopes && task.attemptId == null &&
        (task.status == DownloadStatus.Queued || task.status == DownloadStatus.WaitingNetwork)
    if ((!owns(task.attemptId) && !stopQueued) || !task.status.isInProgress) task else {
        val status = when {
            task.scope !in scopes -> DownloadStatus.WaitingAccount
            pausedBySystemUser -> DownloadStatus.Paused
            !network.permits(task.allowsMetered) -> DownloadStatus.WaitingNetwork
            else -> DownloadStatus.Queued
        }
        task.copy(status = status, attemptId = null, speedBytesPerSec = 0L, updatedAt = now)
    }
}
