// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalFavoriteTargets(model: CodaModel, track: Track, query: String, added: (String) -> Unit) {
    val local = track.localUri != null
    val showFavorite = "本地收藏".contains(query.trim())
    if (!local && !showFavorite) return
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 6.dp).semantics(mergeDescendants = true) { heading() },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("本地", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text("仅保存在此设备，不上传", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (showFavorite) DeviceFavorite(model.references, track, added)
        if (local) LocalPlaylistRows(track.id, query, added)
    }
}

@Composable
private fun DeviceFavorite(references: LibraryReferences, track: Track, added: (String) -> Unit) {
    val selected = track.id in references.favoriteIds
    val scope = rememberCoroutineScope()
    var working by remember(track.id) { mutableStateOf(false) }
    var failed by remember(track.id) { mutableStateOf(false) }
    when {
        references.failed || references.favoriteReadFailed ->
            FavoriteRetry("无法读取本地收藏", references::retryFavorites)
        !references.loaded -> FavoriteLoading()
        else -> {
            LocalFavoriteRow("本地收藏", if (selected) "已包含这首歌" else "我的收藏",
                selected, working, !working) {
                if (working) return@LocalFavoriteRow
                working = true
                failed = false
                scope.launch {
                    try {
                        references.setLocalFavorite(track, !selected)
                        if (!selected) added("已加入本地收藏")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        failed = true
                    } finally {
                        working = false
                    }
                }
            }
            if (failed) LocalFeedback("本地收藏保存失败，请检查存储空间后重试")
        }
    }
}

@Composable
private fun LocalPlaylistRows(id: String, query: String, added: (String) -> Unit) {
    val music = LocalContext.current.localMusic
    val revision by music.revision.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var page by rememberSaveable(id, query) { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var loading by remember(id, query, page, retry) { mutableStateOf(true) }
    var result by remember(id, query, page, retry) { mutableStateOf<LocalPlaylistTargets?>(null) }
    var readFailed by remember(id, query, page, retry) { mutableStateOf(false) }
    var pending by remember(id) { mutableStateOf<LocalPlaylistEdit.Membership?>(null) }
    val saving = pending != null
    var feedback by remember(id) { mutableStateOf<String?>(null) }
    LaunchedEffect(id, query, page, revision, retry) {
        loading = true
        try {
            if (query.isNotBlank()) delay(120)
            result = withContext(Dispatchers.IO) { music.index.playlistTargets(id, query, page) }
            if (page > 0 && result?.page?.groups?.isEmpty() == true) page--
            readFailed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            CodaLogger.event(LogModule.LIBRARY, "local.playlist.read", LogLevel.WARN)
            readFailed = true
        } finally {
            loading = false
        }
    }

    fun applyEdit(edit: LocalPlaylistEdit.Membership) {
        if (pending != null) return
        pending = edit
        feedback = null
        scope.launch {
            try {
                music.editPlaylistTarget(id, edit)
                if (edit.include) added("已添加到本地歌单")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IllegalStateException) {
                feedback = "歌曲或歌单已变更，请刷新后重试"
            } catch (_: Exception) {
                feedback = "本地歌单保存失败，请检查存储空间后重试"
            } finally {
                pending = null
            }
        }
    }

    val targets = result
    when {
        readFailed -> FavoriteRetry("无法读取本地歌单") { retry++ }
        targets == null && loading -> FavoriteLoading()
        targets == null -> FavoriteNotice("请先将歌曲导入本地曲库，再加入本地歌单")
        else -> {
            if (targets.page.groups.isEmpty()) FavoriteNotice(if (query.isBlank()) "暂无本地歌单" else "没有匹配的本地歌单")
            targets.page.groups.forEach { group ->
                val count = targets.occurrences[group.key] ?: 0
                val action = when (count) {
                    0 -> "${group.count} 首"
                    1 -> "${group.count} 首 · 已包含这首歌"
                    else -> "已收录 $count 次 · 点按全部移除"
                }
                val writing = pending?.playlist == group.key
                LocalFavoriteRow(group.title, action, count > 0, writing, !loading && !saving, group) {
                    applyEdit(LocalPlaylistEdit.Membership(group.key, count == 0, count))
                }
            }
            if (page > 0 || targets.page.more) LocalPageButtons(page, targets.page.more) { page = it }
        }
    }
    feedback?.let { LocalFeedback(it) }
}

@Composable
private fun LocalFeedback(text: String) {
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun LocalFavoriteRow(
    title: String, detail: String, selected: Boolean, working: Boolean, enabled: Boolean,
    group: LocalGroup? = null, change: () -> Unit,
) {
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val view = LocalView.current
    var lastTap by remember(group?.key) { mutableLongStateOf(-1000L) }
    val action = Modifier.semantics { stateDescription = if (selected) "已收藏，点按移除" else "未收藏，点按添加" }
        .tvControlOutline().toggleable(selected, enabled, Role.Checkbox) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastTap >= 350) {
                lastTap = now
                view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                if (!tv) focus.clearFocus()
                change()
            }
        }
    val cover = group?.let { Track(it.key, it.title, "", artwork = it.cover) }
    FavoriteRow(title, detail, cover, selected, working, action, local = true)
}
