// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Access under the coordinator lock, shared with the atomic audio/collection commit. */
internal class DownloadQueue(private val store: DownloadCatalogStore) {
    private val visible = MutableStateFlow<List<DownloadTaskRecord>>(emptyList())
    val tasks = visible.asStateFlow()
    private val saved = MutableStateFlow<List<DownloadCollectionRecord>>(emptyList())
    val collections = saved.asStateFlow()
    var catalog = DownloadCatalog()

    fun publish(scopes: Set<String>) {
        visible.value = DownloadStateReconciler.visibleTasks(catalog.tasks, scopes)
        saved.value = catalog.collections
    }

    fun persist() {
        runCatching { store.save(catalog) }.onFailure {
            CodaLogger.event(LogModule.DOWNLOAD, "catalog.storage", LogLevel.ERROR)
        }
    }

    fun replace(tasks: List<DownloadTaskRecord>, durable: Boolean = true): Boolean {
        if (tasks == catalog.tasks) return false
        catalog = catalog.copy(revision = catalog.revision + if (durable) 1 else 0, tasks = tasks)
        if (durable) persist()
        return true
    }

    fun update(id: String, attempt: String?, durable: Boolean = true,
        transform: (DownloadTaskRecord) -> DownloadTaskRecord,
    ): Boolean {
        val index = catalog.tasks.indexOfFirst { it.id == id && it.attemptId == attempt && it.occupiesDownloadSlot }
        if (index < 0) return false
        val next = transform(catalog.tasks[index])
        if (next == catalog.tasks[index]) return false
        return replace(catalog.tasks.toMutableList().apply { this[index] = next }, durable)
    }

    fun resume(taskId: String?, scopes: Set<String>, network: DownloadNetworkState,
        allowMetered: Boolean?, failuresOnly: Boolean, now: Long,
    ): Boolean = replace(catalog.tasks.map { task ->
        val failed = task.status == DownloadStatus.Failed || task.status == DownloadStatus.Unavailable
        if (task.scope !in scopes || taskId != null && task.id != taskId || !task.status.canResume ||
            failuresOnly && !failed || taskId == null && !failuresOnly && failed) task
        else {
            val metered = allowMetered ?: task.allowsMetered
            task.copy(status = if (network.permits(metered)) DownloadStatus.Queued else DownloadStatus.WaitingNetwork,
                allowsMetered = metered, attemptId = null, errorMessage = null, retries = 0, updatedAt = now)
        }
    })

    /** Network policy and quality are checked before reserving slots, including process recovery. */
    fun reconcile(scopes: Set<String>, network: DownloadNetworkState, playback: PlaybackPreference, now: Long): List<DownloadTaskRecord> {
        val retired = mutableListOf<DownloadTaskRecord>()
        val next = catalog.tasks.map { task ->
            if (task.scope !in scopes || !task.status.isInProgress || task.status == DownloadStatus.Verifying) return@map task
            val allowed = network.permits(task.allowsMetered)
            val retarget = task.followPlayback && network.connected &&
                (task.requestedQuality != playback.quality || task.alwaysHighest != playback.highest)
            if (!retarget && (allowed == (task.status != DownloadStatus.WaitingNetwork))) return@map task
            if (task.attemptId != null) retired += task
            val reset = task.copy(status = if (allowed) DownloadStatus.Queued else DownloadStatus.WaitingNetwork,
                attemptId = null, speedBytesPerSec = 0L, updatedAt = now)
            if (!retarget) reset else reset.copy(requestedQuality = playback.quality, alwaysHighest = playback.highest,
                selection = task.originalSelection ?: task.selection, retries = 0, receivedBytes = 0L, expectedBytes = 0L)
        }
        replace(next)
        return retired
    }

    fun ready(scopes: Set<String>, network: DownloadNetworkState, limit: Int): List<DownloadTaskRecord> {
        val slots = limit - catalog.tasks.count { it.scope in scopes && it.occupiesDownloadSlot }
        if (slots <= 0) return emptyList()
        return catalog.tasks.filter { it.isDispatchable(scopes, network) }.sortedBy { it.createdAt }.take(slots)
    }
}
