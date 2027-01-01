// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal enum class SearchTab(val title: String, val kind: CatalogKind? = null) {
    All("综合"), Songs("单曲", CatalogKind.Songs), Artists("歌手", CatalogKind.Artists),
    Albums("专辑", CatalogKind.Albums), Playlists("歌单", CatalogKind.Playlists),
}

@Composable
internal fun ExploreRoot(
    model: CodaModel, searchEditor: SearchEditor, bottom: Dp, wide: Boolean,
    searchKeywords: SearchSuggestions?, onSubmit: (String) -> Unit,
    openResults: (SearchResultRoute) -> Unit, open: (CatalogEntry) -> Unit,
    openCategory: (String) -> Unit, searchFocus: (() -> Unit)? = null, addPlugin: () -> Unit, openCharts: () -> Unit,
) {
    val activeProviders = model.aggregateExplore.activeProviders
    val searchScope = model.catalogSearch.provider
    val sourceOrder = model.musicAccounts.searchProviders
    val query = searchEditor.committed
    val keyword = query.trim()
    val inset = catalogInset(wide)
    val tabVisible = LocalPhoneTabVisible.current
    val scroll = androidx.compose.runtime.key(keyword, searchScope) { rememberLazyListState() }
    val searchRequester = remember { FocusRequester() }
    val focusRequested = searchFocus != null
    val showSearch = wide || sourceOrder.isNotEmpty() || query.isNotEmpty()
    LaunchedEffect(focusRequested) {
        if (focusRequested) scroll.scrollToItem(0)
    }
    LaunchedEffect(tabVisible, activeProviders, keyword.isEmpty(), model.subscriptionSessionVersion) {
        if (tabVisible && keyword.isEmpty()) {
            model.aggregateExplore.loadCharts()
            model.aggregateExplore.loadShelves()
        }
    }
    val categories = remember(activeProviders, model.aggregateExplore.scriptShelves, model.subscriptionSessionVersion) {
        model.aggregateExplore.categories()
    }
    val charts = model.aggregateExplore.interleavedCharts
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        LazyColumn(Modifier.imePadding(), state = scroll, contentPadding = PaddingValues(top = if (wide) TabletTopClearance else 0.dp, bottom = bottom + 16.dp)) {
            item(key = "search") {
                Column(Modifier.padding(horizontal = inset)) {
                    if (!wide) PageTitle(if (keyword.isEmpty()) PhoneTab.Explore.title else stringResource(R.string.nav_search_for, keyword)) { TelevisionSourceButton() }
                    if (wide) TelevisionSourceButton()
                    if (showSearch) SearchField(searchEditor, stringResource(R.string.nav_search_hint), onSubmit,
                        Modifier.padding(top = if (wide) 8.dp else 0.dp).focusRequester(searchRequester), height = if (wide) 48.dp else 40.dp)
                }
                LaunchedEffect(focusRequested) {
                    if (searchFocus != null) {
                        if (showSearch) searchRequester.requestFocus()
                        searchFocus()
                    }
                }
            }
            if (sourceOrder.isEmpty()) {
                item(key = "platforms") {
                    Column(Modifier.padding(horizontal = inset, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        PlatformPrompt(model.musicAccounts, PlatformArea.Search, addPlugin, wide)
                    }
                }
                if (keyword.isNotEmpty() || activeProviders.isEmpty()) return@LazyColumn
            }
            if (searchKeywords != null) item(key = "keywords") {
                SearchKeywordChips(searchKeywords, inset, width, onSubmit, open) { track ->
                    model.play(listOf(track), 0)
                }
            }
            if (keyword.isEmpty()) {
                val chartsLocked = charts.isEmpty() && !model.aggregateExplore.chartsError &&
                    !model.aggregateExplore.chartsLoading && model.aggregateExplore.chartsAwaitingLogin()
                if (chartsLocked || model.aggregateExplore.shelvesAwaitingLogin ||
                    model.aggregateExplore.categoriesAwaitingLogin) {
                    item(key = "explore-login") {
                        val settings = LocalPluginAction.current
                        TextButton(onClick = { settings?.invoke(null, SettingsPage.Overview) ?: addPlugin() },
                            modifier = Modifier.padding(horizontal = inset)) {
                            Text(stringResource(R.string.nav_sign_explore), maxLines = 1)
                        }
                    }
                }
                if (!chartsLocked && activeProviders.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }) {
                    item(key = "explore-charts") {
                        ExploreChartsShelf(
                            charts = charts,
                            loading = model.aggregateExplore.chartsLoading && charts.isEmpty(),
                            error = model.aggregateExplore.chartsError,
                            inset = inset,
                            showBadges = activeProviders.size > 1,
                            onRetry = { model.aggregateExplore.retryFailedCharts() },
                            onOpenAll = openCharts,
                            open = open,
                        )
                    }
                }
                if (categories.isNotEmpty()) {
                    items(categories, key = { "agg-category:${it.title}" }) { spec ->
                        AggregateExploreShelf(
                            model = model,
                            spec = spec,
                            inset = inset,
                            showBadges = spec.sources.size > 1 || activeProviders.size > 1,
                            openCategory = { openCategory(spec.title) },
                            open = open,
                        )
                    }
                }
            } else {
                item(key = "search scope") {
                    SearchScopePicker(sourceOrder, searchScope, Modifier.padding(horizontal = inset).padding(top = 16.dp)) {
                        model.catalogSearch.select(it)
                    }
                }
                searchResults(model, keyword, searchScope, SearchTab.All, width, wide, open) { tab ->
                    openResults(SearchResultRoute(keyword, tab, searchScope))
                }
            }
        }
    }
}

