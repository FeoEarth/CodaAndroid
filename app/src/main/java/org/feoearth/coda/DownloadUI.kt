// SPDX-License-Identifier: AGPL-3.0-or-later
// Downloaded library, download task manager, and download quality picker UI adapted from Coda.
package org.feoearth.coda

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal data class DownloadSourceDownloadChoice(
    val option: DownloadProbeOption,
    val selection: DownloadSourceSelection,
)

/** Selects only from resources already discovered within this source's visible platform range. */
internal fun chooseDownloadSourceChoice(
    options: List<DownloadProbeOption>,
    preference: DownloadQualityPreference,
): DownloadSourceDownloadChoice? = chooseDownloadProbeOption(
    options, preference.quality, preference.alwaysHighest,
).let { option -> option?.let { DownloadSourceDownloadChoice(it, it.selection(DownloadSelectionMode.Resolved)) } }

internal fun PlaybackSourceStateGroup.downloadSelection(): DownloadSourceSelection {
    val verified = platforms.flatMap { group -> group.rows.mapNotNull { it.option.downloadOption() } }
    return if (official) DownloadSourceSelection(DownloadSelectionMode.Source, provider = platforms.first().platform)
        else DownloadSourceSelection(DownloadSelectionMode.Source, sourceId = id,
            sourceRevision = verified.firstNotNullOfOrNull(DownloadProbeOption::sourceRevision))
}

internal fun chooseDownloadProbeOption(
    options: List<DownloadProbeOption>,
    requested: AudioQuality,
    highest: Boolean,
): DownloadProbeOption? {
    val eligible = if (highest) options else options.filter { it.quality.preferenceGroup == requested.preferenceGroup }
    return eligible.maxWithOrNull(
        compareBy<DownloadProbeOption> { audioRank(it.quality) }
            .thenBy { if (it.sourceId == null) 1 else 0 }
            .thenBy { -(it.provider?.ordinal ?: Int.MAX_VALUE) },
    )
}

@Composable
internal fun DownloadTasksScreen(manager: DownloadManager, bottom: androidx.compose.ui.unit.Dp, back: () -> Unit) {
    val tabVisible = LocalPhoneTabVisible.current
    val tasks by manager.tasks.collectAsStateWhile(tabVisible)
    val pending = remember(tasks) { tasks.filter { it.status.isActiveOrPending } }
    var confirmCancelAll by remember { mutableStateOf(false) }
    Column(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
        CatalogBackBar("我的下载", back = back)
        LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                PageTitle("下载任务", root = false)
                if (pending.isNotEmpty()) {
                    val summary = DownloadNotificationFormatter.summarize(pending)
                    MutedText(buildList {
                        add("${pending.size} 项任务")
                        if (summary != null) {
                            if (summary.activeCount > 0) add("${summary.activeCount} 首进行中")
                            if (summary.queuedCount > 0) add("${summary.queuedCount} 首排队")
                            if (summary.failedCount > 0) add("${summary.failedCount} 首失败")
                        }
                    }.joinToString(" · "))
                }
            }
            if (!RuntimeSafety.mode.extensions) item { MutedText("完整安全模式已暂停下载，退出后可继续。") }
            else if (pending.isEmpty()) item { MutedText("暂无下载任务") }
            else {
                item(key = "tasks-toolbar") {
                    DownloadTasksToolbar(pending, manager::pauseAll, { manager.resumeAll() }, { manager.retryAllFailed() }) {
                        confirmCancelAll = true
                    }
                }
                items(pending, key = DownloadTaskRecord::id) { task ->
                    Box(if (LocalReducedMotion.current) Modifier else Modifier.animateItem(placementSpec = null)) {
                        DownloadTaskRow(task,
                            onPause = { manager.pause(task.id) },
                            onResume = { manager.resume(task.id, allowMeteredNow = if (task.status == DownloadStatus.WaitingNetwork) true else null) },
                            onRetry = { manager.retry(task.id) }, onCancel = { manager.cancel(task.id) })
                    }
                }
            }
        }
    }
    if (confirmCancelAll) {
        LiquidGlassAlertDialog(
            onDismissRequest = { confirmCancelAll = false },
            title = "取消全部下载任务？",
            message = "将停止进行中与排队中的任务并清理未完成的文件。",
            actions = listOf(
                LiquidDialogAction("保留", LiquidDialogActionRole.Cancel) { confirmCancelAll = false },
                LiquidDialogAction("取消全部", LiquidDialogActionRole.Destructive) {
                    confirmCancelAll = false
                    manager.cancelAll()
                },
            ),
        )
    }
}

