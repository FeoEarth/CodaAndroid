// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// A song can appear in several files. Keep its cloud ID and source attached through every sort.
internal data class CloudFile(val provider: MusicProvider, val item: ScriptCloudItem, val sourceIndex: Int) {
    // Identical songs and even duplicate cloud IDs may occur within a page.
    val key get() = provider.sourceId + "/" + sourceIndex + "/" + item.id
}
internal class CloudSection(val songs: List<CloudFile>, val unmatched: List<CloudFile>) {
    val queue = songs.map { requireNotNull(it.item.track) }
}

internal fun cloudSection(
    files: Map<MusicProvider, List<ScriptCloudItem>>, query: String, order: SongOrder,
): CloudSection {
    val filter = query.trim()
    val songs = mutableListOf<CloudFile>()
    val unmatched = mutableListOf<CloudFile>()
    for ((provider, items) in files) for ((index, item) in items.withIndex()) {
        val song = item.track
        if (song == null) {
            if (item.name.contains(filter, ignoreCase = true)) unmatched += CloudFile(provider, item, index)
        } else if (filter.isEmpty() || song.matchesSong(filter)) songs += CloudFile(provider, item, index)
    }
    return CloudSection(order.sortByTrack(songs) { requireNotNull(it.item.track) }, unmatched)
}

internal class CloudListing(
    pages: List<Pair<MusicProvider, List<ScriptCloudItem>>>, query: String, order: SongOrder, grouped: Boolean,
) {
    val byProvider = if (grouped) pages.associate { (provider, files) ->
        provider to cloudSection(mapOf(provider to files), query, order)
    } else emptyMap()
    val merged = if (grouped) null else cloudSection(pages.toMap(), query, order)
    val queue = merged?.queue ?: byProvider.values.flatMap { it.queue }
    val empty = queue.isEmpty() && merged?.unmatched.isNullOrEmpty() && byProvider.values.all { it.unmatched.isEmpty() }
}

@Composable
internal fun CloudLibrary(
    model: CodaModel, platform: MusicProvider?, bottom: Dp, showBack: Boolean, back: () -> Unit,
    select: (MusicProvider?) -> Unit,
) {
    val accounts = model.musicAccounts
    val providers = accounts.providers.filter { PluginHub.supports(it, "coda.cloud@1", "getCloudTracks") }
    val selected = platform?.takeIf { it in providers }
    val visible = LocalPhoneTabVisible.current
    val states = providers.filter { selected == null || it == selected }.associateWith { provider ->
        key(provider) { rememberScriptCloud(provider, accounts.generation(provider), visible) }
    }
    val title = stringResource(R.string.nav_cloud_title)
    val wide = LocalWideBrowse.current
    Column(Modifier.widthIn(max = if (wide) Dp.Infinity else 700.dp).fillMaxSize()) {
        if (showBack) CatalogBackBar(stringResource(R.string.nav_library), title, back)
        if (providers.isEmpty()) {
            FeedStatus(false, false, stringResource(R.string.nav_cloud_none)) {}
            return@Column
        }
        val sources: @Composable () -> Unit = {
            if (providers.size > 1) CollectionPlatformFilterRow(providers, selected, if (wide) 0.dp else catalogInset(false),
                allTitle = stringResource(R.string.nav_cloud_all)) { if (selected != it) select(it) }
        }
        if (!wide) sources()
        CloudFiles(states, model, bottom, sources)
    }
}

