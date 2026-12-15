// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.work.WorkInfo
import org.junit.Assert.*
import org.junit.Test

class DownloadUidtRegressionTest {
    private val online = DownloadNetworkState(connected = true, metered = false, constrained = false)
    private val scope = "42"

    @Test fun reportedCasesStillUseTheirExpectedPlatformBackend() {
        fun backend(sdk: Int, count: Int, quality: AudioQuality): DownloadBackend =
            DownloadSchedulePolicy.selectBackend(sdk, userInitiated = true, appInForeground = true,
                taskCount = count, estimatedTotalBytes = 5_000_000L, requestedQuality = quality, alwaysHighest = false)

        assertEquals(DownloadBackend.WorkManager, backend(37, 1, AudioQuality.Standard))
        assertEquals(DownloadBackend.Uidt, backend(37, 5, AudioQuality.Standard))
        assertEquals(DownloadBackend.Uidt, backend(37, 1, AudioQuality.Lossless))
        assertEquals(DownloadBackend.WorkManagerForeground, backend(33, 5, AudioQuality.Standard))
        assertEquals(DownloadBackend.WorkManagerForeground, backend(33, 1, AudioQuality.Lossless))
    }

    @Test fun resumableBatchReportsTheTotalAndOneResumableChunkSeparately() {
        val tracks = List(18) { task(id = (it + 1).toString(), quality = AudioQuality.Lossless) }
        val total = tracks.sumOf(DownloadSchedulePolicy::estimateTaskBytes)
        val budget = DownloadSchedulePolicy.uidtNetworkBudget(total)
        assertEquals(total, budget.downloadBytes)
        assertEquals(AudioTransfer.RESUME_CHUNK_BYTES.toLong(), budget.minimumChunkBytes)
        assertEquals(64L * 1024, budget.minimumChunkBytes)
        assertTrue(budget.minimumChunkBytes < total)
    }

    @Test fun acceptedButNeverStartedJobExpiresAndLateCallbacksCannotTakeANewSession() {
        val lifecycle = DownloadUidtSession()
        val pending = requireNotNull(lifecycle.reserve("old"))
        assertNull(lifecycle.reserve("competing"))
        assertSame(pending, lifecycle.expire(pending))
        assertNull(lifecycle.current)
        val next = requireNotNull(lifecycle.reserve("new"))
        assertNull(lifecycle.starting("old"))
        assertNull(lifecycle.finish("old"))
        assertSame(next, lifecycle.current)
    }

    @Test fun notificationRegistrationMustProgressBeforeClaimsAndRunningIsNotATimedOutStart() {
        val lifecycle = DownloadUidtSession()
        val pending = requireNotNull(lifecycle.reserve("job"))
        assertNull(lifecycle.running("job"))
        val starting = requireNotNull(lifecycle.starting("job"))
        assertEquals(UidtPhase.Starting, starting.phase)
        assertNull(lifecycle.expire(pending))
        val running = requireNotNull(lifecycle.running("job"))
        assertEquals(UidtPhase.Running, running.phase)
        assertNull(lifecycle.expire(starting))
        assertNull(lifecycle.expire(running))
        assertSame(running, lifecycle.current)
    }

    @Test fun startupTimeoutAfterCallbackAlsoReleasesTheReservation() {
        val lifecycle = DownloadUidtSession()
        lifecycle.reserve("job")
        val starting = requireNotNull(lifecycle.starting("job"))
        assertSame(starting, lifecycle.expire(starting))
        assertNull(lifecycle.running("job"))
        assertNotNull(lifecycle.reserve("next"))
    }

    @Test fun transientStopHasOneSystemRetryAndItsOldStartTimerCannotExpireIt() {
        val lifecycle = DownloadUidtSession()
        val old = requireNotNull(lifecycle.reserve("same"))
        lifecycle.starting("same")
        lifecycle.running("same")
        val pendingAgain = requireNotNull(lifecycle.restart("same"))
        assertEquals(1, pendingAgain.systemRestarts)
        assertNull(lifecycle.expire(old))
        assertNotNull(lifecycle.starting("same"))
        assertNotNull(lifecycle.running("same"))
        assertNull(lifecycle.restart("same"))
        assertNotNull(lifecycle.finish("same"))
        assertNull(lifecycle.finish("same"))
    }