@Composable
private fun ExploreChartsShelf(
    charts: List<CatalogEntry>,
    loading: Boolean,
    error: Boolean,
    inset: Dp,
    showBadges: Boolean,
    onRetry: () -> Unit,
    onOpenAll: () -> Unit,
    open: (CatalogEntry) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CatalogSectionHeader(stringResource(R.string.nav_charts), Modifier.padding(start = inset), onOpenAll)
        if (charts.isEmpty()) {
            FeedStatus(loading, error, stringResource(R.string.nav_no_charts), onRetry)
        } else {
            LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                val chartKeys = stableLazyKeys(charts.take(20).map(CatalogEntry::searchKey))
                itemsIndexed(charts.take(20), key = { index, _ -> chartKeys[index] }) { _, entry ->
                    Box(Modifier.width(CatalogCoverSize)) {
                        CatalogCoverCard(entry, Modifier.fillMaxWidth(), open, reserveTitleSpace = true)
                        if (showBadges) {
                            CoverPlatformMarks(
                                providers = listOf(entry.provider),
                                modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SearchKindResults(model: CodaModel, route: SearchResultRoute, bottom: Dp, wide: Boolean,
    back: () -> Unit, open: (CatalogEntry) -> Unit,
) {
    val inset = catalogInset(wide)
    val scroll = rememberLazyListState()
    LaunchedEffect(route, model.subscriptionSessionVersion) {
        model.catalogSearch.search(route.keyword, route.tab.kind, source = route.source)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        LazyColumn(Modifier.imePadding(), state = scroll, contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
            item(key = "search-results-header") {
                Column(Modifier.fillMaxWidth().padding(horizontal = inset)) {
                    TextButton(onClick = back) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(20.dp))
                        Text("搜索：${route.keyword}", Modifier.padding(start = 8.dp), maxLines = 1)
                    }
                    PageTitle(route.tab.title)
                }
            }
            searchResults(model, route.keyword, route.source, route.tab, width, wide, open) {}
        }
    }
}

internal fun LazyListScope.searchResults(
    model: CodaModel, keyword: String, provider: MusicProvider?, tab: SearchTab, width: Dp, wide: Boolean,
    open: (CatalogEntry) -> Unit, select: (SearchTab) -> Unit,
) {
    val sections = if (tab == SearchTab.All) SearchTab.entries.drop(1) else listOf(tab)
    val results = sections.associateWith { model.catalogSearch.result(keyword, requireNotNull(it.kind), provider) }
    val inset = catalogInset(wide)
    results.forEach { (section, result) ->
        val tracks = result.data?.tracks.orEmpty()
        val entries = result.data?.entries.orEmpty()
        if (tracks.isNotEmpty() || entries.isNotEmpty()) {
            if (tab == SearchTab.All) {
                item(key = "heading:${section.name}") {
                    CatalogSectionHeader(section.title, Modifier.padding(start = inset, top = 16.dp)) { select(section) }
                }
                if (tracks.isNotEmpty()) item(key = "tracks:${section.name}") {
                    CatalogTrackShelf(tracks, model, wide, rowsPerColumn = 5, searchVersions = result.songVersions,
                        showDividers = false, aggregateSearch = provider == null, footer = if (result.data?.nextOffset != null) ({
                            SearchContinuation(model, keyword, provider, CatalogKind.Songs, result)
                        }) else null)
                }
                else item(key = "shelf:${section.name}") {
                    LazyRow(contentPadding = PaddingValues(horizontal = inset),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        val entryKeys = stableLazyKeys(entries.map(CatalogEntry::searchKey))
                        itemsIndexed(entries, key = { index, _ -> entryKeys[index] }) { _, entry ->
                            val cardWidth = if (entry.kind == CatalogKind.Artists) 128.dp else CatalogCoverSize
                            SearchCollectionCard(entry, Modifier.width(cardWidth), model.catalogSearch, result, provider == null, open)
                        }
                        if (result.data?.nextOffset != null) item(key = "search-next:${section.name}") {
                            SearchContinuation(model, keyword, provider, requireNotNull(section.kind), result)
                        }
                    }
                }
            } else {
                if (tracks.isNotEmpty()) catalogTrackList(tracks, model, width, wide, searchVersions = result.songVersions,
                    aggregateSearch = provider == null)
                else catalogGrid(entries, width, inset, open,
                    minimumCardWidth = if (section == SearchTab.Artists) 140.dp else CatalogCoverSize, card = { entry, modifier ->
                        if (entry.kind == CatalogKind.Artists) Box(modifier, contentAlignment = Alignment.TopCenter) {
                            SearchCollectionCard(entry, Modifier.width(128.dp), model.catalogSearch, result, provider == null, open)
                        } else SearchCollectionCard(entry, modifier, model.catalogSearch, result, provider == null, open)
                    })
                if (result.data?.nextOffset != null) item(key = "next:${section.name}") {
                    SearchContinuation(model, keyword, provider, requireNotNull(section.kind), result)
                }
            }
        }
    }
    val failures = results.filterValues { it.failed.isNotEmpty() }
    if (failures.isNotEmpty() && failures.values.any { it.data != null }) item(key = "search failures") {
        val labels = failures.values.flatMap { it.failed }.distinct().joinToString("、") { it.label }
        TextButton(
            onClick = { failures.keys.forEach { model.catalogSearch.more(keyword, requireNotNull(it.kind), retry = true, source = provider) } },
            modifier = Modifier.padding(horizontal = inset),
        ) { Text("$labels 搜索失败，重试") }
        PlatformRecovery(failures.values.flatMap { it.failed }.distinct(), Modifier.padding(horizontal = inset))
    }
    val songsLoading = results[SearchTab.Songs]?.loading == true
    if (songsLoading) item(key = "search-song-skeleton") {
        if (tab == SearchTab.All) CatalogSectionHeader("单曲", Modifier.padding(start = inset, top = 16.dp)) {
            select(SearchTab.Songs)
        }
        SearchSongSkeleton(width, wide, if (tab == SearchTab.All) 5 else 7)
    }
    val loading = results.any { (section, value) -> section != SearchTab.Songs && value.loading }
    val error = results.values.any { it.data == null && it.error != null }
    val empty = results.values.none { !it.data?.tracks.isNullOrEmpty() || !it.data?.entries.isNullOrEmpty() }
    if (loading || error || empty && !songsLoading) item {
        if (error && failures.values.none { it.data != null }) {
            PlatformRecovery(failures.values.flatMap { it.failed }.distinct(), Modifier.padding(horizontal = inset))
        }
        val pending = results.values.flatMap { it.awaitingLogin }.distinct()
        val message = when (pending.size) {
            0 -> stringResource(R.string.search_empty)
            1 -> stringResource(R.string.search_provider_sign_in, pending.single().label)
            else -> stringResource(R.string.search_sign_in)
        }
        FeedStatus(loading, error, message) { model.catalogSearch.search(keyword, tab.kind, source = provider) }
    }
}

@Composable
private fun SearchContinuation(model: CodaModel, query: String, provider: MusicProvider?, kind: CatalogKind, result: CatalogSearchResult) {
    if (result.error == null) LaunchedEffect(query, provider, kind, result.data?.nextOffset) {
        model.catalogSearch.more(query, kind, source = provider)
    }
    FeedStatus(result.loadingMore || result.error == null, result.error != null, "") {
        model.catalogSearch.more(query, kind, source = provider)
    }
}

@Composable
private fun AggregateExploreShelf(
    model: CodaModel,
    spec: ExploreCategorySpec,
    inset: Dp,
    showBadges: Boolean,
    openCategory: () -> Unit,
    open: (CatalogEntry) -> Unit,
) {
    val state = model.aggregateExplore.categoryState(spec)
    val tabVisible = LocalPhoneTabVisible.current
    LaunchedEffect(spec, tabVisible, model.subscriptionSessionVersion) {
        if (tabVisible) model.aggregateExplore.loadCategory(spec)
    }
    if (state.entries.isEmpty() && state.awaitingLogin.isNotEmpty() && !state.error && !state.loading) return
    val retry = { model.aggregateExplore.loadCategory(spec, force = true) }
    val more = { model.aggregateExplore.loadCategory(spec, more = true, force = state.error && state.entries.isEmpty()) }
    Column(Modifier.fillMaxWidth().padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CatalogSectionHeader(spec.title, Modifier.padding(start = inset), openCategory)
        if (state.entries.isEmpty() && state.error) {
            FeedStatus(false, true, "", retry)
        } else if (state.entries.isEmpty() && !state.loading) {
            Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { MutedText(stringResource(R.string.nav_no_playlists)) }
        } else {
            LazyRow(contentPadding = PaddingValues(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                val columns = if (state.entries.isEmpty()) 2 else (state.entries.size + 1) / 2
                val columnIds = List(columns) { column ->
                    state.entries.getOrNull(column * 2)?.searchKey() ?: "explore-placeholder:$column"
                }
                val columnKeys = stableLazyKeys(columnIds)
                items(columns, key = { column -> columnKeys[column] }) { column ->
                    Column(Modifier.width(CatalogCoverSize), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                        repeat(2) { row ->
                            val entry = state.entries.getOrNull(column * 2 + row)
                            if (entry != null) {
                                Box(Modifier.fillMaxWidth()) {
                                    CatalogCoverCard(model.catalogCard(entry), Modifier.fillMaxWidth(), open, reserveTitleSpace = true)
                                    if (showBadges) {
                                        CoverPlatformMarks(
                                            providers = listOf(entry.provider),
                                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                                        )
                                    }
                                }
                            } else if (state.entries.isEmpty()) {
                                Spacer(
                                    Modifier.fillMaxWidth().aspectRatio(1f)
                                        .clip(RoundedCornerShape(CatalogCoverRadius))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                )
                                Spacer(Modifier.height(28.dp))
                            }
                        }
                    }
                }
                if (state.entries.isNotEmpty() && (state.loading || state.error || state.hasMore)) item(key = "more") {
                    Box(Modifier.width(136.dp).height(CatalogCoverSize), contentAlignment = Alignment.Center) {
                        AggregateExploreFooter(state, more)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ExploreCategoryPage(
    model: CodaModel,
    category: String,
    bottom: Dp,
    wide: Boolean,
    back: () -> Unit,
    open: (CatalogEntry) -> Unit,
    platform: MusicProvider? = null,
    origin: String = "探索",
) {
    val embedded = category.substringBefore(':', "").let { prefix ->
        MusicProvider.decode(prefix)
    }
    val source = platform ?: embedded
    val rawCategory = if (platform == null && embedded != null) category.substringAfter(':') else category
    val spec = remember(rawCategory, source, model.aggregateExplore.activeProviders, model.aggregateExplore.scriptShelves, model.subscriptionSessionVersion) {
        model.aggregateExplore.categories().firstOrNull { it.title == rawCategory }?.let { found ->
            if (source == null) found else found.copy(sources = found.sources.filter { it.provider == source })
        }?.takeIf { it.sources.isNotEmpty() }
    }
    val tabVisible = LocalPhoneTabVisible.current
    if (spec != null) {
        val state = model.aggregateExplore.categoryState(spec)
        LaunchedEffect(spec, tabVisible, model.subscriptionSessionVersion) {
            if (tabVisible) model.aggregateExplore.loadCategory(spec)
        }
        Column(Modifier.fillMaxSize()) {
            CatalogBackBar(origin, spec.title, back)
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val width = maxWidth
                LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = bottom + 16.dp)) {
                    catalogGrid(state.entries, width, catalogInset(wide), open, card = { entry, modifier ->
                        CatalogCoverCard(model.catalogCard(entry), modifier, open)
                    })
                    item(key = "more") {
                        AggregateExploreFooter(state) { model.aggregateExplore.loadCategory(spec, more = true, force = state.error && state.entries.isEmpty()) }
                    }
                }
            }
        }
        return
    }
    val provider = source ?: model.musicAccounts.baseProvider
    val state = model.explorePlaylistContent(rawCategory, provider)
    LaunchedEffect(rawCategory, provider, tabVisible, model.subscriptionSessionVersion) {
        if (tabVisible) model.loadExplorePlaylists(rawCategory, provider = provider)
    }
    Column(Modifier.fillMaxSize()) {
        val title = when (rawCategory) {
            "新碟" -> "新碟上架"
            "热门歌手" -> "推荐歌手"
            else -> rawCategory.substringAfter('/')
        }
        CatalogBackBar(origin, title, back)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth
            LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = bottom + 16.dp)) {
                catalogGrid(state.entries, width, catalogInset(wide), open)
                item(key = "more") {
                    ExplorePageFooter(state) { model.loadExplorePlaylists(rawCategory, provider = provider, more = true) }
                }
            }
        }
    }
}

@Composable
private fun AggregateExploreFooter(state: AggregateExploreCategoryState, load: () -> Unit) {
    if (state.entries.isEmpty() && state.awaitingLogin.isNotEmpty() && !state.loading && !state.error) {
        MutedText("登录后查看歌单")
    } else if (state.loading || state.error || state.entries.isEmpty()) {
        FeedStatus(state.loading, state.error, if (state.entries.isEmpty()) stringResource(R.string.nav_no_playlists) else "", load)
    } else if (state.hasMore) {
        if (LocalPhoneTabVisible.current) LaunchedEffect(state.entries.size) { load() }
        Spacer(Modifier.height(1.dp))
    }
}

@Composable
private fun ExplorePageFooter(state: CatalogPageState, load: () -> Unit) {
    if (state.awaitingLogin) {
        MutedText(stringResource(R.string.nav_sign_explore))
    } else if (state.loading || state.error || state.entries.isEmpty()) {
        FeedStatus(state.loading, state.error, if (state.entries.isEmpty()) stringResource(R.string.nav_no_playlists) else "", load)
    } else if (state.next != null) {
        if (LocalPhoneTabVisible.current) LaunchedEffect(state.next) { load() }
        Spacer(Modifier.height(1.dp))
    }
}
