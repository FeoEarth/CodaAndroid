// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val FavoriteTitle = "收藏到歌单"

@Composable
internal fun FavoritePanel(model: CodaModel, track: Track, close: () -> Unit) =
    FavoritePicker(model, track, player = true, close = close)

@Composable
internal fun FavoriteSheet(model: CodaModel, track: Track, dismiss: () -> Unit) =
    FavoritePicker(model, track, player = false, close = dismiss)

@Composable
private fun FavoriteFrame(
    motion: PanelMotion?, close: () -> Unit, menu: @Composable () -> Unit, content: @Composable (Modifier) -> Unit,
) {
    if (motion != null) {
        GlassPlaylistWindow(FavoriteTitle, close, headerAction = menu, motion = motion) {
            content(Modifier.heightIn(max = 460.dp))
        }
        return
    }
    Column(Modifier.fillMaxSize().semantics { paneTitle = FavoriteTitle },
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(FavoriteTitle, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            menu()
            PlaylistControl(Icons.Default.Close, "关闭$FavoriteTitle", player = true, click = close)
        }
        content(Modifier.weight(1f).avoidImeOverlap())
    }
}

internal fun favoriteOrder(active: List<MusicProvider>, own: MusicProvider?): List<MusicProvider> =
    active.distinct().sortedBy { it != own }

internal fun Track.allowsFavoriteAccount(account: SavedMusicAccount): Boolean =
    account.active && (!privateCloud || account.provider == libraryProvider && account.id == cloudAccount)

private data class FavoriteSession(val provider: MusicProvider, val account: String, val generation: Int)