    @Test fun newUserActionDuringFinishingIsStillEligibleForUidtAfterAcknowledgement() {
        val lifecycle = DownloadUidtSession()
        lifecycle.reserve("finishing")
        lifecycle.starting("finishing")
        lifecycle.running("finishing")
        lifecycle.finishing("finishing")
        val finishing = requireNotNull(lifecycle.current)
        assertEquals(UidtPhase.Finishing, finishing.phase)
        assertNull(lifecycle.expire(finishing))
        assertNull(lifecycle.restart("finishing"))
        lifecycle.deferUserDispatch(100)
        assertNull(lifecycle.reserve("next"))
        lifecycle.finish("finishing")
        val userInitiated = lifecycle.takeDeferredUserDispatch(200)
        val backend = DownloadSchedulePolicy.selectBackend(37, userInitiated, appInForeground = true, taskCount = 1,
            estimatedTotalBytes = 20_000_000L, requestedQuality = AudioQuality.Lossless, alwaysHighest = false)
        assertEquals(DownloadBackend.Uidt, backend)
        assertFalse(lifecycle.takeDeferredUserDispatch(201))
        lifecycle.deferUserDispatch(500)
        assertFalse(lifecycle.takeDeferredUserDispatch(5_501))
    }

    @Test fun uidtRetryKeepsItsClaimAndConsumesABoundedBudget() {
        val session = UidtSession("batch", UidtPhase.Running)
        val first = task(quality = AudioQuality.Lossless, status = DownloadStatus.Resolving, attempt = session.attemptId("one"))
        val waiting = requireNotNull(first.nextUidtRetry(now = 20L))
        assertEquals(first.attemptId, waiting.attemptId)
        assertEquals(1, waiting.retries)
        assertTrue(waiting.occupiesDownloadSlot)
        assertFalse(waiting.isDispatchable(setOf(scope), online))
        val last = requireNotNull(waiting.nextUidtRetry(now = 30L))
        assertEquals(2, last.retries)
        assertNull(last.nextUidtRetry(now = 40L))
    }

    @Test fun finishReleasesOnlyTheUidtGenerationAndDoesNotDuplicateAWorkManagerRetry() {
        val session = UidtSession("older", UidtPhase.Running)
        val retry = task(id = "1", attempt = session.attemptId("retry")).copy(receivedBytes = 80_000L, retries = 1)
        val running = task(id = "2", status = DownloadStatus.Downloading, attempt = session.attemptId("working"))
        val workManager = task(id = "3", attempt = "work-retrying")
        val laterUidt = task(id = "4", status = DownloadStatus.Resolving, attempt = UidtSession("newer").attemptId("other"))
        val released = session.releaseAttempts(listOf(retry, running, workManager, laterUidt), setOf(scope), online, false, 99L)
        assertEquals(listOf("1", "2"), released.filter { it.isDispatchable(setOf(scope), online) }.map { it.id })
        assertEquals(80_000L, released.first().receivedBytes)
        assertEquals(1, released.first().retries)
        assertEquals(listOf(workManager, laterUidt), released.takeLast(2))
    }

    @Test fun lossOfNetworkAndSystemUserStopKeepTheCorrectWaitingOrPausedState() {
        val session = UidtSession("stopped", UidtPhase.Running)
        val claimed = task(id = "1", status = DownloadStatus.Downloading, attempt = session.attemptId("active"))
        val queued = task(id = "2")
        val regular = task(id = "3", status = DownloadStatus.Resolving, attempt = "another-work-claim")
        val offline = online.copy(connected = false)
        assertEquals(DownloadStatus.WaitingNetwork, session.releaseAttempts(listOf(claimed), setOf(scope), offline, false, 10).single().status)
        val paused = session.releaseAttempts(listOf(claimed, queued, regular), setOf(scope), online, true, 10)
        assertEquals(listOf(DownloadStatus.Paused, DownloadStatus.Paused, DownloadStatus.Resolving), paused.map { it.status })
        assertEquals(regular.attemptId, paused.last().attemptId)
    }

    @Test fun startupRecoversAbandonedNativeAttemptsButHonorsPendingWorkManagerAttempts() {
        val uidt = task(id = "1", attempt = UidtSession("lost").attemptId("queued-retry"))
        val worker = task(id = "2", attempt = "work-backoff")
        val info = WorkSnapshot(AudioDownloadWorker.name(scope, worker.track.id), AudioDownloadWorker.attemptTag("work-backoff"), WorkInfo.State.ENQUEUED)
        val resumed = DownloadStateReconciler.reconcileStartup(listOf(uidt, worker), listOf(info), setOf(scope), { _, _ -> false })
        assertEquals("1", resumed.single { it.isDispatchable(setOf(scope), online) }.id)
        assertEquals(worker.attemptId, resumed.last().attemptId)
        val stale = info.copy(attemptTag = AudioDownloadWorker.attemptTag("retired"), state = WorkInfo.State.CANCELLED)
        val live = DownloadStateReconciler.reconcileLiveWork(resumed, listOf(stale), { _, _ -> false })
        assertFalse(live.changed)
    }

    private fun task(id: String = "1", quality: AudioQuality = AudioQuality.Standard,
        status: DownloadStatus = DownloadStatus.Queued, attempt: String? = null,
    ): DownloadTaskRecord = DownloadTaskRecord(id, scope, Track(id, "歌曲 $id", "歌手", duration = 210_000), quality,
        alwaysHighest = false, status = status, attemptId = attempt)
}
