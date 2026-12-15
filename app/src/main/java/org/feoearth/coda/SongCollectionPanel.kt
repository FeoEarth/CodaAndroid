// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 PlaylistHeader, PlaylistTrackSort and MusicLibrarySort.
package org.feoearth.coda

import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class SongOrder(val title: String) {
    Original("默认顺序"), Reverse("倒序"), Title("歌曲名"), Album("专辑名"), Artist("歌手名"),
    Newest("添加时间（由新到旧）"), Oldest("添加时间（由旧到新）");

    val needsTime get() = this == Newest || this == Oldest

    fun sort(input: List<Track>, addedTimes: List<Long> = emptyList()): List<Track> {
        val field: (Track) -> String = when (this) {
            Original -> return input
            Reverse -> return input.asReversed()
            Newest, Oldest -> {
                if (addedTimes.size != input.size) return input
                val indices = if (this == Newest) input.indices.sortedByDescending { addedTimes[it] }
                    else input.indices.sortedBy { addedTimes[it] }
                return indices.map(input::get)
            }
            Title -> Track::title
            Album -> Track::album
            Artist -> Track::artist
        }
        val collator = Collator.getInstance().apply {
            strength = Collator.SECONDARY
            if (this is RuleBasedCollator) numericCollation = true
        }
        // Stable sort: equal titles keep their provider order, including duplicates.
        return input.sortedWith { a, b -> collator.compare(field(a), field(b)) }
    }
}

internal fun filterSongs(input: List<Track>, filter: String): List<Track> {
    val query = filter.trim()
    return if (query.isEmpty()) input else input.filter {
        it.title.contains(query, true) || it.artist.contains(query, true) || it.album.contains(query, true)
    }
}

@Composable
internal fun SongMoreMenu(
    menu: CodaMenuState, order: SongOrder?, hasTimes: Boolean, change: (SongOrder) -> Unit,
    platforms: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var sorting by remember(menu.expanded) { mutableStateOf(false) }
    var switching by remember(menu.expanded, platforms != null) { mutableStateOf(false) }
    val title = if (switching) "切换平台" else if (sorting) "排序方式" else "更多操作"
    CodaMenu(menu, title, anchorVisible = LocalPhoneTabVisible.current,
        width = 224.dp, contentKey = title) {
        if (switching) {
            CodaMenuItem("返回更多操作") { switching = false }
            CodaMenuDivider()
            platforms?.invoke()
        } else if (sorting) {
            CodaMenuItem("返回更多操作") { sorting = false }
            CodaMenuDivider()
            SongOrder.entries.filter { hasTimes || !it.needsTime }.forEach { option ->
                CodaMenuItem(option.title, selected = option == order) {
                    menu.dismiss()
                    change(option)
                }
            }
        } else {
            if (order != null) CodaMenuItem("排序方式", subtitle = order.title) { sorting = true }
            if (platforms != null) CodaMenuItem("切换平台") { switching = true }
            content()
        }
    }
}

private data class SongResult(val order: SongOrder, val query: String, val tracks: List<Track>)

@Composable
internal fun rememberSongList(
    tracks: List<Track>, addedTimes: List<Long>, loading: Boolean,
): SongListView {
    var query by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(SongOrder.Original) }
    val order = if (selected.needsTime && addedTimes.size != tracks.size) SongOrder.Original else selected
    val focus = LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val full = rememberLazyListState()
    val filtered = rememberLazyListState()
    val filter = query.trim()
    val scroll = if (filter.isEmpty()) full else filtered
    val pending = loading && tracks.isEmpty()
    // Keep the previous committed rows during edits, but never across changes of source.
    var last by remember(tracks, addedTimes) {
        mutableStateOf<SongResult?>(null, referentialEqualityPolicy())
    }
    val ordered = when (order) {
        SongOrder.Original -> tracks
        SongOrder.Reverse -> remember(tracks) { tracks.asReversed() }
        else -> {
            var sorted by remember(tracks, addedTimes, order) { mutableStateOf<List<Track>?>(null) }
            LaunchedEffect(tracks, addedTimes, order) {
                sorted = withContext(Dispatchers.Default) { order.sort(tracks, addedTimes) }
            }
            sorted
        }
    }
    val current = when {
        ordered == null -> null
        filter.isEmpty() -> remember(order, ordered) { SongResult(order, filter, ordered) }
        ordered.size <= 150 -> remember(ordered, filter, order) { SongResult(order, filter, filterSongs(ordered, filter)) }
        else -> {
            LaunchedEffect(ordered, filter, order) {
                val result = withContext(Dispatchers.Default) { filterSongs(ordered, filter) }
                last = SongResult(order, filter, result)
            }
            last?.takeIf { it.order == order && it.query == filter }
        }
    }
    if (current != null) SideEffect { if (last !== current) last = current }
    val visible = current ?: last
    // Never clamp restored scroll offsets against a temporary empty list or skeleton.
    val viewport = if (pending || visible == null) rememberLazyListState() else scroll
    fun finish() {
        keyboard?.hide()
        focus.clearFocus()
    }
    LaunchedEffect(viewport) {
        viewport.interactionSource.interactions.collect {
            if (it is androidx.compose.foundation.interaction.DragInteraction.Start) finish()
        }
    }
    return SongListView(query, order, viewport, visible?.tracks.orEmpty(), current == null, { next ->
        query = next
        if (next.isNotBlank()) filtered.requestScrollToItem(0)
    }, { next ->
        finish()
        selected = next
    }, ::finish)
}