@Composable
private fun DownloadTasksToolbar(
    tasks: List<DownloadTaskRecord>,
    onPauseAll: () -> Unit,
    onResumeAll: () -> Unit,
    onRetryFailed: () -> Unit,
    onCancelAll: () -> Unit,
) {
    val hasPausable = tasks.any { it.status.canPause }
    val hasResumable = tasks.any { it.status == DownloadStatus.Paused || it.status == DownloadStatus.WaitingNetwork }
    val hasFailed = tasks.any { it.status == DownloadStatus.Failed || it.status == DownloadStatus.Unavailable }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hasPausable) TextButton(onClick = onPauseAll) { Text("全部暂停", fontSize = 13.sp) }
        if (hasResumable) TextButton(onClick = onResumeAll) { Text("全部继续", fontSize = 13.sp) }
        if (hasFailed) TextButton(onClick = onRetryFailed) { Text("重试失败", fontSize = 13.sp) }
        Spacer(Modifier.weight(1f))
        TextButton(
            onClick = onCancelAll,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) { Text("取消全部", fontSize = 13.sp) }
    }
}

@Composable
private fun DownloadTaskRow(
    task: DownloadTaskRecord,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val qualityLabel = DownloadQualityPreference(task.requestedQuality, task.alwaysHighest, task.followPlayback).label
    val statusDetail = buildString {
        append(if (task.status == DownloadStatus.Queued && task.attemptId != null) "等待后台调度" else task.status.label)
        append(" · ")
        append(qualityLabel)
        if (task.status == DownloadStatus.Downloading && task.expectedBytes > 0L) append(" · ${task.percent}%")
        if (task.expectedBytes > 0L) {
            append(" · ")
            append(Formatter.formatShortFileSize(context, task.receivedBytes))
            append(" / ")
            append(Formatter.formatShortFileSize(context, task.expectedBytes))
        }
        if (task.status == DownloadStatus.Downloading && task.speedBytesPerSec > 0L) {
            append(" · ")
            append(Formatter.formatShortFileSize(context, task.speedBytesPerSec))
            append("/s")
            if (task.expectedBytes > task.receivedBytes) {
                val eta = (task.expectedBytes - task.receivedBytes) / task.speedBytesPerSec
                append(" · 剩余 ${DownloadNotificationFormatter.formatEta(eta)}")
            }
        }
    }
    SettingsSection {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(task.track.title, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        task.errorMessage ?: statusDetail,
                        fontSize = 12.sp,
                        color = if (task.errorMessage != null) colors.error else colors.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when {
                    task.status.canPause && task.status != DownloadStatus.WaitingNetwork -> TextButton(onClick = onPause, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("暂停", fontSize = 13.sp) }
                    task.status == DownloadStatus.Paused || task.status == DownloadStatus.WaitingNetwork ->
                        TextButton(onClick = onResume, contentPadding = PaddingValues(horizontal = 8.dp)) {
                            Text(if (task.status == DownloadStatus.WaitingNetwork) "允许流量" else "继续", fontSize = 13.sp)
                        }
                    task.status == DownloadStatus.Failed || task.status == DownloadStatus.Unavailable ->
                        TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("重试", fontSize = 13.sp) }
                }
                TextButton(
                    onClick = onCancel,
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurfaceVariant),
                ) { Text("取消", fontSize = 13.sp) }
            }
            val fraction = task.progressFraction
            if (task.status.isWorking) {
                if (fraction != null && task.status == DownloadStatus.Downloading) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(3.dp).clip(CircleShape))
                }
            }
        }
    }
}