@Composable
internal fun CloudFiles(
    states: Map<MusicProvider, ScriptCloudState>, model: CodaModel, bottom: Dp, sources: @Composable () -> Unit = {},
) {
    var query by rememberSaveable { mutableStateOf("") }
    var order by rememberSaveable { mutableStateOf(SongOrder.Original) }
    var groupByProvider by rememberSaveable { mutableStateOf(false) }
    val grouped = groupByProvider && states.size > 1
    // Map equality ignores the order chosen in platform settings.
    val pages = states.values.map { it.provider to it.page?.files.orEmpty() }
    val filter = query.trim()
    val sorting = order
    var listing by remember(pages, filter, sorting, grouped) { mutableStateOf<CloudListing?>(null) }
    LaunchedEffect(pages, filter, sorting, grouped) {
        listing = withContext(Dispatchers.Default) { CloudListing(pages, filter, sorting, grouped) }
    }
    val displayed = listing
    val tracks = displayed?.queue.orEmpty()
    LocalCoverFlowSongs.current?.PublishTracks(tracks, displayed == null || states.values.any { it.busy })
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val tv = LocalTvEnvironment.current.active
    val full = rememberLazyListState()
    val filtered = rememberLazyListState()
    val scroll = if (query.isBlank()) full else filtered
    val wide = LocalWideBrowse.current
    val inset = if (wide) 0.dp else catalogInset(false)
    val search: @Composable () -> Unit = {
        SearchField(query, { query = it; filtered.requestScrollToItem(0) },
            stringResource(R.string.nav_cloud_search), { if (!tv) focus.clearFocus() },
            Modifier.padding(horizontal = inset, vertical = if (wide) 0.dp else 8.dp),
            height = if (wide) 44.dp else 40.dp, capsule = true, cancellable = true)
    }
    val actions: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(horizontal = inset), verticalAlignment = Alignment.CenterVertically) {
            TextButton({ model.play(tracks, 0) }, enabled = tracks.isNotEmpty()) {
                Text(stringResource(R.string.nav_play_all))
            }
            val count = if (displayed == null) stringResource(R.string.nav_loading)
                else stringResource(R.string.nav_song_count, tracks.size)
            Text(count, Modifier.weight(1f))
            Box {
                val menu = rememberCodaMenuState()
                IconButton({ menu.open() }) { Icon(PlayerIcons.More, stringResource(R.string.nav_more_actions)) }
                SongMoreMenu(menu, order, false, { order = it }) {
                    if (states.size > 1) CodaMenuItem(stringResource(R.string.nav_cloud_group), selected = grouped) {
                        menu.dismiss()
                        groupByProvider = !grouped
                    }
                }
            }
        }
    }
    CollectionPanes(bottom, search = search, header = { size ->
        sources()
        val title = stringResource(R.string.nav_cloud_title)
        val cover = Track("cloud", title, states.keys.singleOrNull()?.label.orEmpty(), artwork = tracks.firstOrNull()?.artwork)
        TabletDetailHeader(cover, "", size, actions = actions)
    }) { width ->
        LazyColumn(Modifier.fillMaxSize().imePadding(), state = scroll,
            contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
            if (!wide) item(key = "search") {
                search()
                actions()
            }
            states.values.forEach { state ->
                val section = displayed?.byProvider?.get(state.provider)
                item(key = "controls/" + state.provider.sourceId) {
                    CloudSourceControls(state, section?.queue.orEmpty(), model, scope)
                }
                if (section != null) cloudRows(section, states, model, false, width, wide)
            }
            displayed?.merged?.let { cloudRows(it, states, model, states.size > 1, width, wide) }
            if (filter.isNotEmpty() && displayed?.empty == true
                && states.values.none { it.busy || it.failed } && pages.any { it.second.isNotEmpty() }) {
                item { FeedStatus(false, false, stringResource(R.string.nav_no_results)) {} }
            }
        }
    }
}

private fun LazyListScope.cloudRows(
    section: CloudSection, states: Map<MusicProvider, ScriptCloudState>, model: CodaModel, showProvider: Boolean, width: Dp, wide: Boolean,
) {
    val inset = catalogInset(false)
    collectionRows(section.songs.size, width, wide, { "song/" + section.songs[it].key }, "cloud-song") { index ->
        val file = section.songs[index]
        val state = states.getValue(file.provider)
        val canDelete = !state.busy && state.adapter.has("coda.cloud@1", "deleteCloudTrack")
        Box(Modifier.padding(horizontal = inset)) {
            TrackRow(section.queue[index], model, play = { model.play(section.queue, index) },
                remove = if (canDelete) ({ state.requestDelete(file.sourceIndex, file.item) }) else null,
                removeLabel = stringResource(R.string.nav_cloud_delete), showProvider = showProvider)
        }
    }
    itemsIndexed(section.unmatched, key = { _, file -> "other/" + file.key }) { _, file ->
        Box(Modifier.padding(horizontal = inset, vertical = 8.dp)) {
            val label = if (showProvider) file.provider.label + " · " + file.item.name else file.item.name
            MutedText(stringResource(R.string.nav_cloud_unmatched, label))
        }
    }
}
