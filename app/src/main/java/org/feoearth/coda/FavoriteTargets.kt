// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val LikesTitle = "我喜欢的音乐"

internal fun favoritePlaylists(
    provider: MusicProvider, entries: List<CatalogEntry>, query: String,
): List<CatalogEntry> = entries.asSequence()
    .filter { it.provider == provider && it.editablePlaylist && it.title.contains(query.trim(), ignoreCase = true) }
    .distinctBy { it.playlistHandle }.toList()

internal fun LazyListScope.cloudFavoriteRows(
    provider: MusicProvider, track: Track, library: ScriptLibrary, query: String, actions: FavoriteActions,
) {
    val data = library.content(provider)
    val source = provider.sourceId
    val canLike = library.canLike(provider)
    val canEdit = library.canEdit(provider)
    val liked = data.entries.firstOrNull { it.likedList }
    val showLikes = LikesTitle.contains(query, true) || liked?.title?.contains(query, true) == true
    if (showLikes) item("likes:$source") {
        val included = library.liked(track)
        val readable = included != null || library.canReadLikes(provider)
        FavoriteTarget(null, included, permitted = canLike && readable, loading = data.loading && canLike,
            library = library, actions = actions, unavailable = if (!canLike) "平台不支持喜欢操作" else "平台无法查询喜欢状态")
    }
    val lists = if (canEdit) favoritePlaylists(provider, data.entries, query) else emptyList()
    itemsIndexed(lists, key = { _, entry -> "list:$source:${entry.playlistHandle}" }) { index, entry ->
        if (library.canEdit(entry)) {
            val included = library.contains(entry, track)
            val readable = included != null || library.canReadPlaylist(provider)
            // Only warm the first visible rows of the selected platform. Search and
            // long lists use an explicit check, never a request for every playlist.
            if (query.isEmpty() && index < 3 && readable && included == null && !data.loading) {
                LaunchedEffect(actions, entry.playlistHandle) { library.loadMembership(entry, track) }
            }
            FavoriteTarget(entry, included, permitted = readable, loading = false,
                library = library, actions = actions, unavailable = "平台无法查询歌单内容")
        }
    }
    item("status:$source") {
        when {
            data.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            data.error != null -> FavoriteRetry(data.error) { library.refresh(provider) }
            !canEdit -> MutedText("该平台不支持编辑其他歌单")
            lists.isEmpty() && query.isEmpty() -> MutedText("暂无可编辑歌单")
            lists.isEmpty() && !showLikes -> MutedText("没有找到匹配的歌单")
        }
    }
}

@Composable
private fun FavoriteTarget(
    entry: CatalogEntry?, included: Boolean?, permitted: Boolean, loading: Boolean,
    library: ScriptLibrary, actions: FavoriteActions, unavailable: String,
) {
    val pending = actions.pending == (entry?.let { "list:${it.playlistHandle}" } ?: "likes") || loading && included == null
    val focus = LocalFocusManager.current
    val view = LocalView.current
    val title = entry?.title ?: LikesTitle
    val state = when {
        pending -> "正在更新"
        !permitted -> unavailable
        included == null -> "收藏状态未知"
        included -> "已收藏"
        else -> "未收藏"
    }
    val label = when (included) {
        null -> "查询收藏状态"
        true -> "从歌单移除"
        false -> "收藏到歌单"
    }
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { stateDescription = state }
        .clickable(enabled = permitted && !pending && !library.busy && !actions.working,
            role = Role.Button, onClickLabel = label) {
            focus.clearFocus()
            if (included != null) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            actions.select(entry, included)
        }.padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (entry != null) Artwork(entry.displayTrack(), Modifier.size(36.dp), pixels = 128)
        else Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            FavoriteGlyph(included, if (included == true) colors.primary else colors.onSurfaceVariant,
                Modifier.size(24.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val subtitle = when {
                !permitted -> state
                entry != null -> entry.songCountLabel
                else -> null
            }
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
        }
        when {
            pending -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            !permitted -> Unit
            included == null -> Text("查询", color = colors.primary, style = MaterialTheme.typography.labelLarge)
            else -> CodaCheck(included)
        }
    }
}
