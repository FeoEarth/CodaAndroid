// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.OutOfQuotaPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/** Only owns scheduler resources. A retired attempt may never cancel its replacement. */
internal class DownloadDispatch(
    context: Context,
    private val scope: CoroutineScope,
    private val failed: (DownloadTaskRecord) -> Unit,
) {
    val work by lazy { WorkManager.getInstance(context) }
    private val executions = ConcurrentHashMap<String, Job>()
    private val waiting = mutableMapOf<String, Job>()
    private var recoveryNetworks = emptySet<NetworkType>()

    fun register(attempt: String, job: Job) {
        executions[attempt] = job
        job.invokeOnCompletion { executions.remove(attempt, job) }
    }

    fun cancel(attempt: String) {
        executions.remove(attempt)?.cancel()
        if (!isUidtAttempt(attempt)) runCatching { work.cancelAllWorkByTag(AudioDownloadWorker.attemptTag(attempt)) }
    }

    // WorkManager may accept a request without ever starting it. Keep a bounded lease
    // on idle reservations, including ones restored from the catalog after process death.
    fun watch(tasks: List<DownloadTaskRecord>) {
        val required = tasks.asSequence().filter { it.status == DownloadStatus.WaitingNetwork }
            .map { if (it.allowsMetered) NetworkType.CONNECTED else NetworkType.UNMETERED }.toSet()
        for (network in required - recoveryNetworks) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<DownloadNetworkWorker>()
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(network).build())
                    .setInputData(workDataOf("metered" to (network == NetworkType.CONNECTED)))
                    .build()
                work.enqueueUniqueWork("download-wake-$network", ExistingWorkPolicy.KEEP, request)
            }.onFailure { CodaLogger.event(LogModule.DOWNLOAD, "network.wake", LogLevel.WARN) }
        }
        recoveryNetworks = required
        val pending = tasks.filter { it.status == DownloadStatus.Queued && it.attemptId != null && !isUidtAttempt(it.attemptId) }
        val ids = pending.mapTo(hashSetOf()) { it.attemptId }
        for (id in waiting.keys.toList()) if (id !in ids) waiting.remove(id)?.cancel()
        for (task in pending) {
            val attempt = requireNotNull(task.attemptId)
            waiting.getOrPut(attempt) {
                scope.launch {
                    delay(120_000L)
                    if (!executions.containsKey(attempt)) {
                        CodaLogger.event(LogModule.DOWNLOAD, "worker.timeout", LogLevel.ERROR)
                        failed(task)
                        cancel(attempt)
                    }
                }
            }
        }
    }

    private fun onWorkerSubmissionFailed(task: DownloadTaskRecord) {
        CodaLogger.event(LogModule.DOWNLOAD, "worker.submit", LogLevel.ERROR)
        scope.launch { failed(task) }
    }

    fun enqueue(task: DownloadTaskRecord, expedited: Boolean, useForeground: Boolean = Build.VERSION.SDK_INT < 34) {
        try {
            val json = task.track.toJson().toString()
            val selectionJson = task.selection.toJson().toString()
            if (json.toByteArray().size + selectionJson.toByteArray().size > 9_000) {
                onWorkerSubmissionFailed(task)
                return
            }
            val name = AudioDownloadWorker.name(task.scope, task.track.id)
            val attemptId = requireNotNull(task.attemptId)
            val networkType = if (task.allowsMetered) NetworkType.CONNECTED else NetworkType.UNMETERED
            val request = OneTimeWorkRequestBuilder<AudioDownloadWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(networkType).build())
                .setInputData(
                    workDataOf(
                        "taskId" to task.id,
                        "attemptId" to attemptId,
                        "scope" to task.scope,
                        "track" to json,
                        "selection" to selectionJson,
                        "quality" to task.requestedQuality.wire,
                        "alwaysHighest" to task.alwaysHighest,
                        "replaceExisting" to task.replaceExisting,
                        "useForeground" to useForeground,
                    )
                )
                .apply { if (expedited) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
                .addTag(AudioDownloadWorker.TAG)
                .addTag(name)
                .addTag(AudioDownloadWorker.attemptTag(attemptId))
                .build()
            val result = work.enqueueUniqueWork(AudioDownloadWorker.attemptTag(attemptId), ExistingWorkPolicy.REPLACE, request).result
            result.addListener({
                if (runCatching { result.get() }.isFailure) onWorkerSubmissionFailed(task)
            }, Runnable::run)
        } catch (_: RuntimeException) {
            onWorkerSubmissionFailed(task)
        }
    }

}


/** Wake the catalog after process eviction without granting a waiting task a transfer slot. */
class DownloadNetworkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!RuntimeSafety.mode.extensions) return Result.retry()
        val manager = DownloadManager.obtain(applicationContext)
        manager.awaitInitialized()
        manager.scheduleNext()
        val metered = inputData.getBoolean("metered", false)
        return if (manager.tasks.value.any { it.status == DownloadStatus.WaitingNetwork && it.allowsMetered == metered })
            Result.retry() else Result.success()
    }
}
