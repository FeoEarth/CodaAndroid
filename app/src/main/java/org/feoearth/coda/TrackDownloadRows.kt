// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

internal data class TrackDownloadRow(val task: DownloadTaskRecord?, val record: OfflineAudioRecord?)

internal fun indexDownloadTasks(tasks: List<DownloadTaskRecord>): Map<String, DownloadTaskRecord> = buildMap {
    for (task in tasks) {
        if (!task.status.isActiveOrPending) continue
        val previous: DownloadTaskRecord? = get(task.track.id)
        if (previous == null || task.status.isWorking && !previous.status.isWorking ||
            task.status.isInProgress && !previous.status.isInProgress) put(task.track.id, task)
    }
}

/** Index once per source emission. Byte progress must not rescan completed downloads. */
internal class TrackDownloadRows {
    private class Index(
        val tasks: Map<String, DownloadTaskRecord>,
        val records: Map<String, OfflineAudioRecord>,
    )
    private val empty = TrackDownloadRow(null, null)
    private var index by mutableStateOf<Index?>(null, referentialEqualityPolicy())

    operator fun get(id: String): TrackDownloadRow? {
        val snapshot = index ?: return null
        val task = snapshot.tasks[id]
        val record = snapshot.records[id]
        return if (task == null && record == null) empty else TrackDownloadRow(task, record)
    }

    suspend fun observe(manager: DownloadManager) {
        val tasks = manager.tasks.map { indexDownloadTasks(it) }
        val records = manager.downloaded.map { downloads ->
            // The manager publishes newest first, matching downloadedRecord across accounts.
            downloads.asReversed().associateBy(OfflineAudioRecord::trackId)
        }
        combine(tasks, records) { pending, completed -> Index(pending, completed) }
            .flowOn(Dispatchers.Default).conflate().collect { index = it }
    }
}
