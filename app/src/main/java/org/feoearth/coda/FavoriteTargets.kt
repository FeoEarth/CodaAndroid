// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*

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
        FavoriteTarget(null, included, display = liked, permitted = canLike && readable, loading = data.loading && canLike,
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
            data.loading -> FavoriteLoading()
            data.error != null -> FavoriteRetry(data.error) { library.refresh(provider) }
            !canEdit -> FavoriteNotice("该平台不支持编辑其他歌单")
            lists.isEmpty() && query.isEmpty() -> FavoriteNotice("暂无可编辑歌单")
            lists.isEmpty() && !showLikes -> FavoriteNotice("没有找到匹配的歌单")
        }
    }
}

@Composable
private fun FavoriteTarget(
    entry: CatalogEntry?, included: Boolean?, permitted: Boolean, loading: Boolean,
    library: ScriptLibrary, actions: FavoriteActions, unavailable: String, display: CatalogEntry? = entry,
) {
    val pending = actions.pending == (entry?.let { "list:${it.playlistHandle}" } ?: "likes") || loading && included == null
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val view = LocalView.current
    val title = display?.title?.takeIf { it.isNotBlank() } ?: LikesTitle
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
    val detail = display?.songCountLabel ?: if (entry == null) "红心歌曲" else "歌单"
    val subtitle = when {
        !permitted -> state
        included == true -> "$detail · 已包含这首歌"
        else -> detail
    }
    val action = Modifier.semantics { stateDescription = state }
        .tvControlOutline().clickable(enabled = permitted && !pending && !library.busy && !actions.working,
            role = Role.Button, onClickLabel = label) {
            if (!tv) focus.clearFocus()
            if (included != null) view.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            // A liked-list cover is presentation only. Its mutation must still target likes.
            actions.select(entry, included)
        }
    val artwork = display?.takeIf { entry != null || !it.artwork.isNullOrBlank() }?.displayTrack()
    FavoriteRow(title, subtitle, artwork, included, pending, action, queryable = included == null && permitted)
}
