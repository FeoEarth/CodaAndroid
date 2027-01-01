// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 PlaylistHeader, PlaylistTrackSort and MusicLibrarySort.
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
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

internal enum class SongOrder(@field:androidx.annotation.StringRes val titleRes: Int) {
    Original(R.string.nav_sort_original), Reverse(R.string.nav_sort_reverse), Title(R.string.nav_sort_title), Album(R.string.nav_sort_album), Artist(R.string.nav_sort_artist),
    Newest(R.string.nav_sort_newest), Oldest(R.string.nav_sort_oldest);

    val needsTime get() = this == Newest || this == Oldest

    fun sort(input: List<Track>, addedTimes: List<Long> = emptyList()) = sortByTrack(input, addedTimes) { it }

    fun <T> sortByTrack(input: List<T>, addedTimes: List<Long> = emptyList(), track: (T) -> Track): List<T> {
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
        val compare = if (android.os.Build.VERSION.SDK_INT >= 24) {
            val collator = Collator.getInstance().apply {
                strength = Collator.SECONDARY
                if (this is RuleBasedCollator) numericCollation = true
            }
            Comparator<String> { left, right -> collator.compare(left, right) }
        } else legacySongComparator()
        // Stable sort: equal titles keep their provider order, including duplicates.
        return input.sortedWith { a, b -> compare.compare(field(track(a)), field(track(b))) }
    }
}

private fun legacySongComparator(): Comparator<String> {
    val collator = java.text.Collator.getInstance().apply { strength = java.text.Collator.SECONDARY }
    // Compare digit runs without parsing an unbounded song number into a fixed-size integer.
    val digits = Regex("[0-9]+")
    return Comparator { left, right ->
        var a = 0
        var b = 0
        while (true) {
            val x = digits.find(left, a) ?: break
            val y = digits.find(right, b) ?: break
            val prefix = collator.compare(left.substring(a, x.range.first), right.substring(b, y.range.first))
            if (prefix != 0) return@Comparator prefix
            val l = x.value.trimStart('0')
            val r = y.value.trimStart('0')
            if (l.length != r.length) return@Comparator l.length.compareTo(r.length)
            if (l != r) return@Comparator l.compareTo(r)
            a = x.range.last + 1
            b = y.range.last + 1
        }
        collator.compare(left.substring(a), right.substring(b))
    }
}

internal fun filterSongs(input: List<Track>, filter: String): List<Track> {
    val query = filter.trim()
    return if (query.isEmpty()) input else input.filter { it.matchesSong(query) }
}

internal fun Track.matchesSong(query: String) =
    title.contains(query, true) || artist.contains(query, true) || album.contains(query, true)