internal class SongListView(
    val query: String, val order: SongOrder, val viewport: LazyListState,
    val tracks: List<Track>, val updating: Boolean, val search: (String) -> Unit,
    val sort: (SongOrder) -> Unit, val finish: () -> Unit,
)

@Composable
internal fun SongCollectionPanel(
    model: CodaModel, tracks: List<Track>, cover: Track, metadata: String, placeholder: String,
    bottom: Dp, loading: Boolean, failed: Boolean, retry: () -> Unit,
    avatar: String? = null, showAvatar: Boolean = false, empty: String = "暂无歌曲",
    coverFlowTracks: MutableState<List<Track>?>? = null,
    addedTimes: List<Long> = emptyList(), source: Long = 0, ranks: Map<String, ChartRank> = emptyMap(),
    remove: ((Track) -> Unit)? = null, removeLabel: String = "从歌单移除",
    filters: @Composable () -> Unit = {}, footer: LazyListScope.() -> Unit = {},
    actions: @Composable (displayed: List<Track>, order: SongOrder, change: (SongOrder) -> Unit) -> Unit,
) {
    val list = rememberSongList(tracks, addedTimes, loading)
    val filtering = list.query.isNotBlank()
    val pending = tracks.isEmpty() && loading
    val visible = list.tracks
    // Hand the same list reference to the active landscape window, without sorting again.
    if (coverFlowTracks != null) SideEffect { coverFlowTracks.value = visible }
    val inset = catalogInset(false)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        LazyColumn(Modifier.fillMaxSize().imePadding(), state = list.viewport,
            contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
            item(key = "collection header") {
                Column {
                    SearchField(list.query, list.search, placeholder, list.finish, Modifier.padding(horizontal = inset).padding(top = 8.dp),
                        capsule = true, enabled = !pending, cancellable = true)
                    filters()
                    if (pending) CollectionSkeleton(width)
                    else {
                        CoverDetailHero(cover, metadata, width, false, circularArtwork = false, showsAvatar = showAvatar,
                            avatar = avatar) {
                            actions(visible, list.order, list.sort)
                        }
                    }
                }
            }
            if (pending) items(6, contentType = { "placeholder" }) { SongRowSkeleton() }
            else {
                if (filtering) item(key = "match count") {
                    Text(if (list.updating) "正在搜索…" else "找到 ${visible.size} 首匹配歌曲",
                        Modifier.padding(horizontal = inset, vertical = 6.dp).semantics {
                            liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (failed || !list.updating && visible.isEmpty()) item(key = "track status") {
                    Box(Modifier.fillMaxWidth().heightIn(min = if (visible.isEmpty()) 180.dp else 56.dp),
                        contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            FeedStatus(loading, failed, if (filtering) "没有匹配的歌曲" else empty, retry)
                            if (filtering && !failed) TextButton(onClick = { list.search(""); list.finish() }) { Text("清空搜索") }
                        }
                    }
                }
                if (visible.isNotEmpty()) catalogTrackList(visible, model, width, false, remove = remove, ranks = ranks,
                    source = source, removeLabel = removeLabel)
                if (!filtering && !list.updating) footer()
            }
        }
    }
}

@Composable
private fun SkeletonBlock(modifier: Modifier) {
    Spacer(modifier.background(MaterialTheme.colorScheme.onSurface.copy(.10f), RoundedCornerShape(10.dp)))
}

@Composable
private fun CollectionSkeleton(width: Dp) {
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp).semantics { contentDescription = "正在加载歌曲" },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SkeletonBlock(Modifier.size(minOf(width * .68f, 300.dp)))
        SkeletonBlock(Modifier.width(200.dp).height(26.dp))
        SkeletonBlock(Modifier.width(116.dp).height(20.dp))
        SkeletonBlock(Modifier.width(160.dp).height(18.dp))
        SkeletonBlock(Modifier.fillMaxWidth(.74f).height(56.dp))
    }
}

@Composable
private fun SongRowSkeleton() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SkeletonBlock(Modifier.size(48.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SkeletonBlock(Modifier.fillMaxWidth(.65f).height(16.dp))
            SkeletonBlock(Modifier.fillMaxWidth(.43f).height(13.dp))
        }
    }
}
