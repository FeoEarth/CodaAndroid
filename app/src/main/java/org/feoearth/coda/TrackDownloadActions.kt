// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal sealed interface SongDownloadPrompt {
    data class Quality(val record: OfflineAudioRecord?) : SongDownloadPrompt
    data class Remove(val record: OfflineAudioRecord) : SongDownloadPrompt
    data class Metered(val task: DownloadTaskRecord) : SongDownloadPrompt
}

@Composable
private fun downloadRow(model: CodaModel, track: Track): TrackDownloadRow? {
    if (!RuntimeSafety.mode.extensions || track.localUri != null || track.privateCloud) return null
    val row by remember(model, track.id) {
        derivedStateOf(structuralEqualityPolicy()) { model.downloadRows[track.id] }
    }
    return row
}

@Composable
internal fun hasDownloadActions(model: CodaModel, track: Track): Boolean {
    val row = downloadRow(model, track) ?: return false
    return row.task != null || row.record != null || model.canDownload(track)
}

@Composable
internal fun TrackDownloadActions(
    model: CodaModel, track: Track, dismiss: () -> Unit, prompt: (SongDownloadPrompt) -> Unit,
) {
    val row = downloadRow(model, track) ?: return
    val manager = model.downloadManager
    val task = row.task
    if (task != null) {
        DownloadTaskActions(manager, task, dismiss, prompt)
        return
    }
    val record = row.record
    if (model.canDownload(track)) {
        CodaMenuItem(if (record == null) "下载歌曲" else "更换下载音质",
            icon = PlayerIcons.Downloads, subtitle = record?.meta?.quality?.label) {
            dismiss()
            prompt(SongDownloadPrompt.Quality(record))
        }
    }
    if (record != null) {
        CodaMenuItem("删除下载", icon = Icons.Default.Delete, destructive = true, enabled = record.hasManualDownload,
            subtitle = if (record.hasManualDownload) null else "请在已下载的歌单或专辑中移除") {
            dismiss()
            prompt(SongDownloadPrompt.Remove(record))
        }
    }
}

@Composable
private fun DownloadTaskActions(
    manager: DownloadManager, task: DownloadTaskRecord, dismiss: () -> Unit, prompt: (SongDownloadPrompt) -> Unit,
) {
    val status = task.status
    if (status.canPause) {
        val progress = if (task.progressFraction == null) "" else "（${task.percent}%）"
        CodaMenuItem("暂停下载$progress", icon = PlayerIcons.Downloads, subtitle = status.label) {
            dismiss()
            manager.pause(task.id)
        }
    }
    if (status.canResume) {
        val network by manager.network.collectAsStateWithLifecycle()
        val confirm = network.connected && !network.permits(task.allowsMetered)
        val requestPermission = LocalRequestDownloadNotificationPermission.current
        if (status != DownloadStatus.WaitingNetwork || confirm) {
            val retry = status == DownloadStatus.Failed || status == DownloadStatus.Unavailable
            CodaMenuItem(if (retry) "重试下载" else "继续下载", icon = PlayerIcons.Downloads,
                subtitle = task.errorMessage ?: status.label) {
                dismiss()
                if (confirm) prompt(SongDownloadPrompt.Metered(task))
                else {
                    manager.resume(task.id)
                    requestPermission?.invoke()
                }
            }
        }
    }
    if (!status.canPause && !status.canResume) CodaMenuItem(status.label, enabled = false) {}
    CodaMenuItem("取消下载", icon = Icons.Default.Close, destructive = true) {
        dismiss()
        manager.cancel(task.id)
    }
}

@Composable
internal fun SongDownloadDialog(model: CodaModel, track: Track, prompt: SongDownloadPrompt, close: () -> Unit) {
    val manager = model.downloadManager
    when (prompt) {
        is SongDownloadPrompt.Quality -> DownloadQualitySheet(track, manager, prompt.record, close)
        is SongDownloadPrompt.Metered -> {
            val permission = LocalRequestDownloadNotificationPermission.current
            LiquidGlassAlertDialog(close, "允许使用当前网络下载？",
                "下载《${track.title}》可能产生流量费用。仅对此任务生效。", listOf(
                    LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = close),
                    LiquidDialogAction("继续下载") {
                        close()
                        manager.resume(prompt.task.id, allowMeteredNow = true)
                        permission?.invoke()
                    },
                ))
        }
        is SongDownloadPrompt.Remove -> ConfirmDownloadRemoval(manager, prompt.record, close)
    }
}

@Composable
private fun ConfirmDownloadRemoval(manager: DownloadManager, record: OfflineAudioRecord, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var removing by remember(record) { mutableStateOf(false) }
    var failed by remember(record) { mutableStateOf(false) }
    val shared = record.collections.any { it != OfflineStore.MANUAL_OWNER }
    val message = when {
        failed -> "未能移除下载，请关闭后重试。"
        shared -> "仅移除《${record.track.title}》的单曲下载。已下载的歌单或专辑仍会保留音频文件。"
        else -> "将从此设备移除《${record.track.title}》的下载文件。"
    }
    LiquidGlassAlertDialog({ if (!removing) close() }, "删除下载？", message, listOf(
        LiquidDialogAction(if (failed) "关闭" else "取消", LiquidDialogActionRole.Cancel, !removing, close),
        LiquidDialogAction("删除下载", LiquidDialogActionRole.Destructive, !removing && !failed) {
            removing = true
            scope.launch {
                val removed = try {
                    manager.releaseManualDownload(record)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                removing = false
                if (removed) close() else failed = true
            }
        },
    ))
}

@Composable
internal fun TrackDownloadBadge(model: CodaModel, track: Track, modifier: Modifier = Modifier) {
    val row = downloadRow(model, track) ?: return
    val task = row.task
    if (task == null && row.record == null) return
    val status = task?.status
    val progress = task?.progressFraction
    val label = when {
        task == null -> "已下载"
        progress == null -> task.status.label
        else -> "${task.status.label} ${task.percent}%"
    }
    Box(modifier.size(17.dp).background(MaterialTheme.colorScheme.surface, CircleShape)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        val tint = MaterialTheme.colorScheme.primary
        when {
            task == null -> Icon(Icons.Default.Check, null, Modifier.size(13.dp), tint)
            status == DownloadStatus.Paused -> Icon(PlayerIcons.Play, null, Modifier.size(11.dp), tint)
            status == DownloadStatus.Failed || status == DownloadStatus.Unavailable ->
                Icon(Icons.Default.Refresh, null, Modifier.size(13.dp), MaterialTheme.colorScheme.error)
            progress == null -> Icon(PlayerIcons.Clock, null, Modifier.size(13.dp), tint)
            else -> CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(13.dp),
                color = tint, strokeWidth = 2.dp, trackColor = tint.copy(alpha = .2f))
        }
    }
}
