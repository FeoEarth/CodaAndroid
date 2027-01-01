// SPDX-License-Identifier: AGPL-3.0-or-later
// Dedicated cross-platform download coordinator, decoupled from CodaModel.
package org.feoearth.coda

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.work.WorkInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal data class DownloadProbeOption(
    val quality: AudioQuality,
    val bitrate: Int? = null,
    val estimatedBitrate: Boolean = false,
    val mime: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bytes: Long? = null,
    val sourceId: String? = null,
    val sourceName: String? = null,
    val provider: MusicProvider? = null,
    val sourceRevision: String? = null,
    val matchedTrackId: String? = null,
    val requestedToken: String? = null,
    val requestedTokens: Set<String> = emptySet(),
    val resourceIdentity: String? = null,
    val channels: Int? = null,
    val durationMs: Long? = null,
    val fileId: String? = null,
    val exactSelectable: Boolean = false,
) {
    fun selection(mode: DownloadSelectionMode): DownloadSourceSelection {
        val effectiveMode = if (!exactSelectable &&
            (mode == DownloadSelectionMode.Exact || mode == DownloadSelectionMode.Resolved)
        ) DownloadSelectionMode.Source else mode
        return when (effectiveMode) {
        DownloadSelectionMode.Automatic -> DownloadSourceSelection.Automatic
        DownloadSelectionMode.Source -> DownloadSourceSelection(mode = effectiveMode, sourceId = sourceId, provider = provider,
            sourceRevision = sourceRevision, matchedTrackId = matchedTrackId)
        DownloadSelectionMode.Exact, DownloadSelectionMode.Resolved -> DownloadSourceSelection(
            mode = effectiveMode, sourceId = sourceId, provider = provider, sourceRevision = sourceRevision,
            matchedTrackId = matchedTrackId, requestedToken = requestedToken,
            resourceIdentity = resourceIdentity, actualQuality = quality, mime = mime,
            bitrate = bitrate, estimatedBitrate = estimatedBitrate, sampleRate = sampleRate,
            bitDepth = bitDepth, channels = channels, bytes = bytes, durationMs = durationMs, fileId = fileId,
        )
        }
    }

    fun toDetectedQuality(): DetectedQuality = DetectedQuality(
        quality = quality,
        bitrate = bitrate,
        estimated = estimatedBitrate,
        mime = mime,
        sampleRate = sampleRate,
        bitDepth = bitDepth,
    )
}

internal data class DownloadProbeMeasurement(
    val resolverAttempts: Int,
    val firstAvailableMs: Long?,
    val elapsedMs: Long,
)

internal fun downloadProbeOptionKey(option: DownloadProbeOption): List<String> = listOf(
    option.sourceId.orEmpty(), option.provider?.name.orEmpty(),
    option.resourceIdentity?.takeIf(String::isNotBlank)
        ?: option.fileId?.takeIf(String::isNotBlank)
        ?: listOf(option.sourceRevision.orEmpty(), option.matchedTrackId.orEmpty(), option.requestedToken.orEmpty(),
            option.quality.wire, option.mime.orEmpty(), option.sampleRate?.toString().orEmpty(),
            option.bitDepth?.toString().orEmpty(), option.channels?.toString().orEmpty()).joinToString("|"),
)

internal fun mergeDownloadProbeOptions(
    existing: List<DownloadProbeOption>,
    incoming: List<DownloadProbeOption>,
): List<DownloadProbeOption> {
    val merged = LinkedHashMap<List<String>, DownloadProbeOption>()
    (existing + incoming).forEach { option ->
        val key = downloadProbeOptionKey(option)
        val previous = merged[key]
        val aliases = option.requestedTokens + listOfNotNull(option.requestedToken) +
            previous?.requestedTokens.orEmpty() + listOfNotNull(previous?.requestedToken)
        merged[key] = option.copy(requestedTokens = aliases)
    }
    return merged.values.toList()
}

/** Counts calls made by the option resolver; it deliberately does not claim to count HTTP requests. */
internal class DownloadProbeMetrics(
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val startedAt = elapsedRealtimeMs()
    private val resolverAttempts = AtomicInteger()
    private val firstAvailableAt = AtomicLong(-1L)

    fun recordResolverAttempt() {
        resolverAttempts.incrementAndGet()
    }

    fun markAvailable() {
        firstAvailableAt.compareAndSet(-1L, (elapsedRealtimeMs() - startedAt).coerceAtLeast(0L))
    }

    fun snapshot(): DownloadProbeMeasurement {
        val first = firstAvailableAt.get().takeIf { it >= 0L }
        return DownloadProbeMeasurement(
            resolverAttempts = resolverAttempts.get(),
            firstAvailableMs = first,
            elapsedMs = (elapsedRealtimeMs() - startedAt).coerceAtLeast(0L),
        )
    }
}

internal fun resolveCustomDownloadPlatform(
    capabilities: Set<String>,
    selectedProvider: MusicProvider?,
    trackProvider: MusicProvider?,
): MusicProvider? {
    return CustomSourceScript.platforms(trackProvider, capabilities, selectedProvider)
        .firstNotNullOfOrNull(CustomSourceScript::provider)
}

internal fun resolvedCustomDownloadPlatformAllowed(
    capabilities: Set<String>,
    selectedProvider: MusicProvider?,
    resolvedProvider: MusicProvider?,
): Boolean {
    val resolved = resolvedProvider ?: return false
    if (selectedProvider != null && selectedProvider != resolved) return false
    return CustomSourceScript.scriptKey(CustomSourceScript.platform(resolved), capabilities) != null
}

internal fun automaticDownloadPlaceholderScope(
    hasEnabledCustomSource: Boolean,
    preferredOfficialScope: String?,
    activeOfficialScopes: List<String> = emptyList(),
): String? = if (hasEnabledCustomSource) OfflineScope.CUSTOM_SOURCE
else preferredOfficialScope ?: activeOfficialScopes.firstOrNull()

internal fun normalizeCustomSourceSelection(
    selection: DownloadSourceSelection,
    trackProvider: MusicProvider?,
    capabilities: Set<String>,
): DownloadSourceSelection? {
    if (selection.sourceId == null) return selection
    if (selection.mode == DownloadSelectionMode.Source && selection.provider == null) {
        return selection.takeIf { CustomSourceScript.platforms(trackProvider, capabilities).isNotEmpty() }
    }
    val provider = resolveCustomDownloadPlatform(capabilities, selection.provider, trackProvider) ?: return null
    return selection.copy(provider = provider)
}

internal data class WorkSnapshot(
    val workName: String,
    val attemptTag: String?,
    val state: WorkInfo.State,
    val receivedBytes: Long = 0L,
    val expectedBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val errorMessage: String? = null,
)
internal fun selectFailedDownloadTaskForResume(
    tasks: List<DownloadTaskRecord>,
    resume: SourceResume,
    declaredPlatforms: Set<String>,
): DownloadTaskRecord? {
    val trackId = resume.trackId?.takeIf(String::isNotBlank) ?: return null
    if (resume.sourceId.isBlank() || resume.kind != SourceResumeKind.Download) return null
    return tasks.firstOrNull { task ->
        val awaitingResolution = task.selection.mode == DownloadSelectionMode.Automatic &&
            task.selection.sourceId == null && task.selection.provider == null
        task.status in setOf(DownloadStatus.Failed, DownloadStatus.Unavailable) &&
            (task.scope == OfflineScope.CUSTOM_SOURCE || awaitingResolution) &&
            task.track.id == trackId && sourceResumeMatchesDownloadSelection(
                task.selection, resume, declaredPlatforms,
            )
    }
}

internal fun sourceResumeMatchesDownloadSelection(
    selection: DownloadSourceSelection,
    resume: SourceResume,
    declaredPlatforms: Set<String>,
): Boolean {
    if (resume.kind != SourceResumeKind.Download || resume.sourceId.isBlank()) return false
    val provider = resume.customProvider ?: return false
    val platform = CustomSourceScript.platform(provider) ?: return false
    if (CustomSourceScript.scriptKey(platform, declaredPlatforms) == null) return false

    val awaitingResolution = selection.mode == DownloadSelectionMode.Automatic &&
        selection.sourceId == null && selection.provider == null
    if (awaitingResolution) return true
    if (selection.sourceId != resume.sourceId) return false
    val providerMatches = selection.provider == provider ||
        selection.mode == DownloadSelectionMode.Source && selection.provider == null
    if (!providerMatches) return false
    if (selection.requestedToken != null && selection.requestedToken != resume.requestedToken) return false
    if (selection.resourceIdentity != null && selection.resourceIdentity != resume.resourceIdentity) return false
    if (selection.isExact && (
            selection.provider != provider || selection.requestedToken.isNullOrBlank() ||
                selection.requestedToken != resume.requestedToken || selection.resourceIdentity.isNullOrBlank() ||
                selection.resourceIdentity != resume.resourceIdentity
            )) return false
    return true
}

internal fun selectionAfterDownloadResume(
    selection: DownloadSourceSelection,
    resume: SourceResume,
    declaredPlatforms: Set<String>,
    currentRevision: String,
): DownloadSourceSelection? {
    if (!sourceResumeMatchesDownloadSelection(selection, resume, declaredPlatforms)) return null
    val awaitingResolution = selection.mode == DownloadSelectionMode.Automatic &&
        selection.sourceId == null && selection.provider == null
    if (awaitingResolution) return selection
    if (selection.sourceId != resume.sourceId) return null
    return selection.copy(sourceRevision = currentRevision)
}

