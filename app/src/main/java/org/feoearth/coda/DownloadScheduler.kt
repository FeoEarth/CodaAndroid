// SPDX-License-Identifier: AGPL-3.0-or-later
// Hybrid Android 14+ UIDT and WorkManager background download scheduler sharing a single execution engine.
package org.feoearth.coda

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

internal enum class DownloadBackend {
    /** Android 14+ User-Initiated Data Transfer JobService for long user-initiated transfers. */
    Uidt,
    /** Standard WorkManager OneTimeWorkRequest (short tasks or background auto-recovery on API 34+). */
    WorkManager,
    /** Legacy WorkManager foreground service execution for API < 34 devices. */
    WorkManagerForeground,
}

/**
 * Pure, testable scheduling policy deciding between Android 14+ UIDT,
 * WorkManager, and legacy WorkManager foreground tasks.
 */
internal object DownloadSchedulePolicy {
    const val LONG_TRANSFER_MIN_BYTES = 12L * 1024 * 1024
    const val MAX_TRANSFER_RETRIES = 2

    data class UidtNetworkBudget(val downloadBytes: Long, val uploadBytes: Long, val minimumChunkBytes: Long)

    fun uidtNetworkBudget(estimatedBytes: Long): UidtNetworkBudget = UidtNetworkBudget(
        downloadBytes = estimatedBytes.coerceAtLeast(1_048_576L),
        uploadBytes = 64L * 1024L,
        minimumChunkBytes = AudioTransfer.RESUME_CHUNK_BYTES.toLong(),
    )

    fun selectBackend(
        sdkInt: Int,
        userInitiated: Boolean,
        appInForeground: Boolean,
        taskCount: Int,
        estimatedTotalBytes: Long,
        requestedQuality: AudioQuality,
        alwaysHighest: Boolean,
    ): DownloadBackend {
        if (sdkInt < 31) return DownloadBackend.WorkManagerForeground
        if (sdkInt < 34) return if (appInForeground) DownloadBackend.WorkManagerForeground else DownloadBackend.WorkManager
        val isLongTransfer = taskCount >= 2 ||
            estimatedTotalBytes >= LONG_TRANSFER_MIN_BYTES ||
            alwaysHighest ||
            requestedQuality in setOf(AudioQuality.Lossless, AudioQuality.HiRes, AudioQuality.Master, AudioQuality.Spatial)
        return if (userInitiated && appInForeground && isLongTransfer) {
            DownloadBackend.Uidt
        } else {
            DownloadBackend.WorkManager
        }
    }

    fun estimateTaskBytes(task: DownloadTaskRecord): Long {
        if (task.expectedBytes > 0L) return task.expectedBytes
        val durationSec = (task.track.duration / 1000L).coerceAtLeast(180L)
        val kbps = when {
            task.alwaysHighest -> 1000L
            task.requestedQuality == AudioQuality.HiRes || task.requestedQuality == AudioQuality.Master -> 2400L
            task.requestedQuality == AudioQuality.Lossless -> 950L
            task.requestedQuality == AudioQuality.Extra -> 320L
            task.requestedQuality == AudioQuality.Higher -> 192L
            else -> 128L
        }
        return (durationSec * kbps * 1000L / 8L).coerceAtLeast(2L * 1024 * 1024)
    }
}

internal enum class DownloadRunOutcome {
    Succeeded,
    RetryableFailure,
    PermanentFailure,
    Suspended,
}

internal data class DownloadRunSpec(
    val taskId: String,
    val attemptId: String?,
    val scope: String,
    val track: Track,
    val requestedQuality: AudioQuality,
    val alwaysHighest: Boolean,
    val replaceExisting: Boolean,
    val selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
    val runAttemptCount: Int = 0,
)

/**
 * Shared single execution engine used by BOTH [DownloadUidtJobService] (UIDT)
 * and [AudioDownloadWorker] (WorkManager). Guarantees identical authorization,
 * transfer integrity, attempt fencing, file locking, and catalog/notification sync.
 */
internal object DownloadTaskRunner {
    private const val TRANSFER_LOCK_TIMEOUT_MS = 25_000L