@Composable
private fun FavoritePicker(model: CodaModel, track: Track, player: Boolean, close: () -> Unit) {
    val accounts = model.musicAccounts
    val library = model.scriptLibrary
    val own = track.libraryProvider
    val cloud = track.canSaveToPlatform()
    val active = if (cloud) accounts.enabledAccounts.filter(track::allowsFavoriteAccount) else emptyList()
    val sessions = active.filter { library.canLike(it.provider) || library.canEdit(it.provider) }
        .map { FavoriteSession(it.provider, it.id, accounts.generation(it.provider)) }
    val expired = if (!cloud) emptyList() else accounts.saved.filter {
        track.allowsFavoriteAccount(it) && accounts.directory.enabled(it) && expiredMusicAccounts[it.provider] == it.id
    }
    val context = LocalContext.current.applicationContext
    val motion = if (player) null else rememberPanelMotion(close)
    val added: (String) -> Unit = { message ->
        android.widget.Toast.makeText(context, message, android.widget.Toast.LENGTH_SHORT).show()
        (motion?.close ?: close).invoke()
    }
    // Dispose matching, pending operations and drafts together on account changes.
    key(track, sessions) {
        val providers = favoriteOrder(sessions.map { it.provider }, own)
        var expanded by remember { mutableStateOf(own?.takeIf { it in providers }) }
        val selected = expanded
        val matches = remember { mutableStateMapOf<MusicProvider, FavoriteMatch>() }
        var attempt by remember { mutableIntStateOf(0) }
        LaunchedEffect(selected, attempt) {
            if (selected == null) return@LaunchedEffect
            val previous = matches[selected] as? FavoriteMatch.Found
            if (previous == null || !FavoriteMatching.current(selected, previous)) {
                matches.remove(selected)
                matches[selected] = try {
                    FavoriteMatching.resolve(track, selected, refresh = attempt > 0)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    FavoriteMatch.Failed("匹配失败，请检查网络和平台权限")
                }
            }
            if (matches[selected] is FavoriteMatch.Found) library.refresh(selected, force = false)
        }

        val target = selected?.let { matches[it] } as? FavoriteMatch.Found
        val actions = key(selected, target) {
            rememberFavoriteActions(model, selected, target, added)
        }
        var editing by remember { mutableStateOf<FavoriteDraft?>(null) }
        val draft = editing
        val working = actions.working || draft?.savingLocal == true
        val platforms = providers.filter(library::canCreate)
        FavoriteFrame(motion, close, menu = {
            FavoriteCreateMenu(platforms, track.localUri != null, !working && !library.busy, player) {
                actions.feedback = null
                attempt = 0
                expanded = it.provider
                editing = it
            }
        }) { modifier ->
            val focus = LocalFocusManager.current
            val tv = LocalTvEnvironment.current.active
            val scope = rememberCoroutineScope()
            val list = rememberLazyListState()
            var query by rememberSaveable(track.id) { mutableStateOf("") }
            val filter = query.trim()
            LaunchedEffect(draft) { if (draft != null) list.scrollToItem(0) }
            Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SearchField(query, { query = it }, "搜索歌单", { if (!tv) focus.clearFocus() },
                    Modifier.clip(CircleShape), height = 42.dp, capsule = true)
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).tvListNavigation(list), state = list) {
                    if (draft != null) item("create") {
                        val local = draft.provider == null
                        val ready = local || target != null && draft.provider == selected &&
                            selected in platforms && !library.busy
                        FavoriteEditor(draft, working, ready, player, cancel = {
                            focus.clearFocus()
                            editing = null
                        }) {
                            focus.clearFocus()
                            if (local) scope.launch {
                                draft.saveLocal({ context.localMusic.editPlaylistTarget(track.id, it) }, added)
                            } else actions.create(draft.title, draft.privateList) { editing = null }
                        }
                        if (!local && target == null) {
                            FavoriteMatchStatus(draft.provider?.let { matches[it] }) { attempt++ }
                        }
                    }
                    for (provider in providers) {
                        val open = provider == selected
                        val source = provider.sourceId
                        item("group:$source") {
                            val preview = if (!open && filter.isNotBlank() && library.canEdit(provider)) {
                                val entries = library.content(provider).entries
                                remember(entries, filter) { favoritePlaylists(provider, entries, filter).size }
                            } else 0
                            FavoriteGroup(provider, open, own == provider, matches[provider], preview,
                                enabled = !working && !library.busy) {
                                if (!tv) focus.clearFocus()
                                attempt = 0
                                editing = null
                                expanded = if (open) null else provider
                            }
                        }
                        if (!open) continue
                        val match = matches[provider]
                        if (match is FavoriteMatch.Found) {
                            cloudFavoriteRows(provider, match.track, library, filter, actions)
                        } else if (draft == null) item("match:$source") {
                            FavoriteMatchStatus(match) { attempt++ }
                        }
                    }
                    for (account in expired) item("expired:${account.provider.sourceId}") {
                        FavoriteNotice("${account.provider.label} 登录已失效，请在账号与平台中重新登录")
                    }
                    if (cloud && providers.isEmpty() && expired.isEmpty()) item("signin") {
                        FavoriteNotice(when {
                            !accounts.initialized -> "正在恢复平台账号…"
                            active.isNotEmpty() -> "当前平台不支持收藏或编辑歌单"
                            track.privateCloud -> "云盘歌曲仅支持原平台的所属账号，请切换账号并启用平台"
                            else -> "登录并启用音乐平台后可收藏到云端"
                        })
                    }
                    item("local") { LocalFavoriteTargets(model, track, filter, added) }
                    if (!cloud && filter.isEmpty()) item("scope") { FavoriteNotice("这首歌仅支持本地收藏") }
                }
                FavoriteFeedback(actions)
            }
        }
    }
}

@Composable
private fun FavoriteMatchStatus(match: FavoriteMatch?, retry: () -> Unit) {
    if (match == null) FavoriteLoading()
    else FavoriteRetry((match as? FavoriteMatch.Failed)?.message ?: "未找到同一录音", retry)
}

@Composable
private fun FavoriteGroup(
    provider: MusicProvider, open: Boolean, own: Boolean, match: FavoriteMatch?,
    preview: Int, enabled: Boolean, toggle: () -> Unit,
) {
    val description = when {
        preview > 0 -> "找到 $preview 个歌单"
        own -> "歌曲所属平台"
        match is FavoriteMatch.Found -> "已匹配 · ${match.track.title} · ${match.track.artist}"
        match is FavoriteMatch.NotFound -> "未找到同一录音"
        match is FavoriteMatch.Failed -> "匹配失败"
        open -> "正在匹配这首歌…"
        else -> "展开后匹配这首歌"
    }
    val rotation = animateFloatAsState(if (open) 180f else 0f,
        if (LocalReducedMotion.current) snap() else CodaMotion.settle, label = "Playlist provider")
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
        heading()
        stateDescription = if (open) "已展开" else "已收起"
    }.tvControlOutline().clickable(enabled, role = Role.Button, onClick = toggle).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(PlatformMarks[provider], null, Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(provider.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(description, fontSize = 13.sp, lineHeight = 17.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(20.dp).graphicsLayer { rotationZ = rotation.value },
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun FavoriteRetry(message: String, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = retry) { Text("重试") }
    }
}