@Composable
internal fun SongMoreMenu(
    menu: CodaMenuState, order: SongOrder?, hasTimes: Boolean, change: (SongOrder) -> Unit,
    platforms: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var sorting by remember(menu.expanded) { mutableStateOf(false) }
    var switching by remember(menu.expanded, platforms != null) { mutableStateOf(false) }
    val title = if (switching) stringResource(R.string.nav_switch) else if (sorting) stringResource(R.string.nav_sort) else stringResource(R.string.nav_more_actions)
    CodaMenu(menu, title, anchorVisible = LocalPhoneTabVisible.current,
        width = 224.dp, contentKey = title) {
        if (switching) {
            CodaMenuItem(stringResource(R.string.nav_sorting_back)) { switching = false }
            CodaMenuDivider()
            platforms?.invoke()
        } else if (sorting) {
            CodaMenuItem(stringResource(R.string.nav_sorting_back)) { sorting = false }
            CodaMenuDivider()
            SongOrder.entries.filter { hasTimes || !it.needsTime }.forEach { option ->
                CodaMenuItem(stringResource(option.titleRes), selected = option == order) {
                    menu.dismiss()
                    change(option)
                }
            }
        } else {
            if (order != null) CodaMenuItem(stringResource(R.string.nav_sort), subtitle = stringResource(order.titleRes)) { sorting = true }
            if (platforms != null) CodaMenuItem(stringResource(R.string.nav_switch)) { switching = true }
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
    val tv = LocalTvEnvironment.current.active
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
        if (!tv) focus.clearFocus()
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
    model: CodaModel, tracks: List<Track>, cover: Track?, metadata: String, placeholder: String,
    bottom: Dp, loading: Boolean, failed: Boolean, retry: () -> Unit,
    avatar: String? = null, showAvatar: Boolean = false, empty: String = stringResource(R.string.nav_no_tracks),
    addedTimes: List<Long> = emptyList(), source: Long = 0, ranks: Map<String, ChartRank> = emptyMap(),
    remove: ((Track) -> Unit)? = null, removeLabel: String = "从歌单移除",
    showProvider: Boolean = false, emptyContent: (@Composable () -> Unit)? = null,
    filters: @Composable () -> Unit = {}, footer: LazyListScope.() -> Unit = {},
    actions: @Composable (displayed: List<Track>, order: SongOrder, change: (SongOrder) -> Unit) -> Unit,
) {
    val list = rememberSongList(tracks, addedTimes, loading)
    val filtering = list.query.isNotBlank()
    val pending = tracks.isEmpty() && loading
    val visible = list.tracks
    LocalCoverFlowSongs.current?.PublishTracks(visible, loading)
    val wide = LocalWideBrowse.current
    val inset = catalogInset(wide)
    CollectionPanes(bottom, search = {
        SearchField(list.query, list.search, placeholder, list.finish, Modifier.fillMaxWidth(),
            height = 44.dp, capsule = true, enabled = !pending, cancellable = true)
    }, header = { size ->
        filters()
        if (pending) {
            SkeletonBlock(Modifier.size(size))
        } else if (cover != null) {
            TabletDetailHeader(cover, metadata, size, avatar = avatar, showsAvatar = showAvatar) {
                actions(visible, list.order, list.sort)
            }
        } else {
            MutedText(metadata)
            actions(visible, list.order, list.sort)
        }
    }) { width ->
        LazyColumn(Modifier.fillMaxSize().tvSongListPane(visible.isNotEmpty() || failed).tvListNavigation(list.viewport).imePadding(), state = list.viewport,
            contentPadding = PaddingValues(top = if (wide) 16.dp else 0.dp, bottom = bottom + 16.dp)) {
            if (!wide) item(key = "collection header") {
                Column {
                    SearchField(list.query, list.search, placeholder, list.finish, Modifier.padding(horizontal = inset).padding(top = 8.dp),
                        capsule = true, enabled = !pending, cancellable = true)
                    filters()
                    if (cover == null) {
                        if (tracks.isNotEmpty()) Column(Modifier.padding(horizontal = inset, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MutedText(metadata)
                            actions(visible, list.order, list.sort)
                        }
                    } else if (pending) CollectionSkeleton(width)
                    else {
                        CoverDetailHero(cover, metadata, width, circularArtwork = false, showsAvatar = showAvatar,
                            avatar = avatar) {
                            actions(visible, list.order, list.sort)
                        }
                    }
                }
            }
            if (pending) items(6, contentType = { "placeholder" }) { SongRowSkeleton() }
            else {
                if (filtering) item(key = "match count") {
                    Text(if (list.updating) stringResource(R.string.nav_searching) else stringResource(R.string.nav_matches, visible.size),
                        Modifier.padding(horizontal = inset, vertical = 6.dp).semantics {
                            liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                        }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (failed || !list.updating && visible.isEmpty()) item(key = "track status") {
                    Box(Modifier.fillMaxWidth().heightIn(min = if (visible.isEmpty()) 180.dp else 56.dp),
                        contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (!filtering && !failed && emptyContent != null) emptyContent()
                            else FeedStatus(loading, failed, if (filtering) stringResource(R.string.nav_no_songs) else empty, retry)
                            if (filtering && !failed) TextButton(onClick = { list.search(""); list.finish() }) { Text(stringResource(R.string.nav_clear_search)) }
                        }
                    }
                }
                if (visible.isNotEmpty()) catalogTrackList(visible, model, width, wide, remove = remove, ranks = ranks,
                    source = source, removeLabel = removeLabel, showProvider = showProvider)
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
    val loading = stringResource(R.string.nav_loading)
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp).semantics { contentDescription = loading },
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