    private suspend fun awaitTransferLock(channel: FileChannel): FileLock? = withTimeoutOrNull(TRANSFER_LOCK_TIMEOUT_MS) {
        var acquired: FileLock? = null
        while (acquired == null) {
            acquired = try {
                channel.tryLock()
            } catch (_: java.nio.channels.OverlappingFileLockException) {
                null
            }
            if (acquired == null) delay(250L)
        }
        acquired
    }

    suspend fun execute(
        context: Context,
        spec: DownloadRunSpec,
        onWorkProgress: (suspend (percent: Int, received: Long, expected: Long, speed: Long) -> Unit)? = null,
    ): Pair<DownloadRunOutcome, String?> {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return runAttempt(context, spec, onWorkProgress)
        return withContext(CodaLogger.context()) {
            val start = System.nanoTime()
            CodaLogger.event(LogModule.DOWNLOAD, "attempt.start")
            runAttempt(context, spec, onWorkProgress).also { result ->
                val failure = result.first == DownloadRunOutcome.PermanentFailure ||
                    result.first == DownloadRunOutcome.RetryableFailure
                val level = if (failure) LogLevel.ERROR else LogLevel.INFO
                if (CodaLogger.enabled(level)) {
                    if (failure) spec.track.playbackProvider?.pluginManifest()?.let {
                        pluginResult(it, PluginStage.Download, outcome = PluginOutcome.Failed, started = start)
                    }
                    CodaLogger.event(LogModule.DOWNLOAD, "attempt.complete", level, value = result.first.ordinal.toLong(),
                        elapsedMs = if (start != 0L) (System.nanoTime() - start) / 1_000_000 else null)
                }
            }
        }
    }