internal fun moveAutomaticCollectionClaims(
    records: List<DownloadCollectionRecord>,
    fromScope: String,
    toScope: String,
    trackId: String,
    owners: Set<String>,
    provider: MusicProvider,
): List<DownloadCollectionRecord> {
    if (fromScope == toScope) return records
    var moved = records
    for (owner in owners - OfflineStore.MANUAL_OWNER) {
        val source = moved.firstOrNull { it.id == owner && it.scope == fromScope && trackId in it.trackIds } ?: continue
        moved = moved.filterNot { it === source }.toMutableList().apply {
            val remaining = source.trackIds.filterNot { it == trackId }
            if (remaining.isNotEmpty()) add(source.copy(trackIds = remaining))
            val targetIndex = indexOfFirst { it.id == owner && it.scope == toScope }
            if (targetIndex >= 0) {
                val target = this[targetIndex]
                this[targetIndex] = target.copy(provider = provider, trackIds = (target.trackIds + trackId).distinct())
            } else {
                add(source.copy(provider = provider, trackIds = listOf(trackId), scope = toScope))
            }
        }
    }
    return moved
}

/**
 * Pure, deterministic state transition helpers for [DownloadManager], enabling
 * thorough unit testing of account isolation, WaitingAccount recovery, process
 * restart reconciliation, and attemptId fencing without Android WorkManager.
 */
internal object DownloadStateReconciler {
    fun visibleTasks(tasks: List<DownloadTaskRecord>, activeScopes: Set<String>): List<DownloadTaskRecord> {
        if (activeScopes.isEmpty()) return emptyList()
        return tasks.filter { it.scope in activeScopes }.sortedWith(
            compareByDescending<DownloadTaskRecord> { it.status.isWorking }
                .thenByDescending { it.status == DownloadStatus.Queued }
                .thenBy { it.createdAt }
        )
    }

    data class ScopeTransitionResult(
        val tasks: List<DownloadTaskRecord>,
        val workToCancel: List<String>,
        val changed: Boolean,
    )

    fun applyAccountScopes(
        tasks: List<DownloadTaskRecord>,
        activeScopes: Set<String>,
        network: DownloadNetworkState,
        now: Long = System.currentTimeMillis(),
    ): ScopeTransitionResult {
        val toCancel = mutableListOf<String>()
        var changed = false
        val updated = tasks.map { task ->
            val scopeActive = task.scope in activeScopes
            when {
                !scopeActive && task.status.isInProgress -> {
                    changed = true
                    toCancel += AudioDownloadWorker.name(task.scope, task.track.id)
                    task.copy(
                        status = DownloadStatus.WaitingAccount,
                        attemptId = null,
                        speedBytesPerSec = 0L,
                        errorMessage = null,
                        updatedAt = now,
                    )
                }
                scopeActive && task.status == DownloadStatus.WaitingAccount -> {
                    changed = true
                    val nextStatus = if (network.permits(task.allowsMetered)) DownloadStatus.Queued else DownloadStatus.WaitingNetwork
                    task.copy(
                        status = nextStatus,
                        attemptId = null,
                        errorMessage = null,
                        updatedAt = now,
                    )
                }
                else -> task
            }
        }
        return ScopeTransitionResult(updated, toCancel, changed)
    }

    fun reconcileStartup(
        tasks: List<DownloadTaskRecord>,
        liveSnapshots: List<WorkSnapshot>,
        activeScopes: Set<String>,
        isStored: (String, String) -> Boolean,
        now: Long = System.currentTimeMillis(),
    ): List<DownloadTaskRecord> {
        return tasks.mapNotNull { task ->
            if (task.status == DownloadStatus.Complete || task.status == DownloadStatus.Cancelled) return@mapNotNull null
            if (!task.replaceExisting && isStored(task.scope, task.track.id)) return@mapNotNull null
            val workName = AudioDownloadWorker.name(task.scope, task.track.id)
            val expectedAttemptTag = task.attemptId?.let(AudioDownloadWorker::attemptTag)
            val matching = if (expectedAttemptTag != null) {
                liveSnapshots.firstOrNull { it.attemptTag == expectedAttemptTag }
            } else if (task.status.isWorking) {
                liveSnapshots.firstOrNull { it.workName == workName && !it.state.isFinished }
            } else null
            val scopeActive = task.scope in activeScopes
            when {
                matching != null && !matching.state.isFinished -> {
                    if (!scopeActive) {
                        task.copy(status = DownloadStatus.WaitingAccount, attemptId = null, speedBytesPerSec = 0L, updatedAt = now)
                    } else {
                        val nextStatus = if (matching.state == WorkInfo.State.RUNNING && matching.receivedBytes > 0L) {
                            DownloadStatus.Downloading
                        } else if (matching.state != WorkInfo.State.RUNNING) {
                            DownloadStatus.Queued
                        } else {
                            DownloadStatus.Resolving
                        }
                        task.copy(
                            status = nextStatus,
                            attemptId = task.attemptId ?: matching.attemptTag?.removePrefix("attempt:"),
                            receivedBytes = maxOf(task.receivedBytes, matching.receivedBytes),
                            expectedBytes = maxOf(task.expectedBytes, matching.expectedBytes),
                            speedBytesPerSec = if (matching.state == WorkInfo.State.RUNNING) matching.speedBytesPerSec else 0L,
                            updatedAt = now,
                        )
                    }
                }
                matching != null && matching.state == WorkInfo.State.SUCCEEDED && isStored(task.scope, task.track.id) -> null
                task.occupiesDownloadSlot -> {
                    val nextStatus = if (scopeActive) DownloadStatus.Queued else DownloadStatus.WaitingAccount
                    task.copy(status = nextStatus, attemptId = null, speedBytesPerSec = 0L, updatedAt = now)
                }
                scopeActive && task.status == DownloadStatus.WaitingAccount -> {
                    task.copy(status = DownloadStatus.Queued, attemptId = null, updatedAt = now)
                }
                !scopeActive && task.status.isInProgress -> {
                    task.copy(status = DownloadStatus.WaitingAccount, attemptId = null, speedBytesPerSec = 0L, updatedAt = now)
                }
                else -> task
            }
        }
    }

    data class LiveReconcileResult(
        val tasks: List<DownloadTaskRecord>,
        val changed: Boolean,
        val needSchedule: Boolean,
    )

    fun reconcileLiveWork(
        tasks: List<DownloadTaskRecord>,
        snapshots: List<WorkSnapshot>,
        isStored: (String, String) -> Boolean,
        now: Long = System.currentTimeMillis(),
    ): LiveReconcileResult {
        var changed = false
        var needSchedule = false
        val updated = tasks.mapNotNull { task ->
            val attempt = task.attemptId ?: return@mapNotNull task
            val attemptTag = AudioDownloadWorker.attemptTag(attempt)
            // Strict attemptId matching prevents stale finished WorkInfos from clobbering retried tasks!
            val info = snapshots.firstOrNull { it.attemptTag == attemptTag }
                ?: return@mapNotNull task
            when (info.state) {
                // The in-process runner owns progress. WorkManager can replay an older progress
                // snapshot after verification and would otherwise overwrite it and rewrite the catalog.
                WorkInfo.State.RUNNING -> task
                WorkInfo.State.SUCCEEDED -> {
                    if (isStored(task.scope, task.track.id)) {
                        changed = true
                        needSchedule = true
                        null
                    } else if (task.occupiesDownloadSlot) {
                        changed = true
                        needSchedule = true
                        task.copy(status = DownloadStatus.Failed, attemptId = null, speedBytesPerSec = 0L,
                            errorMessage = "下载任务结束时未找到离线文件", updatedAt = now)
                    } else task
                }
                WorkInfo.State.FAILED -> {
                    if (task.status.isWorking || task.status == DownloadStatus.Queued) {
                        changed = true
                        needSchedule = true
                        task.copy(
                            status = DownloadStatus.Failed,
                            attemptId = null,
                            speedBytesPerSec = 0L,
                            errorMessage = info.errorMessage ?: task.errorMessage ?: "下载失败",
                            updatedAt = now,
                        )
                    } else task
                }
                WorkInfo.State.CANCELLED -> {
                    if (task.occupiesDownloadSlot) {
                        changed = true
                        needSchedule = true
                        task.copy(
                            status = DownloadStatus.Paused,
                            attemptId = null,
                            speedBytesPerSec = 0L,
                            updatedAt = now,
                        )
                    } else task
                }
                else -> task
            }
        }
        return LiveReconcileResult(updated, changed, needSchedule)
    }
}