@Composable
internal fun DownloadedTrackRow(
    record: OfflineAudioRecord,
    playing: Boolean,
    selecting: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onPlay: () -> Unit,
    onChangeQuality: () -> Unit,
    onPlayNext: () -> Unit,
    deleteLabel: String,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val menu = rememberCodaMenuState()
    val track = record.track
    val offlineArt: File? = remember(track.artwork) {
        OfflineMetadataStore.obtain(context).artworkFile(track.artwork)
    }
    val displayTrack = remember(track, offlineArt) {
        track.copy(artwork = offlineArt?.toURI()?.toString())
    }
    val specLine = remember(record) {
        listOfNotNull(
            record.meta.quality.label,
            audioFormatLabel(record.meta.mime),
            record.meta.bitrate?.takeIf { it > 0 }?.let { "${it / 1000} kbps" },
            formatSampleRate(record.meta.sampleRate),
            record.meta.bitDepth?.takeIf { it > 0 }?.let { "$it bit" },
            record.meta.bytes.takeIf { it > 0L }?.let { Formatter.formatShortFileSize(context, it) },
        ).joinToString(" · ")
    }

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .then(if (selecting) Modifier.toggleable(selected, role = Role.Checkbox) { onToggleSelect() }
                else Modifier.clickable(role = Role.Button, onClick = onPlay))
            .padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selecting) {
            CodaCheck(checked = selected)
        }
        Artwork(displayTrack, Modifier.size(48.dp), radius = 8.dp, pixels = 128)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                track.title,
                fontSize = 15.sp,
                fontWeight = if (playing) FontWeight.SemiBold else FontWeight.Medium,
                color = if (playing) colors.primary else colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val provider = track.playbackProvider
            SourceLabelRow(provider, selected = playing || selecting && selected) {
                Text(
                    listOfNotNull(track.artist.takeIf(String::isNotBlank), provider?.label).joinToString(" · "),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (specLine.isNotEmpty()) {
                Text(
                    specLine,
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant.copy(alpha = .85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!selecting) {
            Box {
                IconButton(onClick = { menu.open() }) {
                    Icon(PlayerIcons.More, "更多操作", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                }
                CodaMenu(menu, track.title, width = 196.dp) {
                    CodaMenuItem("下一首播放", icon = PlayerIcons.Play) {
                        menu.dismiss()
                        onPlayNext()
                    }
                    CodaMenuItem("更换下载音质", icon = PlayerIcons.Downloads) {
                        menu.dismiss()
                        onChangeQuality()
                    }
                    CodaMenuDivider()
                    CodaMenuItem(deleteLabel, icon = Icons.Default.Delete, destructive = true) {
                        menu.dismiss()
                        onDelete()
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadsPaused(onDismiss: () -> Unit) {
    LiquidGlassAlertDialog(
        onDismissRequest = onDismiss,
        title = "下载已暂停",
        message = "完整安全模式下可以播放已有下载。请在日志与诊断中退出后再下载。",
        actions = listOf(LiquidDialogAction("好", LiquidDialogActionRole.Cancel, onClick = onDismiss)),
    )
}

@Composable
internal fun DownloadQualitySheet(
    track: Track,
    manager: DownloadManager,
    existingRecord: OfflineAudioRecord? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    if (!RuntimeSafety.mode.extensions) return DownloadsPaused(onDismiss)
    val requestNotificationPermission = LocalRequestDownloadNotificationPermission.current
    val settings by manager.settings.collectAsState()
    val network by manager.network.collectAsState()
    var allowMetered by remember(settings.allowMetered) { mutableStateOf(settings.allowMetered) }
    val scripts = remember(context) { LxSource.obtain(context) }
    val custom by scripts.sources.collectAsStateWithLifecycle()
    val grants by scripts.access.grants.collectAsStateWithLifecycle()
    val plugins by PluginHub.installed.collectAsStateWithLifecycle()
    val accounts by PlaybackAccounts.updates.collectAsStateWithLifecycle()
    val generation = remember(track, custom, grants, plugins, accounts, settings.preference) {
        nextPlaybackSourceQueryGeneration()
    }
    val scope = key(generation) { rememberCoroutineScope() }
    val catalog = remember(generation) { DownloadPickerCatalog(context, track, scripts, settings.preference) }
    val coordinator = remember(catalog) {
        PlaybackSourceQueryCoordinator(track, PlaybackSourceGeneration(track.id, generation.toInt()), generation, catalog)
    }
    var state by remember(coordinator) { mutableStateOf(PlaybackSourceQuerySnapshot()) }
    val publish: (PlaybackSourceQuerySnapshot) -> Unit = { state = it }
    var batch by remember(coordinator) { mutableStateOf(false) }
    var failed by remember(coordinator) { mutableStateOf(false) }
    LaunchedEffect(coordinator, failed) {
        if (!failed) try {
            coordinator.queryInitial(catalog.inventory(), publish = publish)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            CodaLogger.event(LogModule.DOWNLOAD, "tiers.failed", LogLevel.WARN)
        }
    }
    val tree = state.tree
    val rows = tree?.options().orEmpty()
    val querying = batch || rows.any { it.state == PlaybackSourceState.Loading }
    val discovered = remember(tree) { mergeDownloadProbeOptions(emptyList(), rows.mapNotNull { it.downloadOption() }) }
    val isReplacing = existingRecord != null
    val title = if (isReplacing) "更换下载音质" else "选择下载音源"
    var showTiers by remember(track.id) { mutableStateOf(false) }
    var submitting by remember(track.id) { mutableStateOf(false) }
    val submissionScope = rememberCoroutineScope()

    SettingsSheet(settingsBackground(false), atRoot = true, dismiss = onDismiss, title = title) {
        val report = rememberCodaToast()
        val colors = MaterialTheme.colorScheme
        fun submit(target: AudioQuality, highest: Boolean, selection: DownloadSourceSelection, follow: Boolean = false) {
            if (submitting) return
            submitting = true
            val metered = allowMetered
            submissionScope.launch {
                try {
                    val added = withContext(Dispatchers.IO) {
                        manager.awaitInitialized()
                        manager.enqueue(track, target, highest, metered, replaceExisting = isReplacing,
                            selection = selection, followPlayback = follow)
                    }
                    if (added) {
                        requestNotificationPermission?.invoke()
                        report("已加入下载队列")
                        onDismiss()
                    } else report("未添加新任务，请检查已有下载和音源授权")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    report("无法保存下载，请检查存储空间")
                } finally {
                    submitting = false
                }
            }
        }
        Column(Modifier.fillMaxSize()) {
            CenteredActionToolbar(title = title, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                start = {
                    if (failed) TextButton(onClick = { failed = false }) { Text("重试") }
                    else if (rows.any { it.isCustomTier() }) {
                        TextButton(enabled = !querying && tree?.canQueryRemaining() == true, onClick = {
                            batch = true
                            scope.launch { try { coordinator.queryRemaining(publish = publish) } finally { batch = false } }
                        }) { Text("查询其余") }
                    }
                }, end = { TextButton(onClick = onDismiss) { Text("取消") } })
            LazyColumn(
                Modifier.weight(1f).padding(horizontal = 16.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                item {
                    SettingsSection {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(track.title, fontWeight = FontWeight.SemiBold, maxLines = 2)
                            val provider = track.playbackProvider
                            SourceLabelRow(provider) {
                                Text(
                                    listOfNotNull(track.artist.takeIf(String::isNotBlank), provider?.label).joinToString(" · "),
                                    fontSize = 13.sp,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                            existingRecord?.let { rec ->
                                val currentSpec = listOfNotNull(
                                    rec.meta.quality.label,
                                    audioFormatLabel(rec.meta.mime),
                                    formatSampleRate(rec.meta.sampleRate),
                                    rec.meta.bitDepth?.let { "$it bit" },
                                    rec.meta.bytes.takeIf { it > 0L }?.let { Formatter.formatShortFileSize(context, it) },
                                ).joinToString(" · ")
                                Text("当前已下载：$currentSpec", fontSize = 12.sp, color = colors.primary)
                            }
                        }
                    }
                }
                item("auto") {
                    SettingsSection(footer = "跟随播放音质会采用当前网络的播放设置，指定音质不可用时不会降级。") {
                        val preference = settings.preference
                        val choice = if (preference.followPlayback || preference.alwaysHighest) null else chooseDownloadSourceChoice(discovered, preference)
                        SourceActionRow("自动选择音源", preference.label, enabled = true, loading = tree == null && !failed) {
                            submit(choice?.option?.quality ?: preference.quality,
                                choice == null && preference.alwaysHighest,
                                choice?.selection ?: DownloadSourceSelection.Automatic, preference.followPlayback)
                        }
                        SettingsDivider()
                        SettingsLine("按指定音质自动选择", value = if (showTiers) "收起" else "选择",
                            action = { showTiers = !showTiers })
                        if (showTiers) {
                            SettingsDivider()
                            SourceActionRow("跟随播放音质", "", enabled = true) {
                                submit(preference.quality, false, DownloadSourceSelection.Automatic, true)
                            }
                            SettingsDivider()
                            SourceActionRow("总是最高", "", enabled = true) {
                                submit(preference.quality, true, DownloadSourceSelection.Automatic)
                            }
                        }
                        if (showTiers) AudioQualityPolicy.settings.forEach { tier ->
                            val option = chooseDownloadProbeOption(discovered, tier, highest = false)
                            SettingsDivider()
                            SourceActionRow(tier.label, option?.sourceName.orEmpty(), enabled = true,
                                icon = option?.provider?.let { PlatformMarks[it] }) {
                                submit(option?.quality ?: tier, false,
                                    option?.selection(DownloadSelectionMode.Resolved) ?: DownloadSourceSelection.Automatic)
                            }
                        }
                    }
                }
                tree?.sources?.forEach { source ->
                    item(key = "source/${source.id}") {
                        val heading = when {
                            !source.official -> source.title
                            source.platforms.first().platform == track.playbackProvider -> "所属平台 · ${source.title}"
                            else -> "其他平台 · ${source.title}"
                        }
                        Column(if (LocalReducedMotion.current) Modifier else Modifier.animateItem(placementSpec = null),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (source.official) {
                                SourceLabelRow(source.platforms.first().platform, Modifier.padding(horizontal = 16.dp)) {
                                    SettingsHeading(heading)
                                }
                            }
                            SettingsSection(heading.takeUnless { source.official }) {
                                val selection = source.downloadSelection()
                                val available = manager.downloadScope(track, selection) != null
                                SourceActionRow("按下载偏好选择", settings.preference.label, enabled = available) {
                                    submit(settings.preference.quality, settings.preference.alwaysHighest, selection, settings.preference.followPlayback)
                                }
                                source.platforms.forEach { platform ->
                                    SettingsDivider()
                                    if (!source.official) SourceLabelRow(platform.platform,
                                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                                        Text(platform.platform.label, fontSize = 13.sp, color = colors.onSurfaceVariant,
                                            fontWeight = FontWeight.SemiBold)
                                    }
                                    SourceTierRows(platform.rows.map { it.option }, best = null, selected = { row ->
                                        existingRecord?.meta?.let { it.sourceId == selection.sourceId &&
                                            it.sourcePlatform == platform.platform && it.resourceIdentity != null &&
                                            it.resourceIdentity == row.facts?.resourceIdentity } == true
                                    }, enabled = true, download = true) { row ->
                                        if (row.canQuery) scope.launch { coordinator.queryTier(row, publish) }
                                        else row.downloadOption()?.let { option ->
                                            if (option.exactSelectable)
                                                submit(option.quality, false, option.selection(DownloadSelectionMode.Exact))
                                            else report("此资源缺少稳定文件标识，请按来源下载")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                item("network") {
                    SettingsSection(
                        title = "网络策略",
                        footer = if (network.metered && !allowMetered) "当前为移动网络，任务将在连接 Wi-Fi 后自动开始。" else null,
                    ) {
                        SettingsToggle("允许移动网络下载", allowMetered, change = { allowMetered = it })
                    }
                }
            }
        }
    }
}

@Composable
internal fun BatchDownloadSheet(
    title: String,
    tracks: List<Track>,
    manager: DownloadManager,
    collectionId: String? = null,
    collectionKind: CatalogKind = CatalogKind.Playlists,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    if (!RuntimeSafety.mode.extensions) return DownloadsPaused(onDismiss)
    val requestNotificationPermission = LocalRequestDownloadNotificationPermission.current
    val settings by manager.settings.collectAsState()
    val network by manager.network.collectAsState()
    val downloaded by manager.downloaded.collectAsState()
    val accounts by manager.activeScopes.collectAsState()
    val scope = rememberCoroutineScope()
    var submitting by remember { mutableStateOf(false) }
    var followPlayback by remember { mutableStateOf(settings.preference.followPlayback) }
    var alwaysHighest by remember { mutableStateOf(settings.preference.alwaysHighest) }
    var selectedQuality by remember { mutableStateOf(settings.preference.quality) }
    var allowMetered by remember(settings) { mutableStateOf(settings.allowMetered) }
    var downloadSelection by remember { mutableStateOf(DownloadSourceSelection.Automatic) }
    val customSources = remember(context) { LxSource.obtain(context).sources.value.filter(CustomAudioSource::enabled) }

    val downloadedIds = remember(downloaded) { downloaded.map(OfflineAudioRecord::trackId).toSet() }
    val eligibleTracks = remember(tracks, accounts, downloadSelection) {
        tracks.filter { manager.downloadScope(it, downloadSelection) != null }
    }
    val pendingTracks = remember(eligibleTracks, downloadedIds) {
        eligibleTracks.filterNot { it.id in downloadedIds }
    }
    val savingExisting = collectionId != null && eligibleTracks.isNotEmpty() && pendingTracks.isEmpty()

    SettingsSheet(settingsBackground(false), atRoot = true, dismiss = onDismiss, title = "批量下载") {
        val report = rememberCodaToast()
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize()) {
            CenteredActionToolbar(
                title = "批量下载",
                modifier = Modifier.padding(horizontal = 14.dp),
                minHeight = 56.dp,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                start = { TextButton(onClick = onDismiss) { Text("取消") } },
                end = {
                    TextButton(
                        enabled = !submitting && (pendingTracks.isNotEmpty() || savingExisting),
                        onClick = {
                            if (pendingTracks.isNotEmpty()) requestNotificationPermission?.invoke()
                            submitting = true
                            val follow = followPlayback
                            val quality = selectedQuality
                            val highest = alwaysHighest
                            val metered = allowMetered
                            val expectedScopes = accounts
                            val sourceSelection = downloadSelection
                            scope.launch {
                                try {
                                    val count = withContext(Dispatchers.IO) {
                                        manager.awaitInitialized()
                                        manager.enqueueBatch(eligibleTracks, quality, highest, metered,
                                            collectionId = collectionId, collectionTitle = title, collectionKind = collectionKind,
                                            expectedScopes = expectedScopes, selection = sourceSelection, followPlayback = follow)
                                    }
                                    report(when {
                                        count > 0 -> "已将 $count 首歌曲加入下载队列"
                                        collectionId != null && manager.collections.value.any { it.id == collectionId && it.scope in accounts } -> "已保存离线集合"
                                        else -> "没有可下载的新歌曲"
                                    })
                                    onDismiss()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    report(if (error is AccountScopeChangedException) "下载账号已切换" else "无法保存下载，请检查存储空间")
                                } finally {
                                    submitting = false
                                }
                            }
                        },
                    ) { Text(if (savingExisting) "保存集合" else "开始下载") }
                },
            )
            LazyColumn(
                Modifier.weight(1f).padding(horizontal = 16.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                item {
                    SettingsSection {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(title, fontWeight = FontWeight.SemiBold, maxLines = 2)
                            Text(
                                if (savingExisting) "${eligibleTracks.size} 首歌曲可直接加入离线集合"
                                else if (pendingTracks.isEmpty()) "暂无可下载歌曲"
                                else "将下载 ${pendingTracks.size} 首歌曲（已自动跳过已下载歌曲）",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
                item {
                    SettingsSection(
                        title = "下载来源",
                        footer = "批量任务统一使用所选来源范围和音质策略；不逐首询问。",
                    ) {
                        DownloadTierChoiceRow(
                            "自动选择", "每首歌曲按当前可用下载范围解析",
                            selected = downloadSelection.mode == DownloadSelectionMode.Automatic,
                            showArrow = false,
                            onClick = { downloadSelection = DownloadSourceSelection.Automatic },
                        )
                        SettingsDivider()
                        DownloadTierChoiceRow(
                            "仅官方来源", "不使用第三方脚本",
                            selected = downloadSelection.mode == DownloadSelectionMode.Source && downloadSelection.sourceId == null,
                            showArrow = false,
                            onClick = { downloadSelection = DownloadSourceSelection(mode = DownloadSelectionMode.Source) },
                        )
                        customSources.forEach { source ->
                            val sourceRevision = LxSource.obtain(context).sourceRevision(source.id)
                            val choice = DownloadSourceSelection(
                                mode = DownloadSelectionMode.Source, sourceId = source.id, sourceRevision = sourceRevision,
                            )
                            val compatible = tracks.any { manager.downloadScope(it, choice) != null }
                            SettingsDivider()
                            DownloadTierChoiceRow(
                                source.name,
                                if (compatible) "仅使用此第三方来源" else "此集合中没有可由该来源处理的歌曲",
                                selected = downloadSelection.sourceId == source.id,
                                showArrow = false,
                                onClick = { downloadSelection = choice },
                            )
                        }
                    }
                }
                item {
                    SettingsSection(
                        title = "下载音质",
                        footer = if (followPlayback) "使用当前网络的播放音质，指定音质不可用时不会降级。"
                        else if (alwaysHighest) "每首歌曲自动获取当前下载来源当前可用的最高音质。"
                        else "严格按「${selectedQuality.label}」下载，不静默降级；缺少该音质的歌曲会标记为暂不可下载。",
                    ) {
                        DownloadTierChoiceRow(
                            title = "跟随播放音质",
                            detail = "自动应用 Wi-Fi 或移动网络的播放音质",
                            selected = followPlayback,
                            onClick = { followPlayback = true },
                        )
                        SettingsDivider()
                        DownloadTierChoiceRow(
                            title = "总是最高",
                            detail = "自动获取当前来源可用的最高音质",
                            selected = !followPlayback && alwaysHighest,
                            onClick = { followPlayback = false; alwaysHighest = true },
                        )
                        AudioQualityPolicy.settings.reversed().forEach { tier ->
                            SettingsDivider()
                            DownloadTierChoiceRow(
                                title = tier.label,
                                detail = "",
                                selected = !followPlayback && !alwaysHighest && selectedQuality.preferenceGroup == tier.preferenceGroup,
                                onClick = {
                                    followPlayback = false
                                    alwaysHighest = false
                                    selectedQuality = tier
                                },
                            )
                        }
                    }
                }
                item {
                    SettingsSection(
                        title = "网络策略",
                        footer = if (network.metered && !allowMetered) "当前正在使用蜂窝网络或个人热点，任务将等待 Wi-Fi 后自动开始。" else null,
                    ) {
                        SettingsToggle("允许移动网络下载", allowMetered, change = { allowMetered = it })
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadTierChoiceRow(
    title: String,
    detail: String,
    loading: Boolean = false,
    selected: Boolean = false,
    showArrow: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 15.sp, color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) {
                Text(detail, fontSize = 12.sp, color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        when {
            loading -> CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)
            selected -> Icon(Icons.Default.Check, "已选择", Modifier.size(19.dp), tint = colors.primary)
            showArrow -> Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(17.dp), tint = colors.onSurfaceVariant)
            else -> Spacer(Modifier.size(17.dp))
        }
    }
}