    private suspend fun runAttempt(
        context: Context, input: DownloadRunSpec,
        onWorkProgress: (suspend (percent: Int, received: Long, expected: Long, speed: Long) -> Unit)?,
    ): Pair<DownloadRunOutcome, String?> {
        val coordinator = DownloadManager.obtain(context)
        coordinator.awaitInitialized()
        coordinator.scheduleNext()
        val claimed = coordinator.claimedTask(input) ?: return DownloadRunOutcome.Succeeded to null
        var spec = input.copy(taskId = claimed.id, scope = claimed.scope, selection = claimed.selection,
            requestedQuality = claimed.requestedQuality, alwaysHighest = claimed.alwaysHighest)
        try {
            return coroutineScope {
                input.attemptId?.let { coordinator.dispatch.register(it, requireNotNull(currentCoroutineContext()[Job])) }
                coordinator.onWorkerStage(spec.taskId, spec.attemptId, DownloadStatus.Resolving)
                var selected: DownloadResource? = null
                if (spec.selection.mode == DownloadSelectionMode.Automatic) {
                    CodaLogger.event(LogModule.DOWNLOAD, "resolve.automatic")
                    val candidate = kotlinx.coroutines.withTimeout(90_000L) {
                        DownloadExecutor.resolveAutomaticSelection(context, spec.track, spec.requestedQuality, spec.alwaysHighest)
                    }
                    val resolved = coordinator.bindAutomaticTask(spec.taskId, spec.attemptId, candidate)
                    if (resolved == null) {
                        coordinator.scheduleNext()
                        return@coroutineScope DownloadRunOutcome.Succeeded to null
                    }
                    spec = spec.copy(taskId = resolved.id, scope = resolved.scope, selection = resolved.selection)
                    selected = candidate.resource
                }
                transfer(context, spec, coordinator, selected, onWorkProgress)
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (!coordinator.isAttemptActive(spec.taskId, spec.attemptId)) return DownloadRunOutcome.Succeeded to null
            if (error is AccountScopeChangedException) {
                coordinator.onWorkerWaitingAccount(spec.taskId, spec.attemptId, 0L)
                return DownloadRunOutcome.PermanentFailure to "等待原账号登录"
            }
            val failure = DownloadFailure.from(error)
            CodaLogger.event(LogModule.DOWNLOAD, "failure.${failure.name.lowercase()}", LogLevel.ERROR)
            val message = if (error is DownloadQualityUnavailable) error.message ?: failure.message else failure.message
            coordinator.onWorkerFailed(spec.taskId, spec.attemptId, failure.status, message)
            return DownloadRunOutcome.PermanentFailure to message
        }
    }

    private suspend fun transfer(
        context: Context, spec: DownloadRunSpec, coordinator: DownloadManager, selected: DownloadResource?,
        onWorkProgress: (suspend (percent: Int, received: Long, expected: Long, speed: Long) -> Unit)?,
    ): Pair<DownloadRunOutcome, String?> {
        val provider = DownloadExecutor.contextProvider(context, spec.track, spec.scope, spec.selection)
        if (provider == null) {
            val message = "不支持的音乐平台"
            coordinator.onWorkerFailed(spec.taskId, spec.attemptId, DownloadStatus.Unavailable, message)
            return DownloadRunOutcome.PermanentFailure to message
        }

        val store = OfflineStore.obtain(context)
        val existing = store.record(spec.scope, spec.track.id)
        if (existing != null && !spec.replaceExisting && coordinator.completeAttempt(spec.taskId, spec.attemptId)) {
            return DownloadRunOutcome.Succeeded to null
        }

        val directory = store.trackDirectory(spec.scope, spec.track.id)
        if (!directory.mkdirs() && !directory.isDirectory) {
            val message = "无法创建离线目录"
            coordinator.onWorkerFailed(spec.taskId, spec.attemptId, DownloadStatus.Failed, message)
            return DownloadRunOutcome.PermanentFailure to message
        }

        var activePartial: File? = null
        return try {
            RandomAccessFile(File(directory, "transfer.lock"), "rw").use { lockFile ->
                val lock = awaitTransferLock(lockFile.channel) ?: throw IOException("任务正在另一调度通道执行")
                lock.use {
                    if (!coordinator.isAttemptActive(spec.taskId, spec.attemptId)) {
                        return DownloadRunOutcome.Succeeded to null
                    }
                    val already = store.record(spec.scope, spec.track.id)
                    if (already != null && !spec.replaceExisting && coordinator.completeAttempt(spec.taskId, spec.attemptId)) {
                        return DownloadRunOutcome.Succeeded to null
                    }
                    coordinator.onWorkerStage(spec.taskId, spec.attemptId, DownloadStatus.Resolving)
                    DownloadSpaceGuard.check(store.rootDir, 0L)

                    val authorized = selected ?: kotlinx.coroutines.withTimeout(90_000L) {
                        DownloadExecutor.resolveResourceForSelection(
                            context, provider, spec.scope, spec.track, spec.requestedQuality, spec.alwaysHighest, spec.selection,
                        )
                    }
                    fun verifyRights() {
                        authorized.pluginMedia?.checkDownload()
                        if (!DownloadExecutor.verifyDownloadScope(context, provider, spec.scope, spec.selection,
                            authorized.sourcePlatform ?: provider, authorized.scriptId, authorized.sourceRevision)) {
                            if (authorized.scriptId != null) throw TrackUnavailable()
                            throw AccountScopeChangedException(spec.scope)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!coordinator.isAttemptActive(spec.taskId, spec.attemptId)) return DownloadRunOutcome.Succeeded to null
                    verifyRights()
                    val resource = DownloadExecutor.withCompleteCache(context, spec.track, authorized)
                    verifyRights()
                    CodaLogger.event(LogModule.DOWNLOAD, if (resource.localFile == null) "transfer.start" else "cache.copy")

                    var precomputedSha256 = ""
                    val staging = if (resource.localFile != null && resource.localFile.isFile) {
                        val localSource = resource.localFile
                        val stagingDir = store.stagingFile("x").parentFile
                        if (localSource.parentFile == stagingDir) {
                            precomputedSha256 = resource.precomputedSha256
                            coordinator.onWorkerProgress(spec.taskId, spec.attemptId, localSource.length(), localSource.length(), 0L)
                            onWorkProgress?.invoke(95, localSource.length(), localSource.length(), 0L)
                            localSource
                        } else {
                            val qishuiCache = QishuiAudioCache.obtain(context.cacheDir)
                            val pinToken = qishuiCache.acquirePin(localSource)
                            val copy = store.stagingFile("${spec.taskId}-${spec.attemptId ?: "local"}")
                            try {
                                DownloadSpaceGuard.check(store.rootDir, localSource.length())
                                val shaDigest = java.security.MessageDigest.getInstance("SHA-256")
                                localSource.inputStream().buffered(64 * 1024).use { input ->
                                    copy.outputStream().buffered(64 * 1024).use { output ->
                                        val buf = ByteArray(64 * 1024)
                                        while (true) {
                                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                            val count = input.read(buf)
                                            if (count < 0) break
                                            shaDigest.update(buf, 0, count)
                                            output.write(buf, 0, count)
                                        }
                                    }
                                }
                                precomputedSha256 = Hex.lower(shaDigest.digest())
                            } catch (error: Throwable) {
                                copy.delete()
                                throw error
                            } finally {
                                pinToken?.let(qishuiCache::releasePin)
                            }
                            coordinator.onWorkerProgress(spec.taskId, spec.attemptId, copy.length(), copy.length(), 0L)
                            onWorkProgress?.invoke(95, copy.length(), copy.length(), 0L)
                            copy
                        }
                    } else {
                        val fingerprint = AudioTransfer.defaultFingerprint(resource)
                        val suffix = resource.md5?.lowercase() ?: fingerprint.take(16)
                        val partial = File(directory, "audio-$suffix.part")
                        activePartial = partial
                        val partialMeta = File(directory, "${partial.name}.meta.json")
                        directory.listFiles().orEmpty()
                            .filter { (it.name.endsWith(".part") || it.name.endsWith(".part.meta.json")) && it != partial && it != partialMeta }
                            .forEach(File::delete)
                        coordinator.onWorkerStage(spec.taskId, spec.attemptId, DownloadStatus.Downloading, expectedBytes = resource.bytes)
                        val sources = resource.scriptId?.let { LxSource.obtain(context) }
                        val transfer = AudioTransfer(
                            resource = resource,
                            partial = partial,
                            resourceFingerprint = fingerprint,
                            mediaHttpClient = resource.scriptId?.let { id ->
                                lxMediaClient.newBuilder().addInterceptor(requireNotNull(sources).http.interceptor(id, media = true)).build()
                            } ?: lxMediaClient,
                            authorize = resource.scriptId?.let { id ->
                                val scope = SourceRequestScope(SourceResumeKind.Download, spec.track.id, id)
                                return@let { target -> requireNotNull(sources).checkMediaAddress(id, target, scope) }
                            },
                        ) { needed ->
                            DownloadSpaceGuard.check(store.rootDir, needed)
                        }
                        try {
                            val result = transfer.downloadDetailed { p ->
                                coordinator.onWorkerProgress(spec.taskId, spec.attemptId, p.receivedBytes, p.expectedBytes, p.speedBytesPerSec)
                                onWorkProgress?.invoke(p.percent, p.receivedBytes, p.expectedBytes, p.speedBytesPerSec)
                            }
                            precomputedSha256 = result.sha256
                        } catch (error: InvalidAudioTransfer) {
                            partial.delete()
                            partialMeta.delete()
                            throw error
                        }
                        partial
                    }

                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (!coordinator.isAttemptActive(spec.taskId, spec.attemptId)) {
                        if (staging != activePartial) staging.delete()
                        return DownloadRunOutcome.Succeeded to null
                    }
                    coordinator.onWorkerStage(spec.taskId, spec.attemptId, DownloadStatus.Verifying)
                    verifyRights()
                    val meta = try {
                        DownloadExecutor.validateStagedAudio(
                            staging, spec.track, resource, spec.requestedQuality, spec.alwaysHighest, precomputedSha256,
                        )
                    } catch (error: IOException) {
                        staging.delete()
                        File(staging.parentFile, "${staging.name}.meta.json").delete()
                        throw error
                    }
                    if (!coordinator.isAttemptActive(spec.taskId, spec.attemptId)) {
                        if (staging != activePartial) staging.delete()
                        return DownloadRunOutcome.Succeeded to null
                    }
                    verifyRights()
                    if (!coordinator.completeAttempt(spec.taskId, spec.attemptId, staging, meta) && staging != activePartial) {
                        staging.delete()
                    }
                    DownloadRunOutcome.Succeeded to null
                }
            }
        } catch (error: CancellationException) {
            val bytes = activePartial?.takeIf(File::isFile)?.length() ?: 0L
            coordinator.onWorkerSuspended(spec.taskId, spec.attemptId, bytes)
            throw error
        } catch (error: AccountScopeChangedException) {
            val bytes = activePartial?.takeIf(File::isFile)?.length() ?: 0L
            coordinator.onWorkerWaitingAccount(spec.taskId, spec.attemptId, bytes)
            DownloadRunOutcome.PermanentFailure to (error.message ?: "等待原账号登录")
        } catch (error: IOException) {
            val failure = DownloadFailure.from(error)
            if (failure !in setOf(DownloadFailure.Network, DownloadFailure.Timeout) ||
                OfflineScope.isPlugin(spec.scope) || spec.runAttemptCount >= DownloadSchedulePolicy.MAX_TRANSFER_RETRIES ||
                !coordinator.isAttemptActive(spec.taskId, spec.attemptId)) throw error
            coordinator.onWorkerStage(spec.taskId, spec.attemptId, DownloadStatus.Queued)
            CodaLogger.event(LogModule.DOWNLOAD, "transfer.retry", LogLevel.WARN)
            DownloadRunOutcome.RetryableFailure to failure.message
        }
    }
}

internal object DownloadUidtScheduler {
    const val UIDT_SESSION_JOB_ID = 0x434F4410
    private const val SESSION_TOKEN = "download-session"

    @RequiresApi(34)
    fun token(params: JobParameters): String? = params.extras?.getString(SESSION_TOKEN)

    fun pendingToken(context: Context): String? {
        if (Build.VERSION.SDK_INT < 34) return null
        return runCatching {
            context.getSystemService(JobScheduler::class.java)?.getPendingJob(UIDT_SESSION_JOB_ID)
                ?.extras?.getString(SESSION_TOKEN)
        }.getOrNull()
    }

    fun scheduleSession(context: Context, token: String, estimatedDownloadBytes: Long, allowMetered: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        return runCatching { scheduleSessionApi34(context, token, estimatedDownloadBytes, allowMetered) }
            .onFailure { CodaLogger.event(LogModule.DOWNLOAD, "job.submit", LogLevel.ERROR) }
            .getOrDefault(false)
    }

    fun cancelSession(context: Context) {
        if (Build.VERSION.SDK_INT < 34) return
        runCatching { context.getSystemService(JobScheduler::class.java)?.cancel(UIDT_SESSION_JOB_ID) }
    }

    fun pendingReason(context: Context): Int? {
        if (Build.VERSION.SDK_INT < 34) return null
        return runCatching { context.getSystemService(JobScheduler::class.java)?.getPendingJobReason(UIDT_SESSION_JOB_ID) }
            .getOrNull()
    }

    @RequiresApi(34)
    private fun scheduleSessionApi34(context: Context, token: String, estimatedBytes: Long, allowMetered: Boolean): Boolean {
        if (context.checkSelfPermission(Manifest.permission.RUN_USER_INITIATED_JOBS) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        val netRequest = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .apply { if (!allowMetered) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
        val budget = DownloadSchedulePolicy.uidtNetworkBudget(estimatedBytes)
        val info = JobInfo.Builder(UIDT_SESSION_JOB_ID, ComponentName(context, DownloadUidtJobService::class.java))
            .setUserInitiated(true)
            .setExtras(PersistableBundle().apply { putString(SESSION_TOKEN, token) })
            .setRequiredNetwork(netRequest)
            .setEstimatedNetworkBytes(budget.downloadBytes, budget.uploadBytes)
            // AudioTransfer saves the resource identity before writing and resumes from complete file chunks.
            .setMinimumNetworkChunkBytes(budget.minimumChunkBytes)
            .build()
        return scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
    }
}

/** Owns the framework callbacks and the progress notification for one generation of a UIDT job. */
class DownloadUidtJobService : JobService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private class Run(val params: JobParameters, val token: String) {
        var job: Job? = null
    }
    private var active: Run? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (!RuntimeSafety.mode.extensions) return false
        if (Build.VERSION.SDK_INT < 34) return false
        val token = DownloadUidtScheduler.token(params)
        if (token == null) {
            // Jobs queued by earlier builds have no session identity. Startup recovers their catalog entries.
            serviceScope.launch { DownloadManager.obtain(applicationContext) }
            return false
        }
        if (active?.token == token || DownloadManager.obtainOrNull()?.expectsUidtStart(token) == false) return false
        active?.job?.cancel()
        active = null
        try {
            // Register before initializing the download catalog or resolving any track.
            setNotification(params, DownloadNotificationManager.NOTIFICATION_ID,
                DownloadNotificationManager.buildUidtBootstrapNotification(applicationContext), JOB_END_NOTIFICATION_POLICY_DETACH)
        } catch (error: RuntimeException) {
            CodaLogger.event(LogModule.DOWNLOAD, "job.notification", LogLevel.ERROR)
            main.post { DownloadManager.obtainOrNull()?.onUidtSessionFinished(token) }
            return false
        }
        val run = Run(params, token)
        active = run
        // JobServiceEngine posts setNotification to the main looper. Let it register before claiming tracks.
        main.post { if (active === run) startRun(run) }
        return true
    }

    @RequiresApi(34)
    private fun startRun(run: Run) {
        run.job = serviceScope.launch {
            var manager: DownloadManager? = null
            try {
                manager = DownloadManager.obtain(applicationContext)
                if (manager.onUidtSessionStarting(run.token)) {
                    manager.awaitInitialized()
                    if (manager.onUidtSessionRunning(run.token)) drain(manager, run)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                CodaLogger.event(LogModule.DOWNLOAD, "job.session", LogLevel.ERROR)
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (active === run) {
                        active = null
                        runCatching { jobFinished(run.params, false) }
                        // JobServiceEngine enqueues the finish callback on this same looper.
                        // Release the manager's reservation after posting that acknowledgement.
                        main.post { manager?.onUidtSessionFinished(run.token) }
                    }
                }
            }
        }
    }

    @OptIn(FlowPreview::class)
    @RequiresApi(34)
    private suspend fun drain(manager: DownloadManager, run: Run) = coroutineScope {
        val report = launch {
            manager.tasks.sample(450L).collect { tasks ->
                val snapshot = DownloadNotificationFormatter.summarize(tasks) ?: return@collect
                withContext(Dispatchers.Main.immediate) {
                    if (active === run && manager.isUidtRunning(run.token)) {
                        runCatching {
                            setNotification(run.params, DownloadNotificationManager.NOTIFICATION_ID,
                                DownloadNotificationManager.buildProgressNotification(applicationContext, snapshot),
                                JOB_END_NOTIFICATION_POLICY_DETACH)
                        }.onFailure { CodaLogger.event(LogModule.DOWNLOAD, "job.notification", LogLevel.WARN) }
                    }
                }
            }
        }
        try {
            val workers = List(manager.settings.value.maxConcurrency.coerceIn(1, 4)) {
                launch {
                    while (true) {
                        val task = manager.claimNextQueuedTaskForUidt(run.token) ?: break
                        executeClaim(manager, run.token, task)
                    }
                }
            }
            workers.joinAll()
        } finally {
            report.cancel()
        }
    }

    private suspend fun executeClaim(manager: DownloadManager, token: String, task: DownloadTaskRecord) {
        var attempt = task
        while (manager.isAttemptActive(attempt.id, attempt.attemptId)) {
            val spec = DownloadRunSpec(attempt.id, attempt.attemptId, attempt.scope, attempt.track,
                attempt.requestedQuality, attempt.alwaysHighest, attempt.replaceExisting, attempt.selection, attempt.retries)
            val (outcome, message) = DownloadTaskRunner.execute(applicationContext, spec)
            if (outcome != DownloadRunOutcome.RetryableFailure) return
            if (attempt.retries >= DownloadSchedulePolicy.MAX_TRANSFER_RETRIES) {
                manager.onWorkerFailed(attempt.id, attempt.attemptId, DownloadStatus.Failed,
                    message?.takeIf(String::isNotBlank) ?: "下载重试次数已用完")
                return
            }
            attempt = manager.retryUidtAttempt(token, attempt.attemptId) ?: return
            delay(1_000L * attempt.retries)
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val run = active?.takeIf { it.token == DownloadUidtScheduler.token(params) } ?: return false
        active = null
        run.job?.cancel()
        val manager = DownloadManager.obtainOrNull() ?: return false
        val retry = manager.onUidtSessionStopped(run.token, params.stopReason)
        if (!retry) main.post { manager.onUidtSessionFinished(run.token) }
        return retry
    }

    override fun onDestroy() {
        val abandoned = active
        active = null
        serviceScope.cancel()
        abandoned?.let { DownloadManager.obtainOrNull()?.onUidtSessionFinished(it.token) }
        super.onDestroy()
    }
}