internal class DownloadManager private constructor(
    private val context: Context,
    private val preferences: SharedPreferences,
    internal val store: OfflineStore,
    internal val metadataStore: OfflineMetadataStore,
    private val catalogStore: DownloadCatalogStore,
    private val lyricCache: LyricCache,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val dispatch = DownloadDispatch(context, scope) { task ->
        onWorkerFailed(task.id, task.attemptId, DownloadStatus.Failed, "无法启动后台下载，请重试")
    }
    private val work get() = dispatch.work
    private val lock = Any()
    private val initialized = CompletableDeferred<Unit>()
    private val metadataRecoveryRunning = AtomicBoolean(false)
    @Volatile private var appInForeground: Boolean = false
    private val uidt = DownloadUidtSession()
    private var uidtWatchdog: Job? = null
    private val queue = DownloadQueue(catalogStore)
    private var catalog by queue::catalog
    val tasks = queue.tasks
    val collections = queue.collections

    private val downloadedFlow = MutableStateFlow<List<OfflineAudioRecord>>(emptyList())
    val downloaded: StateFlow<List<OfflineAudioRecord>> = downloadedFlow.asStateFlow()

    private val settingsFlow = MutableStateFlow(readSettings(preferences, context))
    val settings: StateFlow<DownloadSettingsState> = settingsFlow.asStateFlow()

    private val networkFlow = MutableStateFlow(readNetworkState(context))
    val network: StateFlow<DownloadNetworkState> = networkFlow.asStateFlow()

    private val scopeRevision = java.util.concurrent.atomic.AtomicLong()
    private var scopesPublished = false
    private val activeScopesFlow = MutableStateFlow<List<String>>(emptyList())
    val activeScopes = activeScopesFlow.asStateFlow()
    val offlineLibrary: StateFlow<DownloadedLibrarySnapshot?> = flow {
        awaitInitialized()
        emitAll(combine(activeScopes, downloaded, collections) { scopes, records, saved ->
            val library = withContext(Dispatchers.Default) {
                DownloadedLibrary(records.filter { it.scope in scopes || it.deviceOwned }, saved).also { index ->
                    DownloadCategory.entries.forEach(index::count)
                }
            }
            DownloadedLibrarySnapshot(scopes, library)
        })
    }.stateIn(scope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), null)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onNetworkChanged()
        override fun onLost(network: Network) = onNetworkChanged()
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = onNetworkChanged()
    }

    private val playbackChanges = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key.startsWith("playback-wifi-") || key.startsWith("playback-cellular-")) {
            scope.launch { scheduleNext() }
        }
    }

    init {
        if (RuntimeSafety.mode.extensions) {
            registerNetworkMonitor()
            preferences.registerOnSharedPreferenceChangeListener(playbackChanges)
        }
        if (RuntimeSafety.mode.extensions) scope.launch {
            LxSource.obtain(context).access.resumes.collect { resume ->
                if (resume.kind != SourceResumeKind.Download || resume.trackId == null) return@collect
                val lx = LxSource.obtain(context)
                val source = lx.find(resume.sourceId)?.takeIf(CustomAudioSource::enabled) ?: return@collect
                val declaredPlatforms = source.capabilities.keys
                val task = synchronized(lock) {
                    selectFailedDownloadTaskForResume(catalog.tasks, resume, declaredPlatforms)
                }
                if (task != null) {
                    val currentSource = lx.find(resume.sourceId)?.takeIf(CustomAudioSource::enabled)
                        ?: return@collect
                    val currentRevision = lx.sourceRevision(resume.sourceId) ?: return@collect
                    val currentPlatforms = currentSource.capabilities.keys
                    val shouldRetry = synchronized(lock) {
                        val current = catalog.tasks.firstOrNull { it.id == task.id && it.status.canResume }
                            ?: return@synchronized false
                        val resumedSelection = selectionAfterDownloadResume(
                            current.selection, resume, currentPlatforms, currentRevision,
                        ) ?: return@synchronized false
                        if (resumedSelection.sourceRevision != current.selection.sourceRevision) {
                            val updated = current.copy(
                                selection = resumedSelection,
                                updatedAt = System.currentTimeMillis(),
                            )
                            updateTasksLocked(catalog.tasks.map { if (it.id == current.id) updated else it })
                        }
                        true
                    }
                    if (shouldRetry) retry(task.id, userInitiated = false)
                }
            }
        }
        scope.launch {
            try {
                store.ensureLoaded()
                val restored = resolveActiveDownloadScopes()
                synchronized(lock) {
                    if (!scopesPublished) activeScopesFlow.value = restored
                }
                if (!RuntimeSafety.mode.extensions) {
                    // Read-only catalog for offline playback. Reconciliation and cleanup wait
                    // for the next normal launch, including tasks interrupted mid-transfer.
                    synchronized(lock) {
                        catalog = catalogStore.load()
                        publishLocked()
                    }
                    publishDownloadedRecords()
                    return@launch
                }
                val liveInfos = runCatching {
                    work.getWorkInfosByTag(AudioDownloadWorker.TAG).get(8, TimeUnit.SECONDS)
                }.getOrDefault(emptyList())
                val snapshots = liveInfos.map(::toSnapshot)
                val toCancel = mutableListOf<DownloadTaskRecord>()
                val activeKeys: Set<Pair<String, String>>
                val activeIds: Set<String>
                synchronized(lock) {
                    if (uidt.current == null) DownloadUidtScheduler.pendingToken(context)?.let { token ->
                        uidt.reserve(token)?.let(::watchUidtStartLocked)
                    }
                    val loaded = catalogStore.load()
                    val initialScopes = activeScopesFlow.value
                    val recovered = DownloadStateReconciler.reconcileStartup(
                        tasks = loaded.tasks,
                        liveSnapshots = snapshots,
                        activeScopes = initialScopes.toSet(),
                        isStored = { s, id -> store.record(s, id) != null },
                    )
                    // Cancel any background WorkManager workers belonging to inactive scopes
                    val activeSet = initialScopes.toSet()
                    loaded.tasks.filterTo(toCancel) { it.scope !in activeSet }
                    catalog = if (recovered != loaded.tasks) {
                        loaded.copy(revision = loaded.revision + 1, tasks = recovered).also {
                            runCatching { catalogStore.save(it) }
                        }
                    } else loaded
                    activeKeys = catalog.tasks
                        .filter { it.status.isActiveOrPending }
                        .map { it.scope to it.track.id }
                        .toSet()
                    activeIds = catalog.tasks
                        .filter { it.status.isActiveOrPending }
                        .map(DownloadTaskRecord::id)
                        .toSet()
                    publishLocked(forceNotification = true)
                }
                toCancel.distinctBy { it.scope to it.track.id }.forEach { task ->
                    if (task.scope !in activeScopesFlow.value) {
                        cancelWorker(task)
                    }
                }
                store.reconcileAndCleanupResiduals(activeKeys, activeIds)
                publishDownloadedRecords()
            } finally {
                initialized.complete(Unit)
            }
            scheduleNext()
            scope.launch {
                tasks.collect { dispatch.watch(it) }
            }
            scope.launch { CacheCoordinator.enforceGlobalLimits(context, reconcileOffline = false) }
            recoverMissingOfflineMetadata()
            work.getWorkInfosByTagFlow(AudioDownloadWorker.TAG).collect { infos ->
                reconcileWorkInfos(infos)
            }
        }
    }

    internal val isAppInForeground: Boolean get() = appInForeground

    fun setAppInForeground(foreground: Boolean) {
        appInForeground = foreground
        if (foreground) scope.launch { scheduleNext() }
    }

    suspend fun awaitInitialized() {
        initialized.await()
    }

    fun followPlaybackQuality() {
        preferences.edit().putBoolean(PREF_FOLLOW_PLAYBACK, true).apply()
        settingsFlow.value = readSettings(preferences, context)
    }

    fun updateDefaultQuality(quality: AudioQuality, alwaysHighest: Boolean) {
        preferences.edit()
            .putBoolean(PREF_FOLLOW_PLAYBACK, false)
            .putString(PREF_QUALITY, quality.wire)
            .putBoolean(PREF_ALWAYS_HIGHEST, alwaysHighest)
            .apply()
        settingsFlow.value = readSettings(preferences, context)
    }

    fun updateAllowMetered(allow: Boolean) {
        preferences.edit().putBoolean(PREF_ALLOW_METERED, allow).apply()
        settingsFlow.value = readSettings(preferences, context)
        if (allow) resumeWaitingForNetwork() else scheduleNext()
    }

    private fun resumeWaitingForNetwork() {
        synchronized(lock) {
            val scopes = activeScopesFlow.value.toSet()
            updateTasksLocked(catalog.tasks.map {
                if (it.scope in scopes && it.status == DownloadStatus.WaitingNetwork) it.copy(allowsMetered = true) else it
            })
        }
        scheduleNext()
    }

    fun updateMaxConcurrency(count: Int) {
        val clamped = count.coerceIn(1, 4)
        preferences.edit().putInt(PREF_MAX_CONCURRENCY, clamped).apply()
        settingsFlow.value = readSettings(preferences, context)
        scheduleNext()
    }

    private fun publishDownloadedRecords() {
        val scopes = activeScopesFlow.value
        // Completed plugin downloads remain local. Keep inactive scopes out of the worker queue.
        val completed = store.allRecords().filter { it.deviceOwned }.map { it.scope }.distinct()
        val records = store.records(scopes + completed).filter { it.deviceOwned || it.scope in scopes }
        synchronized(lock) {
            if (activeScopesFlow.value == scopes) downloadedFlow.value = records
        }
    }

    fun refreshAccountScopes(scopes: List<String>? = null) {
        val ticket = scopeRevision.incrementAndGet()
        scope.launch {
            val normalized = (scopes ?: resolveActiveDownloadScopes()).distinct()
            synchronized(lock) {
                if (scopeRevision.get() != ticket) return@launch
                scopesPublished = true
                activeScopesFlow.value = normalized
                downloadedFlow.value = downloadedFlow.value.filter { it.scope in normalized || it.deviceOwned }
            }
            initialized.await()
            if (!RuntimeSafety.mode.extensions) {
                publishDownloadedRecords()
                return@launch
            }
            store.ensureLoaded()
            val net = readNetworkState(context)
            networkFlow.value = net
            val toCancel: List<DownloadTaskRecord>
            synchronized(lock) {
                if (scopeRevision.get() != ticket || activeScopesFlow.value != normalized) return@launch
                val result = DownloadStateReconciler.applyAccountScopes(
                    tasks = catalog.tasks,
                    activeScopes = normalized.toSet(),
                    network = net,
                )
                toCancel = catalog.tasks.filter { it.scope !in normalized && it.status.isInProgress }
                if (result.changed) {
                    catalog = catalog.copy(revision = catalog.revision + 1, tasks = result.tasks)
                    saveCatalogLocked()
                }
                cancelUnusedUidtLocked(catalog.tasks)
                publishLocked(forceNotification = true)
            }
            toCancel.forEach { if (scopeRevision.get() == ticket && it.scope !in activeScopesFlow.value) cancelWorker(it) }
            if (scopeRevision.get() != ticket) return@launch
            publishDownloadedRecords()
            scheduleNext()
            recoverMissingOfflineMetadata()
        }
    }

    fun downloadScope(track: Track, selection: DownloadSourceSelection = DownloadSourceSelection.Automatic): String? {
        if (track.localUri != null || track.privateCloud) return null
        if (selection.sourceId != null) {
            val source = LxSource.obtain(context).sources.value.firstOrNull { it.id == selection.sourceId && it.enabled } ?: return null
            val normalized = normalizeCustomSourceSelection(selection, track.playbackProvider, source.capabilities.keys) ?: return null
            if (normalized.provider == null && normalized.mode != DownloadSelectionMode.Source) return null
            return OfflineScope.CUSTOM_SOURCE
        }
        val directory = readPlatformDirectory(preferences)
        val provider = selection.provider ?: track.playbackProvider
        val officialScope = if (provider != null && provider !in directory.disabled) {
            PlatformDownloadAuthorization.activeDownloadScope(context, provider)
        } else null
        if (selection.mode != DownloadSelectionMode.Automatic) return officialScope
        val hasSource = LxSource.obtain(context).sources.value.any { it.enabled && it.capabilities.isNotEmpty() }
        val activeOfficialScopes = directory.order
            .filter { !it.foreignAudio() && PluginHub.allowed(it, "automatic") }
            .mapNotNull { PlatformDownloadAuthorization.activeDownloadScope(context, it) }
        return automaticDownloadPlaceholderScope(hasSource, officialScope, activeOfficialScopes)
    }

    fun canDownload(track: Track): Boolean = RuntimeSafety.mode.extensions && downloadScope(track) != null

    internal fun claimedTask(spec: DownloadRunSpec): DownloadTaskRecord? = synchronized(lock) {
        catalog.tasks.firstOrNull { it.attemptId == spec.attemptId && (spec.attemptId != null || it.id == spec.taskId) &&
            it.track.id == spec.track.id && it.scope in activeScopesFlow.value && it.occupiesDownloadSlot }
    }

    internal fun bindAutomaticTask(
        taskId: String,
        attemptId: String?,
        candidate: AutomaticDownloadCandidate,
    ): DownloadTaskRecord? = synchronized(lock) {
        val task = catalog.tasks.firstOrNull { it.id == taskId && it.attemptId == attemptId } ?: return@synchronized null
        if (task.selection.mode != DownloadSelectionMode.Automatic || !task.occupiesDownloadSlot) return@synchronized null
        val active = activeScopesFlow.value.toSet()
        if (candidate.scope !in active) throw AccountScopeChangedException(candidate.scope)

        val stored = store.record(candidate.scope, task.track.id)
        if (stored != null && !task.replaceExisting) {
            store.retainOwners(candidate.scope, task.track.id, task.retainedBy)
            val collections = moveAutomaticCollectionClaims(
                catalog.collections, task.scope, candidate.scope, task.track.id, task.retainedBy, candidate.provider,
            )
            catalog = catalog.copy(
                revision = catalog.revision + 1,
                tasks = catalog.tasks.filterNot { it.id == task.id },
                collections = collections,
            )
            saveCatalogLocked()
            publishLocked(forceNotification = true)
            scope.launch { publishDownloadedRecords() }
            return@synchronized null
        }

        val targetId = DownloadTaskRecord.taskId(candidate.scope, task.track.id)
        val collision = catalog.tasks.firstOrNull { it.id == targetId && it.id != task.id }
        if (collision != null && collision.occupiesDownloadSlot && !task.replaceExisting) {
            val updatedCollision = collision.copy(retainedBy = collision.retainedBy + task.retainedBy, updatedAt = System.currentTimeMillis())
            val nextTasks = catalog.tasks.filterNot { it.id == task.id }.map {
                if (it.id == collision.id) updatedCollision else it
            }
            val collections = moveAutomaticCollectionClaims(
                catalog.collections, task.scope, candidate.scope, task.track.id, task.retainedBy, candidate.provider,
            )
            catalog = catalog.copy(revision = catalog.revision + 1, tasks = nextTasks, collections = collections)
            saveCatalogLocked()
            publishLocked(forceNotification = true)
            return@synchronized null
        }

        if (collision != null) cancelWorker(collision)
        val net = readNetworkState(context)
        val existingOwners = collision?.retainedBy.orEmpty()
        val replacementSourceScope = (task.replacementSourceScope ?: task.scope)
            .takeIf { task.replaceExisting && it != candidate.scope }
        val resolved = task.copy(
            id = targetId,
            scope = candidate.scope,
            selection = candidate.selection,
            status = if (net.permits(task.allowsMetered)) DownloadStatus.Resolving else DownloadStatus.WaitingNetwork,
            receivedBytes = 0L,
            expectedBytes = 0L,
            speedBytesPerSec = 0L,
            errorMessage = null,
            retries = 0,
            retainedBy = task.retainedBy + existingOwners,
            replacementSourceScope = replacementSourceScope,
            attemptId = attemptId.takeIf { net.permits(task.allowsMetered) },
            updatedAt = System.currentTimeMillis(),
        )
        val nextTasks = catalog.tasks.filterNot { it.id == collision?.id }.map { if (it.id == task.id) resolved else it }
        val collections = if (replacementSourceScope != null) catalog.collections else moveAutomaticCollectionClaims(
            catalog.collections, task.scope, candidate.scope, task.track.id, task.retainedBy, candidate.provider,
        )
        catalog = catalog.copy(revision = catalog.revision + 1, tasks = nextTasks, collections = collections)
        saveCatalogLocked()
        publishLocked(forceNotification = true)
        resolved.takeIf { it.attemptId == attemptId && it.status.isWorking }
    }

    fun isDownloaded(trackId: String): Boolean = downloadedFlow.value.any { it.trackId == trackId }

    fun downloadedRecord(trackId: String): OfflineAudioRecord? =
        downloadedFlow.value.firstOrNull { it.trackId == trackId }

    fun taskForTrack(trackId: String): DownloadTaskRecord? =
        tasks.value.firstOrNull { it.track.id == trackId }

    /**
     * Used by upcoming track prebuffering to avoid launching a redundant network stream
     * for a track that is already actively downloading to persistent offline storage.
     */
    fun isDownloadingTrack(scope: String, trackId: String): Boolean = synchronized(lock) {
        catalog.tasks.any { it.track.id == trackId && it.status.isWorking }
    }

    internal fun activeTaskSnapshot(): Pair<Set<Pair<String, String>>, Set<String>> = synchronized(lock) {
        val pending = catalog.tasks.filter { it.status.isActiveOrPending }
        pending.map { it.scope to it.track.id }.toSet() to pending.map(DownloadTaskRecord::id).toSet()
    }

    fun enqueue(
        track: Track,
        quality: AudioQuality = settingsFlow.value.preference.quality,
        alwaysHighest: Boolean = settingsFlow.value.preference.alwaysHighest,
        allowsMetered: Boolean = settingsFlow.value.allowMetered,
        collectionId: String? = null,
        collectionTitle: String? = null,
        collectionKind: CatalogKind = CatalogKind.Playlists,
        replaceExisting: Boolean = false,
        userInitiated: Boolean = true,
        selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
        followPlayback: Boolean = settingsFlow.value.preference.followPlayback,
    ): Boolean = enqueueBatch(
        tracks = listOf(track),
        quality = quality,
        alwaysHighest = alwaysHighest,
        allowsMetered = allowsMetered,
        collectionId = collectionId,
        collectionTitle = collectionTitle,
        collectionKind = collectionKind,
        replaceExisting = replaceExisting,
        userInitiated = userInitiated,
        selection = selection,
        followPlayback = followPlayback,
    ) > 0

    fun enqueueBatch(
        tracks: List<Track>,
        quality: AudioQuality = settingsFlow.value.preference.quality,
        alwaysHighest: Boolean = settingsFlow.value.preference.alwaysHighest,
        allowsMetered: Boolean = settingsFlow.value.allowMetered,
        collectionId: String? = null,
        collectionTitle: String? = null,
        collectionKind: CatalogKind = CatalogKind.Playlists,
        replaceExisting: Boolean = false,
        userInitiated: Boolean = true,
        expectedScopes: List<String>? = null,
        selection: DownloadSourceSelection = DownloadSourceSelection.Automatic,
        followPlayback: Boolean = settingsFlow.value.preference.followPlayback,
    ): Int {
        if (!RuntimeSafety.mode.extensions || !initialized.isCompleted) return 0
        val net = readNetworkState(context)
        networkFlow.value = net
        var added = 0
        val toCancel = mutableListOf<DownloadTaskRecord>()
        val now = System.currentTimeMillis()
        val playback = if (followPlayback && !selection.isExact) currentQualityPreference(preferences, context) else null
        val distinctTracks = tracks.distinctBy(Track::id)
        val members = linkedMapOf<String, MutableList<String>>()
        val existingClaims = linkedMapOf<Pair<String, String>, Set<String>>()
        val collection = collectionId?.takeIf(String::isNotBlank)
        synchronized(lock) {
            if (expectedScopes != null && expectedScopes != activeScopesFlow.value) throw IOException("下载账号已切换，请重新选择集合")
            val map = catalog.tasks.associateBy(DownloadTaskRecord::id).toMutableMap()
            for (track in distinctTracks) {
                val taskSelection = if (selection.sourceId == null) selection else {
                    val source = LxSource.obtain(context).sources.value.firstOrNull {
                        it.id == selection.sourceId && it.enabled
                    } ?: continue
                    normalizeCustomSourceSelection(selection, track.playbackProvider, source.capabilities.keys) ?: continue
                }
                val trackScope = downloadScope(track, taskSelection) ?: continue
                if (expectedScopes != null && trackScope !in expectedScopes) throw AccountScopeChangedException(trackScope)
                val stored = store.record(trackScope, track.id)
                val replacementRecord = stored ?: if (replaceExisting && collection == null) {
                    downloadedFlow.value.firstOrNull { it.trackId == track.id }
                } else null
                val owner = collection ?: OfflineStore.MANUAL_OWNER
                val requestedOwners = if (replaceExisting && collection == null && replacementRecord != null)
                    replacementRecord.collections.ifEmpty { setOf(owner) } else setOf(owner)
                if (collection != null) members.getOrPut(trackScope, ::mutableListOf).add(track.id)
                if (!replaceExisting && stored != null) {
                    existingClaims[trackScope to track.id] = requestedOwners
                    continue
                }
                val id = DownloadTaskRecord.taskId(trackScope, track.id)
                val existing = map[id]
                if (existing != null && existing.occupiesDownloadSlot && !replaceExisting) {
                    map[id] = existing.copy(retainedBy = existing.retainedBy + requestedOwners)
                    continue
                }
                if (existing != null && existing.occupiesDownloadSlot && replaceExisting) {
                    toCancel += existing
                }
                val initialStatus = if (net.permits(allowsMetered)) DownloadStatus.Queued else DownloadStatus.WaitingNetwork
                map[id] = DownloadTaskRecord(
                    id = id,
                    scope = trackScope,
                    track = track,
                    requestedQuality = playback?.quality ?: quality,
                    alwaysHighest = playback?.highest ?: alwaysHighest,
                    followPlayback = playback != null,
                    originalSelection = if (playback != null) taskSelection else null,
                    selection = taskSelection,
                    status = initialStatus,
                    allowsMetered = allowsMetered,
                    receivedBytes = if (replaceExisting) 0L else (existing?.receivedBytes ?: 0L),
                    expectedBytes = if (replaceExisting) 0L else (existing?.expectedBytes ?: 0L),
                    errorMessage = null,
                    retries = 0,
                    retainedBy = existing?.retainedBy.orEmpty() + requestedOwners,
                    replaceExisting = replaceExisting,
                    replacementSourceScope = replacementRecord?.scope?.takeIf { replaceExisting && it != trackScope },
                    attemptId = null,
                    createdAt = existing?.createdAt ?: now,
                    updatedAt = now,
                )
                added++
            }
            store.retainOwnersBatch(existingClaims)
            var collections = catalog.collections
            if (collection != null && !collectionTitle.isNullOrBlank()) {
                for ((trackScope, ids) in members) {
                    val previous = collections.firstOrNull { it.id == collection && it.scope == trackScope }
                    val ordered = (ids + previous?.trackIds.orEmpty()).distinct()
                    val recordProvider = distinctTracks.firstOrNull { it.id in ids }?.playbackProvider
                        ?: OfflineScope.providerOf(trackScope)
                    val record = DownloadCollectionRecord(collection, collectionTitle, recordProvider,
                        collectionKind, ordered, savedAt = now, scope = trackScope)
                    collections = collections.filterNot { it.id == collection && it.scope == trackScope } + record
                }
            }
            val tasks = map.values.toList()
            if (added > 0 && userInitiated) uidt.deferUserDispatch(SystemClock.elapsedRealtime())
            if (tasks != catalog.tasks || collections != catalog.collections) {
                catalog = catalog.copy(
                    revision = catalog.revision + 1,
                    tasks = tasks,
                    collections = collections,
                )
                saveCatalogLocked()
                publishLocked(forceNotification = added > 0)
            }
        }
        if (existingClaims.isNotEmpty()) {
            scope.launch { publishDownloadedRecords() }
        }
        toCancel.forEach(::cancelWorker)
        if (added > 0) {
            CodaLogger.event(LogModule.DOWNLOAD, "queue.add", value = added.toLong())
            scheduleNext()
        }
        return added
    }

    fun changeQuality(
        track: Track,
        quality: AudioQuality,
        alwaysHighest: Boolean,
        allowsMetered: Boolean = settingsFlow.value.allowMetered,
    ): Boolean = enqueue(
        track = track,
        quality = quality,
        alwaysHighest = alwaysHighest,
        allowsMetered = allowsMetered,
        replaceExisting = true,
        followPlayback = false,
        userInitiated = true,
    )

    fun pause(taskId: String) = pauseTasks(taskId)

    fun pauseAll() = pauseTasks(null)

    private fun pauseTasks(taskId: String?) {
        val paused = synchronized(lock) {
            val scopes = activeScopesFlow.value.toSet()
            val targets = catalog.tasks.filter { it.scope in scopes && (taskId == null || it.id == taskId) && it.status.canPause }
            if (targets.isEmpty()) return
            val ids = targets.mapTo(hashSetOf(), DownloadTaskRecord::id)
            val now = System.currentTimeMillis()
            val updated = catalog.tasks.map { task ->
                if (task.id !in ids) task else task.copy(status = DownloadStatus.Paused, attemptId = null,
                    speedBytesPerSec = 0L, updatedAt = now)
            }
            cancelUnusedUidtLocked(updated)
            updateTasksLocked(updated)
            targets
        }
        CodaLogger.event(LogModule.DOWNLOAD, "queue.pause", value = paused.size.toLong())
        paused.forEach(::cancelWorker)
        scheduleNext()
    }

    fun resume(taskId: String, allowMeteredNow: Boolean? = null, userInitiated: Boolean = true) =
        resumeTasks(taskId, allowMeteredNow, userInitiated, false)

    fun resumeAll(allowMeteredNow: Boolean? = null, userInitiated: Boolean = true) =
        resumeTasks(null, allowMeteredNow, userInitiated, false)

    fun retry(taskId: String, userInitiated: Boolean = true) = resume(taskId, userInitiated = userInitiated)

    fun retryAllFailed(userInitiated: Boolean = true) = resumeTasks(null, null, userInitiated, true)

    private fun resumeTasks(id: String?, metered: Boolean?, userInitiated: Boolean, failuresOnly: Boolean) {
        if (!RuntimeSafety.mode.extensions) return
        val net = readNetworkState(context)
        synchronized(lock) {
            if (!queue.resume(id, activeScopesFlow.value.toSet(), net, metered, failuresOnly, System.currentTimeMillis())) return
            if (userInitiated) uidt.deferUserDispatch(SystemClock.elapsedRealtime())
            publishLocked(forceNotification = true)
        }
        CodaLogger.event(LogModule.DOWNLOAD, "queue.resume")
        scheduleNext()
    }

    fun cancel(taskId: String) = cancelTasks(taskId)

    fun cancelForTrack(track: Track) {
        val taskId = tasks.value.firstOrNull { it.track.id == track.id && it.status.isActiveOrPending }?.id ?: return
        cancel(taskId)
    }

    fun cancelAll() = cancelTasks(null)

    private fun cancelTasks(taskId: String?) {
        val removed = synchronized(lock) {
            val scopes = activeScopesFlow.value.toSet()
            val selected = catalog.tasks.filter { it.scope in scopes && it.status.isActiveOrPending && (taskId == null || it.id == taskId) }
            if (selected.isEmpty()) return
            val ids = selected.mapTo(hashSetOf(), DownloadTaskRecord::id)
            val updated = catalog.tasks.filterNot { it.id in ids }
            cancelUnusedUidtLocked(updated)
            if (taskId == null) DownloadNotificationManager.resetSessionCounter()
            updateTasksLocked(updated)
            selected
        }
        CodaLogger.event(LogModule.DOWNLOAD, "queue.cancel", value = removed.size.toLong())
        removed.forEach { task ->
            cancelWorker(task)
            scope.launch { synchronized(lock) {
                if (catalog.tasks.none { it.id == task.id }) cleanupPartialFiles(task.scope, task.track.id)
            } }
        }
        scheduleNext()
    }

    private fun cancelWorker(task: DownloadTaskRecord) {
        val attempt = task.attemptId ?: return
        dispatch.cancel(attempt)

    }

    suspend fun releaseManualDownload(record: OfflineAudioRecord): Boolean = withContext(Dispatchers.IO) {
        awaitInitialized()
        synchronized(lock) {
            if (!record.deviceOwned && record.scope !in activeScopesFlow.value) return@synchronized false
            if (catalog.tasks.any { it.track.id == record.trackId && it.status.isActiveOrPending &&
                    (it.scope == record.scope || it.replacementSourceScope == record.scope) }) return@synchronized false
            store.releaseManualDownload(record).also { publishDownloadedRecords() }
        }
    }

    fun removeDownload(track: Track) {
        val record = downloadedRecord(track.id) ?: return
        scope.launch { runCatching { releaseManualDownload(record) } }
    }

    fun removeDownloads(keys: Collection<Pair<String, String>>) {
        if (keys.isEmpty()) return
        scope.launch { runCatching { removeDeviceDownloads(keys.toSet()) } }
    }

    suspend fun removeDeviceDownloads(keys: Set<Pair<String, String>>): Unit = withContext(Dispatchers.IO) {
        awaitInitialized()
        removeRetainedDownloads(keys, collectionId = null, requestedScopes = null)
    }

    fun removeCollectionDownloads(collectionId: String) {
        if (collectionId.isBlank()) return
        scope.launch {
            awaitInitialized()
            runCatching { removeRetainedDownloads(keys = null, collectionId, requestedScopes = null) }
        }
    }

    suspend fun removeCollectionEntries(collectionId: String, accountScope: String, trackIds: Set<String>?): Unit =
        withContext(Dispatchers.IO) {
            require(collectionId.isNotBlank() && collectionId != OfflineStore.MANUAL_OWNER)
            awaitInitialized()
            removeRetainedDownloads(trackIds?.mapTo(mutableSetOf()) { accountScope to it }, collectionId, setOf(accountScope))
        }

    private fun removeRetainedDownloads(keys: Set<Pair<String, String>>?, collectionId: String?, requestedScopes: Set<String>?) {
        if (keys?.isEmpty() == true) return
        synchronized(lock) {
            val active = activeScopesFlow.value.toSet() +
                downloadedFlow.value.filter { it.deviceOwned }.map { it.scope }
            val scopes = requestedScopes ?: keys?.map { it.first }?.toSet() ?: active
            if (!active.containsAll(scopes)) throw AccountScopeChangedException(scopes.first { it !in active })
            val selected = if (keys == null) null else keys.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
            val visibleKeys = downloadedFlow.value.filter { it.deviceOwned }.mapTo(hashSetOf()) { it.downloadKey }
            val queueScopes = activeScopesFlow.value.toSet()
            val inaccessible = keys?.firstOrNull { it.first !in queueScopes && it !in visibleKeys }
            if (inaccessible != null) throw AccountScopeChangedException(inaccessible.first)
            val change = removeDownloadClaims(catalog.tasks, scopes.intersect(queueScopes), selected, collectionId)
            val retained = store.allRecords().map { record ->
                val affected = (record.deviceOwned || record.scope in queueScopes) && record.scope in scopes && (selected == null || record.trackId in selected[record.scope].orEmpty())
                val owners = if (!affected) record.collections else if (collectionId == null) emptySet() else record.collections - collectionId
                record.downloadKey to owners
            } +
                change.remaining.map { (it.scope to it.track.id) to it.retainedBy }
            val nextCollections = pruneDownloadCollections(catalog.collections, retained, scopes, selected, collectionId)
            val next = catalog.copy(revision = catalog.revision + 1, tasks = change.remaining, collections = nextCollections)
            // Record changes to the pending claims before unlinking audio so a crash cannot restart a removed download.
            catalogStore.save(next)
            try {
                when {
                    collectionId == null -> store.removeBatch(keys.orEmpty())
                    else -> for (accountScope in scopes) {
                        val ids = selected?.get(accountScope) ?: if (accountScope in queueScopes) null
                            else visibleKeys.filter { it.first == accountScope }.mapTo(hashSetOf()) { it.second }
                        if (ids == null || ids.isNotEmpty()) store.releaseCollectionAll(listOf(accountScope), collectionId, ids)
                    }
                }
            } catch (error: Exception) {
                catalog = catalog.copy(revision = next.revision + 1)
                runCatching { catalogStore.save(catalog) }.exceptionOrNull()?.let(error::addSuppressed)
                throw error
            }
            catalog = next
            cancelUnusedUidtLocked(next.tasks)
            for (task in change.cancelled) {
                cancelWorker(task)
                scope.launch {
                    synchronized(lock) {
                        if (catalog.tasks.none { it.id == task.id }) cleanupPartialFiles(task.scope, task.track.id)
                    }
                }
            }
            publishDownloadedRecords()
            publishLocked(forceNotification = true)
        }
        scheduleNext()
    }

    internal fun isAttemptActive(taskId: String, attemptId: String?): Boolean = synchronized(lock) {
        val task = catalog.tasks.firstOrNull { it.id == taskId } ?: return@synchronized false
        if (task.status == DownloadStatus.Paused || task.status == DownloadStatus.Cancelled ||
            task.status == DownloadStatus.WaitingAccount
        ) return@synchronized false
        task.scope in activeScopesFlow.value && task.attemptId == attemptId && task.occupiesDownloadSlot
    }

    internal fun onWorkerStage(taskId: String, attemptId: String?, status: DownloadStatus, expectedBytes: Long? = null) {
        synchronized(lock) {
            if (queue.update(taskId, attemptId) { task ->
                task.copy(status = status, expectedBytes = expectedBytes?.coerceAtLeast(0) ?: task.expectedBytes,
                    speedBytesPerSec = 0L, errorMessage = null, updatedAt = System.currentTimeMillis())
            }) {
                CodaLogger.event(LogModule.DOWNLOAD, "stage.${status.name.lowercase()}")
                publishLocked(forceNotification = true)
            }
        }
    }

    internal fun onWorkerProgress(taskId: String, attemptId: String?, receivedBytes: Long, expectedBytes: Long, speedBytesPerSec: Long) {
        synchronized(lock) {
            if (queue.update(taskId, attemptId, durable = false) { task ->
                task.copy(status = DownloadStatus.Downloading, receivedBytes = receivedBytes.coerceAtLeast(0),
                    expectedBytes = expectedBytes.coerceAtLeast(0), speedBytesPerSec = speedBytesPerSec.coerceAtLeast(0),
                    updatedAt = System.currentTimeMillis())
            }) publishLocked()
        }
    }

    internal fun onWorkerSuspended(taskId: String, attemptId: String?, partialBytes: Long) {
        val suspended = synchronized(lock) {
            queue.update(taskId, attemptId) { task ->
                task.copy(
                    status = DownloadStatus.Queued,
                    receivedBytes = maxOf(partialBytes.coerceAtLeast(0L), task.receivedBytes),
                    speedBytesPerSec = 0L,
                    attemptId = null,
                    updatedAt = System.currentTimeMillis(),
                )
            }.also { updated ->
                if (updated) publishLocked(forceNotification = true)
            }
        }
        if (suspended && attemptId != null) {
            dispatch.cancel(attemptId)
            scope.launch { scheduleNext() }
        }
    }

    internal fun onWorkerWaitingAccount(taskId: String, attemptId: String?, partialBytes: Long) {
        synchronized(lock) {
            if (queue.update(taskId, attemptId) { task ->
                task.copy(status = DownloadStatus.WaitingAccount, attemptId = null,
                    receivedBytes = maxOf(partialBytes, task.receivedBytes), speedBytesPerSec = 0L,
                    errorMessage = null, updatedAt = System.currentTimeMillis())
            }) publishLocked(forceNotification = true)
        }
        scheduleNext()
    }

    internal fun completeAttempt(taskId: String, attemptId: String?, staging: File? = null, meta: OfflineAudioQualityMeta? = null): Boolean {
        val record = synchronized(lock) {
            if (!isAttemptActive(taskId, attemptId)) return false
            val task = catalog.tasks.first { it.id == taskId }
            if (task.attemptId != attemptId || task.scope !in activeScopesFlow.value) return false
            val completed = if (staging == null) {
                store.retainOwners(task.scope, task.track.id, task.retainedBy) ?: return false
            } else {
                store.commit(task.scope, task.track, staging, requireNotNull(meta), task.retainedBy).also {
                    DownloadNotificationManager.recordTrackCompleted()
                }
            }
            val replacementScope = task.replacementSourceScope?.takeIf { it != task.scope }
            val collections = replacementScope?.let {
                moveAutomaticCollectionClaims(
                    catalog.collections, it, task.scope, task.track.id, task.retainedBy,
                    task.selection.provider ?: OfflineScope.providerOf(task.scope),
                )
            } ?: catalog.collections
            catalog = catalog.copy(
                revision = catalog.revision + 1,
                tasks = catalog.tasks.filterNot { it.id == taskId },
                collections = collections,
            )
            saveCatalogLocked()
            publishLocked(forceNotification = true)
            CodaLogger.event(LogModule.DOWNLOAD, "commit.complete", value = completed.meta.bytes)
            replacementScope?.let { oldScope ->
                runCatching { store.remove(oldScope, task.track.id) }
                    .onFailure { CodaLogger.event(LogModule.DOWNLOAD, "offline.remove", LogLevel.ERROR) }
            }
            completed
        }
        scope.launch {
            publishDownloadedRecords()
            runCatching { cacheOfflineMetadata(record) }.onFailure {
                CodaLogger.event(LogModule.DOWNLOAD, "metadata.failed", LogLevel.WARN)
            }
            runCatching { DownloadDestinations.obtain(context).publish(record) }.onFailure {
                CodaLogger.event(LogModule.DOWNLOAD, "export.failed", LogLevel.WARN)
            }
        }
        scheduleNext()
        return true
    }

    internal fun onWorkerFailed(taskId: String, attemptId: String?, status: DownloadStatus, message: String) {
        synchronized(lock) {
            if (queue.update(taskId, attemptId) { task ->
                task.copy(status = status, attemptId = null, speedBytesPerSec = 0L, errorMessage = message,
                    retries = task.retries + 1, updatedAt = System.currentTimeMillis())
            }) publishLocked(forceNotification = true)
        }
        scheduleNext()
    }

    internal fun expectsUidtStart(token: String): Boolean = uidt.current?.let {
        it.token == token && it.phase == UidtPhase.Pending
    } ?: !initialized.isCompleted

    internal fun isUidtRunning(token: String): Boolean = uidt.current?.let {
        it.token == token && it.phase == UidtPhase.Running
    } == true

    internal fun onUidtSessionStarting(token: String): Boolean = synchronized(lock) {
        if (uidt.current == null && !initialized.isCompleted && DownloadUidtScheduler.pendingToken(context) == token) uidt.reserve(token)
        val starting = uidt.starting(token) ?: return false
        watchUidtStartLocked(starting)
        true
    }

    internal fun onUidtSessionRunning(token: String): Boolean = synchronized(lock) {
        if (uidt.running(token) == null) return false
        uidtWatchdog?.cancel()
        uidtWatchdog = null
        true
    }

    internal suspend fun claimNextQueuedTaskForUidt(token: String): DownloadTaskRecord? {
        val deadline = SystemClock.elapsedRealtime() + UIDT_SLOT_TIMEOUT_MS
        while (true) {
            val net = readNetworkState(context)
            val snapshot = synchronized(lock) {
                val session = uidt.current?.takeIf { it.token == token && it.phase == UidtPhase.Running } ?: return null
                val scopes = activeScopesFlow.value.toSet()
                val next = catalog.tasks.filter { it.isDispatchable(scopes, net) }.minByOrNull { it.createdAt } ?: return null
                val running = catalog.tasks.count { it.scope in scopes && it.occupiesDownloadSlot }
                if (running < settingsFlow.value.maxConcurrency) {
                    val claimed = next.copy(status = DownloadStatus.Resolving, attemptId = session.attemptId(UUID.randomUUID().toString()),
                        updatedAt = System.currentTimeMillis())
                    updateTasksLocked(catalog.tasks.map { if (it.id == claimed.id) claimed else it })
                    return claimed
                }
                tasks.value
            }
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L || withTimeoutOrNull(remaining) { tasks.first { it !== snapshot } } == null) return null
        }
    }

    internal fun retryUidtAttempt(token: String, attempt: String?): DownloadTaskRecord? = synchronized(lock) {
        val session = uidt.current?.takeIf { it.token == token && it.phase == UidtPhase.Running && it.owns(attempt) } ?: return null
        val next = catalog.tasks.firstOrNull { it.attemptId == attempt && session.owns(it.attemptId) && it.status.isInProgress }
            ?.nextUidtRetry(System.currentTimeMillis()) ?: return null
        updateTasksLocked(catalog.tasks.map { if (it.id == next.id) next else it })
        next
    }

    internal fun onUidtSessionFinished(token: String) {
        scope.launch {
            synchronized(lock) {
                val session = forgetUidtLocked(token) ?: return@launch
                releaseUidtAttemptsLocked(session, readNetworkState(context))
            }
            scheduleNext()
        }
    }

    @RequiresApi(34)
    internal fun onUidtSessionStopped(token: String, reason: Int): Boolean {
        return synchronized(lock) {
            val session = uidt.current?.takeIf { it.token == token } ?: return false
            val net = readNetworkState(context)
            val scopes = activeScopesFlow.value.toSet()
            val tasks = session.releaseAttempts(catalog.tasks, scopes, net, reason == JobParameters.STOP_REASON_USER, System.currentTimeMillis())
            val more = tasks.any { it.scope in scopes && it.attemptId == null && it.status in setOf(DownloadStatus.Queued, DownloadStatus.WaitingNetwork) }
            val retrySession = if (more && isTransientUidtStop(reason)) uidt.restart(token) else null
            if (retrySession != null) {
                watchUidtStartLocked(retrySession)
            } else {
                // Keep dispatch blocked until JobServiceEngine acknowledges onStopJob's return value.
                uidt.finishing(token)
                uidtWatchdog?.cancel()
                uidtWatchdog = null
            }
            if (catalog.tasks != tasks) {
                val snapshot = catalog.copy(revision = catalog.revision + 1, tasks = tasks)
                catalog = snapshot
                scope.launch { runCatching { catalogStore.save(snapshot) } }
            }
            publishLocked(forceNotification = true)
            retrySession != null
        }
    }

    private fun watchUidtStartLocked(session: UidtSession) {
        uidtWatchdog?.cancel()
        uidtWatchdog = scope.launch {
            val timeout = when {
                session.phase == UidtPhase.Starting -> UIDT_READY_TIMEOUT_MS
                session.systemRestarts > 0 -> UIDT_PENDING_TIMEOUT_MS + JobInfo.DEFAULT_INITIAL_BACKOFF_MILLIS
                else -> UIDT_PENDING_TIMEOUT_MS
            }
            delay(timeout)
            synchronized(lock) {
                val expired = uidt.expire(session) ?: return@launch
                CodaLogger.event(LogModule.DOWNLOAD, "job.timeout", LogLevel.ERROR)
                uidtWatchdog = null
                DownloadUidtScheduler.cancelSession(context)
                releaseUidtAttemptsLocked(expired, readNetworkState(context))
            }
            scheduleNext()
        }
    }

    private fun forgetUidtLocked(token: String): UidtSession? {
        val session = uidt.finish(token) ?: return null
        uidtWatchdog?.cancel()
        uidtWatchdog = null
        return session
    }

    private fun cancelUnusedUidtLocked(tasks: List<DownloadTaskRecord>) {
        val session = uidt.current?.takeUnless { it.phase == UidtPhase.Finishing } ?: return
        val scopes = activeScopesFlow.value.toSet()
        if (tasks.any { it.scope in scopes && (it.status.isWorking || it.status == DownloadStatus.Queued) }) return
        forgetUidtLocked(session.token)
        DownloadUidtScheduler.cancelSession(context)
    }

    private fun releaseUidtAttemptsLocked(session: UidtSession, net: DownloadNetworkState) {
        updateTasksLocked(session.releaseAttempts(catalog.tasks, activeScopesFlow.value.toSet(), net,
            pausedBySystemUser = false, System.currentTimeMillis()))
    }

    private fun updateTasksLocked(tasks: List<DownloadTaskRecord>) {
        queue.replace(tasks)
        publishLocked(forceNotification = true)
    }

    fun recoverMissingOfflineMetadata() {
        if (!RuntimeSafety.mode.extensions) return
        if (!readNetworkState(context).connected) return
        if (!metadataRecoveryRunning.compareAndSet(false, true)) return
        scope.launch {
            try {
                initialized.await()
                val activeRecords = store.records(activeScopesFlow.value)
                val missing = metadataStore.missingMetadataTracks(activeRecords, limit = METADATA_RECOVERY_BATCH_LIMIT)
                for (record in missing) {
                    if (!readNetworkState(context).connected) break
                    cacheOfflineMetadata(record)
                }
            } finally {
                metadataRecoveryRunning.set(false)
            }
        }
    }

    internal fun scheduleNext() {
        if (!RuntimeSafety.mode.extensions || !initialized.isCompleted) return
        synchronized(lock) {
            val net = readNetworkState(context)
            networkFlow.value = net
            val playback = currentQualityPreference(preferences, context)
            if (settingsFlow.value.preference.followPlayback) settingsFlow.value = readSettings(preferences, context)
            val activeScopes = activeScopesFlow.value.toSet()
            val now = System.currentTimeMillis()
            val before = catalog.revision
            val retired = queue.reconcile(activeScopes, net, playback, now)
            retired.forEach(::cancelWorker)
            if (before != catalog.revision) {
                cancelUnusedUidtLocked(catalog.tasks)
                publishLocked(forceNotification = true)
            }
            if (uidt.current != null) return
            val ready = queue.ready(activeScopes, net, settingsFlow.value.maxConcurrency)
            if (ready.isEmpty()) return
            val first = ready.first()
            val batch = catalog.tasks.filter { it.isDispatchable(activeScopes, net) }
            val estimatedBytes = batch.sumOf(DownloadSchedulePolicy::estimateTaskBytes)
            val userInitiated = uidt.takeDeferredUserDispatch(SystemClock.elapsedRealtime())
            val backend = DownloadSchedulePolicy.selectBackend(Build.VERSION.SDK_INT, userInitiated, appInForeground,
                batch.size, estimatedBytes, first.requestedQuality, first.alwaysHighest)
            if (backend == DownloadBackend.Uidt) {
                val session = requireNotNull(uidt.reserve(UUID.randomUUID().toString()))
                if (DownloadUidtScheduler.scheduleSession(context, session.token, estimatedBytes, ready.any { it.allowsMetered })) {
                    watchUidtStartLocked(session)
                    return
                }
                forgetUidtLocked(session.token)
            }
            val claims = ready.associate { task ->
                task.id to task.copy(status = DownloadStatus.Queued, attemptId = UUID.randomUUID().toString(), updatedAt = now)
            }
            updateTasksLocked(catalog.tasks.map { claims[it.id] ?: it })
            val expedited = userInitiated && appInForeground && Build.VERSION.SDK_INT >= 34
            for (task in claims.values) dispatch.enqueue(task, expedited, useForeground = backend == DownloadBackend.WorkManagerForeground)
        }
    }

    private fun reconcileWorkInfos(infos: List<WorkInfo>) {
        if (infos.isEmpty() || !initialized.isCompleted) return
        val snapshots = infos.map(::toSnapshot)
        var needSchedule = false
        var refreshDownloaded = false
        synchronized(lock) {
            val result = DownloadStateReconciler.reconcileLiveWork(
                tasks = catalog.tasks,
                snapshots = snapshots,
                isStored = { s, id -> store.record(s, id) != null },
            )
            if (result.changed) {
                refreshDownloaded = result.tasks.size < catalog.tasks.size
                catalog = catalog.copy(revision = catalog.revision + 1, tasks = result.tasks)
                saveCatalogLocked()
                publishLocked(forceNotification = refreshDownloaded)
            }
            needSchedule = result.needSchedule
        }
        if (refreshDownloaded) {
            scope.launch { publishDownloadedRecords() }
        }
        if (needSchedule) scheduleNext()
    }

    private fun toSnapshot(info: WorkInfo): WorkSnapshot {
        val workName = info.tags.firstOrNull { it.startsWith("${AudioDownloadWorker.TAG}:") }.orEmpty()
        val attemptTag = info.tags.firstOrNull { it.startsWith("attempt:") }
        return WorkSnapshot(
            workName = workName,
            attemptTag = attemptTag,
            state = info.state,
            receivedBytes = info.progress.getLong("received", 0L),
            expectedBytes = info.progress.getLong("expected", 0L),
            speedBytesPerSec = info.progress.getLong("speed", 0L),
            errorMessage = if (info.state == WorkInfo.State.FAILED) DownloadFailure.Scheduling.message else null,
        )
    }

    private fun resolveActiveDownloadScopes(): List<String> =
        PluginHub.providers(matching = true).mapNotNull { provider ->
            if (!PlatformDownloadAuthorization.isPlatformEnabled(context, provider)) null
            else OfflineScope.activeFor(provider) ?: PlatformDownloadAuthorization.activeDownloadScope(context, provider)
        }.toMutableList().apply {
            if (LxSource.obtain(context).sources.value.any(CustomAudioSource::enabled)) add(OfflineScope.CUSTOM_SOURCE)
        }.distinct()

    private fun cleanupPartialFiles(scope: String, trackId: String) {
        val dir = store.trackDirectory(scope, trackId)
        dir.listFiles().orEmpty()
            .filter { it.isFile && (it.name.endsWith(".part") || it.name.endsWith(".part.meta.json")) }
            .forEach(File::delete)
    }

    private suspend fun cacheOfflineMetadata(record: OfflineAudioRecord) {
        val track = record.track
        val recording = LyricRecording.offline(record)
        runCatching { metadataStore.cacheArtwork(context, track.artwork) }
        if (metadataStore.needsLyrics(track.id, recording)) {
            val request = LyricRequest(track, recording = recording)
            val repo = LyricRepository(
                ProviderLyricGateway(AmllLyrics(AmllStorage.forCache(context.cacheDir))), lyricCache, LocalLyrics(context)::available,
                connected = { readNetworkState(context).connected },
                offlineLyrics = metadataStore::readLyrics,
                onResolved = { _, selection ->
                    if (recording.accepts(selection)) metadataStore.saveLyrics(track.id, selection)
                },
            )
            try {
                repo.resolve(request, refresh = false) {}
            } catch (error: java.util.concurrent.CancellationException) {
                throw error
            } catch (_: Exception) {
                CodaLogger.event(LogModule.LYRICS, "lyrics.offline.failed", LogLevel.WARN)
            }
        }
    }

    private fun registerNetworkMonitor() {
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.observeNetworkChanges(networkCallback)
        }
    }

    private fun onNetworkChanged() {
        val next = readNetworkState(context)
        val previous = networkFlow.value
        networkFlow.value = next
        scheduleNext()
        if (next != previous) {
            CodaLogger.event(LogModule.DOWNLOAD, if (next.connected) "network.available" else "network.lost")
            if (next.connected && !previous.connected) recoverMissingOfflineMetadata()
        }
    }

    private fun publishLocked(forceNotification: Boolean = false) {
        val scopes = activeScopesFlow.value.toSet()
        queue.publish(scopes)
        if (RuntimeSafety.mode.extensions && uidt.current == null)
            DownloadNotificationManager.update(context, tasks.value, force = forceNotification)
    }

    private fun saveCatalogLocked() = queue.persist()

    companion object {
        private const val UIDT_PENDING_TIMEOUT_MS = 25_000L
        private const val UIDT_READY_TIMEOUT_MS = 12_000L
        private const val UIDT_SLOT_TIMEOUT_MS = 20_000L
        private const val PREF_FOLLOW_PLAYBACK = "download-follow-playback"
        private const val PREF_QUALITY = "download-audio-quality"
        private const val PREF_ALWAYS_HIGHEST = "download-always-highest"
        private const val PREF_ALLOW_METERED = "download-allow-metered"
        private const val PREF_MAX_CONCURRENCY = "download-max-concurrency"
        private const val METADATA_RECOVERY_BATCH_LIMIT = 12

        @RequiresApi(34)
        private fun isTransientUidtStop(reason: Int): Boolean = reason == JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY ||
            reason == JobParameters.STOP_REASON_DEVICE_STATE || reason == JobParameters.STOP_REASON_PREEMPT ||
            reason == JobParameters.STOP_REASON_SYSTEM_PROCESSING

        @Volatile private var instance: DownloadManager? = null

        @Synchronized
        fun obtain(context: Context): DownloadManager {
            val app = context.applicationContext
            return instance ?: DownloadManager(
                context = app,
                preferences = Library(app).preferences,
                store = OfflineStore.obtain(app),
                metadataStore = OfflineMetadataStore.obtain(app),
                catalogStore = DownloadCatalogStore(File(app.filesDir, "offline")),
                lyricCache = LyricCache.obtain(app),
            ).also { instance = it }
        }

        internal fun obtainOrNull(): DownloadManager? = instance

        internal fun readSettings(preferences: SharedPreferences, context: Context? = null): DownloadSettingsState = DownloadSettingsState(
            preference = if (preferences.getBoolean(PREF_FOLLOW_PLAYBACK, false)) {
                val target = currentQualityPreference(preferences, context)
                DownloadQualityPreference(target.quality, target.highest, followPlayback = true)
            } else DownloadQualityPreference(
                quality = AudioQuality.parse(preferences.getString(PREF_QUALITY, null)) ?: AudioQuality.Lossless,
                alwaysHighest = preferences.getBoolean(PREF_ALWAYS_HIGHEST, true),
            ),
            allowMetered = preferences.getBoolean(PREF_ALLOW_METERED, false),
            maxConcurrency = preferences.getInt(PREF_MAX_CONCURRENCY, 2).coerceIn(1, 4),
        )

        internal fun readNetworkState(context: Context): DownloadNetworkState = runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return DownloadNetworkState.Unknown
            val active = cm.activeNetwork ?: return DownloadNetworkState(connected = false, metered = false, constrained = false)
            val caps = cm.getNetworkCapabilities(active) ?: return DownloadNetworkState(connected = false, metered = false, constrained = false)
            val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val metered = cm.isActiveNetworkMetered || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val constrained = metered && Build.VERSION.SDK_INT >= 24 && cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
            DownloadNetworkState(connected = connected, metered = metered, constrained = constrained, known = true)
        }.getOrDefault(DownloadNetworkState.Unknown)
    }
}
