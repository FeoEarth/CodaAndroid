// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun TvHomePage(
    model: CodaModel,
    bottomPadding: Dp,
    onOpenPage: (PhonePage, MusicProvider?) -> Unit,
    onOpenCategory: (String, MusicProvider?) -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    onOpenSongs: (MusicProvider, String) -> Unit,
    onManageAccounts: () -> Unit,
    onOpenConnect: () -> Unit,
    onAmbientArtwork: (String?) -> Unit,
) {
    val accounts = model.musicAccounts
    val browsingProviders = accounts.browsingProviders
    val listState = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val tv = LocalTvEnvironment.current

    LaunchedEffect(browsingProviders, accounts.directory.order, model.subscriptionSessionVersion) {
        model.aggregateHome.loadAll()
        model.aggregateExplore.loadCharts()
    }

    val featuredSlots by remember(model, browsingProviders) {
        derivedStateOf {
            val homes = model.aggregateHome.homes
            buildAggregateFeaturedSlots(browsingProviders, homes) { provider ->
                val home = homes[provider]
                if (home?.accountId != null && home.generation == accounts.generation(provider) &&
                    home.accountId == accounts.requestContext(provider).accountID
                ) model.accountPlaylists(provider) else emptyList()
            }
        }
    }
    val sections by remember(model, browsingProviders) {
        derivedStateOf {
            val homes = model.aggregateHome.homes
            val featuredCoverKeys = featuredSlots
                .filterIsInstance<AggregateFeaturedSlot.Cover>()
                .mapTo(HashSet()) { it.entry.searchKey() }
            buildAggregateHomeSections(
                order = browsingProviders,
                homes = homes,
                featuredCoverKeys = featuredCoverKeys,
            )
        }
    }
    val charts = model.aggregateExplore.interleavedCharts
    val queue = model.listeningQueue

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize().tvListNavigation(listState),
        contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding + 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        if (browsingProviders.isEmpty()) {
            if (model.history.isNotEmpty()) {
                item(key = "tv-home-recents") {
                    TvRecentShelf(model, { onOpenPage(PhonePage.History, null) }, onAmbientArtwork)
                }
            }
            item(key = "tv-home-welcome") {
                TvWelcome(
                    onOpenConnect = onOpenConnect,
                    onManageAccounts = onManageAccounts,
                    onLocalMusic = { onOpenPage(PhonePage.Files, null) },
                    modifier = if (model.history.isEmpty()) Modifier.fillParentMaxHeight(.92f) else Modifier,
                )
            }
            return@LazyColumn
        }

        val heroSlots = when {
            featuredSlots.isNotEmpty() -> featuredSlots
            model.aggregateHome.isLoading -> List(4) { AggregateFeaturedSlot.Pending(browsingProviders.first(), it) }
            else -> emptyList()
        }
        if (heroSlots.isNotEmpty()) {
            item(key = "tv-home-hero") {
                TvFeaturedShelf(
                    slots = heroSlots,
                    model = model,
                    onOpenDaily = { onOpenPage(PhonePage.Daily, it) },
                    onOpenCollection = onOpenCollection,
                    onAmbientArtwork = onAmbientArtwork,
                )
            }
        }

        // Compact sign-in banner if platforms await authentication
        val awaitingLogin = browsingProviders.any { model.aggregateHome.homes[it]?.awaitingLogin == true }
        if (awaitingLogin && featuredSlots.isEmpty() && sections.isEmpty() && !model.aggregateHome.isLoading) {
            item(key = "tv-home-signin-banner") {
                TvInlineBanner(
                    title = stringResource(R.string.nav_sign_home),
                    actionLabel = stringResource(R.string.nav_sign_in),
                    onAction = onManageAccounts,
                    modifier = Modifier.padding(horizontal = TvShelfInset),
                )
            }
        }

        if (!awaitingLogin && heroSlots.isEmpty() && sections.isEmpty() && charts.isEmpty() &&
            !model.aggregateHome.isLoading && !model.aggregateExplore.chartsLoading
        ) {
            item(key = "tv-home-empty") {
                TvInlineBanner(
                    title = stringResource(R.string.nav_no_recs),
                    actionLabel = stringResource(R.string.nav_refresh),
                    onAction = {
                        model.aggregateHome.loadAll(force = true)
                        model.aggregateExplore.loadCharts(force = true)
                    },
                    modifier = Modifier.padding(horizontal = TvShelfInset),
                )
            }
        }

        items(sections, key = AggregateHomeSection::key) { section ->
            when (section) {
                is AggregateHomeSection.ListeningScenes -> {
                    val same = section.provider == queue.provider
                    SceneShelf(
                        provider = section.provider,
                        shelf = section.shelf,
                        inset = TvShelfInset,
                        pending = queue.pendingMode.takeIf { same },
                        active = queue.activeMode.takeIf { same },
                        playbackIssue = queue.sceneIssue.takeIf { same },
                        playing = { model.playing },
                        showService = true,
                        playbackCode = queue.sceneFailureCode.takeIf { same },
                        retry = { model.aggregateHome.retryScenes(section.provider) },
                        login = onManageAccounts,
                    ) { scene -> model.startListeningFeed(ListeningFeed.Scene(scene), section.provider) }
                }
                is AggregateHomeSection.SongShelf -> {
                    if (section.tracks.isNotEmpty() || section.loading) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = section.title,
                                provider = section.provider,
                                onClick = section.page?.let { target -> { onOpenPage(target, section.provider) } }
                                    ?: { onOpenSongs(section.provider, section.slot) },
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            if (section.tracks.isNotEmpty()) {
                                TvSongCardShelf(
                                    tracks = section.tracks,
                                    model = model,
                                    onFocused = { track -> onAmbientArtwork(track.artwork) },
                                )
                            } else {
                                Box(Modifier.padding(horizontal = TvShelfInset, vertical = 12.dp)) {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = colors.primary)
                                }
                            }
                        }
                    }
                }
                is AggregateHomeSection.PlaylistShelf -> {
                    if (section.entries.isNotEmpty() || section.loading) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = section.title,
                                provider = section.provider,
                                onClick = section.page?.let { target -> { onOpenPage(target, section.provider) } },
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            if (section.entries.isNotEmpty()) {
                                TvArtworkEntryShelf(
                                    entries = section.entries.map(model::catalogCard),
                                    showBadge = browsingProviders.size > 1,
                                    decodePixels = tv.coverFlowDecodePixels,
                                    onOpen = { clicked ->
                                        if (section.isSceneRadio) {
                                            val radio = clicked.qishuiRadio
                                            if (accounts.requestContext(section.provider).accountID == null) onManageAccounts()
                                            else if (radio != null) model.startListeningFeed(ListeningFeed.Radio(radio), section.provider)
                                            else onOpenCollection(clicked)
                                        } else {
                                            onOpenCollection(clicked)
                                        }
                                    },
                                    onFocused = { entry -> onAmbientArtwork(entry.artwork) },
                                )
                            } else {
                                Box(Modifier.padding(horizontal = TvShelfInset, vertical = 12.dp)) {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp, color = colors.primary)
                                }
                            }
                        }
                    }
                }
                is AggregateHomeSection.AlbumShelf -> {
                    if (section.entries.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = stringResource(R.string.nav_new_albums),
                                provider = section.provider,
                                onClick = { onOpenCategory("新碟", section.provider) },
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            TvArtworkEntryShelf(
                                entries = section.entries.map(model::catalogCard),
                                showBadge = browsingProviders.size > 1,
                                decodePixels = tv.coverFlowDecodePixels,
                                onOpen = onOpenCollection,
                                onFocused = { entry -> onAmbientArtwork(entry.artwork) },
                            )
                        }
                    }
                }
                is AggregateHomeSection.ArtistShelf -> {
                    if (section.entries.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = stringResource(R.string.nav_artist_recs),
                                provider = section.provider,
                                onClick = { onOpenCategory("热门歌手", section.provider) },
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(LocalTvShelfLayout.current.gap),
                                modifier = Modifier.tvBrowseShelf(),
                            ) {
                                val keys = stableLazyKeys(section.entries.map(CatalogEntry::searchKey))
                                itemsIndexed(section.entries, key = { index, _ -> keys[index] }) { _, entry ->
                                    TvArtworkCard(
                                        showBadge = false, decodePixels = 320,
                                        entry = entry,
                                        onClick = { onOpenCollection(entry) },
                                        onFocused = { onAmbientArtwork(entry.artwork) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (charts.isNotEmpty()) {
            item(key = "tv-home-charts") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TvShelfTitle(
                        title = stringResource(R.string.nav_charts),
                        onClick = { onOpenPage(PhonePage.Charts, null) },
                        modifier = Modifier.padding(horizontal = TvShelfInset),
                    )
                    TvArtworkEntryShelf(
                        entries = charts.take(18),
                        showBadge = browsingProviders.size > 1,
                        decodePixels = tv.coverFlowDecodePixels,
                        onOpen = onOpenCollection,
                        onFocused = { entry -> onAmbientArtwork(entry.artwork) },
                    )
                }
            }
        }
    }
}

@Composable
internal fun TvExplorePage(
    model: CodaModel,
    searchEditor: SearchEditor,
    searchKeywords: SearchSuggestions?,
    bottomPadding: Dp,
    connectOnlineCount: Int,
    requestSearchFocus: Boolean,
    consumeSearchFocus: () -> Unit,
    onSubmit: (String) -> Unit,
    onOpenResults: (SearchResultRoute) -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    onOpenCategory: (String) -> Unit,
    onOpenCharts: () -> Unit,
    onOpenConnect: () -> Unit,
    onManageAccounts: () -> Unit,
    onAmbientArtwork: (String?) -> Unit,
) {
    val activeProviders = model.aggregateExplore.activeProviders
    val searchScope = model.catalogSearch.provider
    val sourceOrder = model.musicAccounts.searchProviders
    val query = searchEditor.committed
    val keyword = query.trim()
    val tv = LocalTvEnvironment.current
    val searchRequester = remember { FocusRequester() }
    val scroll = rememberLazyListState()

    LaunchedEffect(activeProviders, keyword.isEmpty(), model.subscriptionSessionVersion) {
        if (keyword.isEmpty()) {
            model.aggregateExplore.loadCharts()
            model.aggregateExplore.loadShelves()
        }
    }
    LaunchedEffect(requestSearchFocus) {
        if (requestSearchFocus) {
            scroll.scrollToItem(0)
            runCatching { searchRequester.requestFocus() }
            consumeSearchFocus()
        }
    }

    val categories = remember(activeProviders, model.aggregateExplore.scriptShelves, model.subscriptionSessionVersion) {
        model.aggregateExplore.categories()
    }
    val charts = model.aggregateExplore.interleavedCharts

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = maxWidth
        LazyColumn(
            state = scroll,
            modifier = Modifier.fillMaxSize().tvListNavigation(scroll),
            contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding + 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "tv-explore-search") {
                TvSyncedSearchField(
                    editor = searchEditor,
                    hint = stringResource(R.string.nav_search_hint),
                    connectOnlineCount = connectOnlineCount,
                    focusRequester = searchRequester,
                    onSubmit = onSubmit,
                    onOpenConnect = onOpenConnect,
                    modifier = Modifier.padding(horizontal = TvShelfInset),
                )
            }

            if (sourceOrder.isEmpty()) {
                item(key = "tv-explore-no-sources") {
                    TvInlineBanner(
                        title = stringResource(R.string.nav_search_prompt),
                        actionLabel = stringResource(R.string.tv_connect_short),
                        onAction = onOpenConnect,
                        modifier = Modifier.padding(horizontal = TvShelfInset),
                    )
                }
                if (keyword.isNotEmpty() || activeProviders.isEmpty()) return@LazyColumn
            }

            if (searchKeywords != null) {
                item(key = "tv-explore-keywords") {
                    SearchKeywordChips(searchKeywords, TvShelfInset, width, onSubmit, onOpenCollection) { track ->
                        model.play(listOf(track), 0)
                    }
                }
            }

            if (keyword.isEmpty()) {
                val awaitingLogin = model.aggregateExplore.chartsAwaitingLogin() ||
                    model.aggregateExplore.shelvesAwaitingLogin ||
                    model.aggregateExplore.categoriesAwaitingLogin
                if (awaitingLogin) {
                    item(key = "tv-explore-login") {
                        TvInlineBanner(
                            title = stringResource(R.string.nav_sign_explore),
                            actionLabel = stringResource(R.string.nav_sign_in),
                            onAction = onManageAccounts,
                            modifier = Modifier.padding(horizontal = TvShelfInset),
                        )
                    }
                }

                if (charts.isNotEmpty() || model.aggregateExplore.chartsLoading) {
                    item(key = "tv-explore-charts") {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = stringResource(R.string.nav_charts),
                                onClick = onOpenCharts,
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            if (charts.isNotEmpty()) {
                                TvArtworkEntryShelf(
                                    entries = charts.take(20),
                                    showBadge = activeProviders.size > 1,
                                    decodePixels = tv.coverFlowDecodePixels,
                                    onOpen = onOpenCollection,
                                    onFocused = { entry -> onAmbientArtwork(entry.artwork) },
                                )
                            } else {
                                Box(Modifier.padding(horizontal = TvShelfInset, vertical = 16.dp)) {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }

                items(categories, key = { "tv-explore-cat:${it.title}" }) { spec ->
                    val state = model.aggregateExplore.categoryState(spec)
                    LaunchedEffect(spec.title, spec.sources) {
                        if (state.entries.isEmpty() && !state.loading && !state.error) {
                            model.aggregateExplore.loadCategory(spec)
                        }
                    }
                    if (state.entries.isNotEmpty() || state.loading) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            TvShelfTitle(
                                title = spec.title,
                                onClick = { onOpenCategory(spec.title) },
                                modifier = Modifier.padding(horizontal = TvShelfInset),
                            )
                            if (state.entries.isNotEmpty()) {
                                TvArtworkEntryShelf(
                                    entries = state.entries.take(20),
                                    showBadge = spec.sources.size > 1 || activeProviders.size > 1,
                                    decodePixels = tv.coverFlowDecodePixels,
                                    onOpen = onOpenCollection,
                                    onFocused = { entry -> onAmbientArtwork(entry.artwork) },
                                )
                            } else {
                                Box(Modifier.padding(horizontal = TvShelfInset, vertical = 12.dp)) {
                                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                }
                            }
                        }
                    }
                }
            } else {
                item(key = "tv-search-scope") {
                    SearchScopePicker(sourceOrder, searchScope, Modifier.padding(horizontal = TvShelfInset)) {
                        model.catalogSearch.select(it)
                    }
                }
                searchResults(model, keyword, searchScope, SearchTab.All, width, wide = true, open = onOpenCollection) { tab ->
                    onOpenResults(SearchResultRoute(keyword, tab, searchScope))
                }
            }
        }
    }
}

@Composable
internal fun TvLibraryPage(
    model: CodaModel,
    bottomPadding: Dp,
    coverFlowAvailable: Boolean,
    onOpenPage: (PhonePage, MusicProvider?) -> Unit,
    onOpenCollection: (CatalogEntry) -> Unit,
    onOpenCoverFlow: () -> Unit,
    onCreatePlaylist: (MusicProvider) -> Unit,
    onDeletePlaylist: (CatalogEntry) -> Unit,
    onAmbientArtwork: (String?) -> Unit,
) {
    val accounts = model.musicAccounts
    val providers = accounts.providers
    val tv = LocalTvEnvironment.current

    LoadScriptPlaylists(model, providers)
    LaunchedEffect(providers, accounts.directory.order, model.subscriptionSessionVersion) {
        if (accounts.hasLibrary) model.aggregateCollections.refresh()
    }

    val playlistsByProvider by remember(model, providers) {
        derivedStateOf { providers.associateWith { model.profilePlaylists(it) } }
    }
    val hasLiked = remember(playlistsByProvider) {
        playlistsByProvider.values.any { it.any(CatalogEntry::likedList) }
    }
    val hasCollections = remember(providers) {
        providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Collections) }
    }
    val hasCloud = remember(providers) {
        providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud) }
    }

    val scroll = rememberLazyListState()
    LazyColumn(
        state = scroll,
        modifier = Modifier.fillMaxSize().tvListNavigation(scroll),
        contentPadding = PaddingValues(top = 12.dp, bottom = bottomPadding + 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        item(key = "tv-library-shortcuts") {
            TvLibraryShortcuts(
                hasLiked, hasCollections, hasCloud, coverFlowAvailable,
                onPage = { onOpenPage(it, null) }, onOpenCoverFlow = onOpenCoverFlow,
            )
        }
        if (model.history.isNotEmpty()) {
            item(key = "tv-library-recents") {
                TvRecentShelf(model, { onOpenPage(PhonePage.History, null) }, onAmbientArtwork)
            }
        }

        for (provider in providers) {
            val playlists = playlistsByProvider[provider].orEmpty()
            val canCreate = MusicPlatformCapabilities.supports(provider, PlatformCapability.PlaylistCreation)
            val state = if (accounts.supportsTvPlaylists(provider)) model.subscriptionContent(CatalogKind.Playlists, provider) else null
            if (playlists.isEmpty() && !canCreate && state?.loading != true && state?.error == null) continue
            item(key = "tv-lib-platform:${provider.sourceId}") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = TvShelfInset),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvShelfTitle(title = provider.label, provider = provider, modifier = Modifier.weight(1f))
                        if (canCreate && playlists.isNotEmpty()) {
                            TvGlassIconButton(
                                Icons.Default.Add, stringResource(R.string.tv_new_playlist),
                                { onCreatePlaylist(provider) }, size = 36.dp, iconSize = 22.dp,
                                enabled = !model.cloudLibraryUpdating,
                            )
                        }
                    }
                    if (state?.error != null) {
                        TvInlineBanner(
                            state.error, stringResource(R.string.nav_retry),
                            { model.loadSubscriptions(CatalogKind.Playlists, provider, refresh = true) },
                            Modifier.padding(horizontal = TvShelfInset),
                        )
                    }
                    if (playlists.isEmpty() && state?.loading == true) {
                        CircularProgressIndicator(Modifier.padding(TvShelfInset).size(24.dp), strokeWidth = 2.dp)
                    } else if (playlists.isEmpty() && canCreate && state?.error == null) {
                        TvInlineBanner(
                            stringResource(R.string.nav_no_playlists), stringResource(R.string.tv_new_playlist),
                            { onCreatePlaylist(provider) }, Modifier.padding(horizontal = TvShelfInset),
                            enabled = !model.cloudLibraryUpdating,
                        )
                    } else if (playlists.isNotEmpty()) LazyRow(
                        contentPadding = PaddingValues(horizontal = TvShelfInset, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(LocalTvShelfLayout.current.gap),
                        modifier = Modifier.tvBrowseShelf(),
                    ) {
                        val keys = stableLazyKeys(playlists.map(CatalogEntry::searchKey))
                        itemsIndexed(playlists, key = { index, _ -> keys[index] }) { _, entry ->
                            val menu = rememberCodaMenuState()
                            Box(Modifier.codaPlacement(this)) {
                                TvArtworkCard(
                                    entry = model.catalogCard(entry),
                                    showBadge = false,
                                    decodePixels = tv.coverFlowDecodePixels,
                                    onClick = { onOpenCollection(entry) },
                                    onFocused = { onAmbientArtwork(entry.artwork) },
                                    onMenuAction = { menu.open() },
                                )
                                TvPlaylistMenu(model, entry, menu, onDeletePlaylist)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvSyncedSearchField(
    editor: SearchEditor,
    hint: String,
    connectOnlineCount: Int,
    focusRequester: FocusRequester,
    onSubmit: (String) -> Unit,
    onOpenConnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val bridge = LocalTvRemoteInputBridge.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun submitQuery(keyword: String) {
        keyboard?.hide()
        onSubmit(keyword)
    }
    val inputId = "tv-explore-search"
    val submit = stringResource(R.string.media_search)
    val shape = ContinuousGlassShape(14.dp)
    var fieldFocused by remember { mutableStateOf(false) }

    LaunchedEffect(editor.value.text, fieldFocused) {
        if (fieldFocused) {
            bridge?.updateValue(inputId, editor.value.text)
        }
    }
    DisposableEffect(bridge) {
        onDispose { bridge?.blur(inputId) }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(shape)
            .background(if (dark) Color.White.copy(alpha = 0.09f) else Color.Black.copy(alpha = 0.055f))
            .then(
                if (fieldFocused) {
                    Modifier.border(2.dp, if (dark) Color.White.copy(alpha = 0.85f) else colors.primary, shape)
                } else Modifier,
            )
            .padding(start = 18.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Default.Search, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (editor.value.text.isEmpty()) {
                Text(hint, fontSize = 16.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = editor.value,
                onValueChange = { editor.edit(it) },
                singleLine = true,
                textStyle = TextStyle(color = colors.onSurface, fontSize = 16.sp, fontWeight = FontWeight.Medium),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { editor.submit()?.let(::submitQuery) }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .tvFieldNavigation(value = editor.value)
                    .onFocusChanged { state ->
                        fieldFocused = state.isFocused
                        if (state.isFocused) {
                            bridge?.focus(
                                TvInputTarget(
                                    id = inputId,
                                    label = hint,
                                    value = editor.value.text,
                                    submitLabel = submit,
                                    isSecret = false,
                                    onValue = { editor.replace(it) },
                                    onSubmit = {
                                        editor.replace(it)
                                        submitQuery(it)
                                    },
                                ),
                            )
                        } else {
                            bridge?.blur(inputId)
                        }
                    }
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key.nativeKeyCode == AndroidKeyEvent.KEYCODE_ENTER ||
                                event.key.nativeKeyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER)
                        ) {
                            editor.submit()?.let(::submitQuery)
                            true
                        } else false
                    },
            )
        }
        if (editor.value.text.isNotEmpty()) {
            TvGlassIconButton(
                icon = Icons.Default.Close,
                label = stringResource(R.string.nav_clear_search),
                onClick = { editor.replace(""); focusRequester.requestFocus() },
                size = 36.dp,
                iconSize = 18.dp,
            )
        }
        TvGlassIconButton(
            icon = TvIcons.Wifi,
            label = stringResource(R.string.tv_connect_phone_input),
            size = 36.dp, iconSize = 19.dp, onClick = onOpenConnect,
            tint = if (connectOnlineCount > 0) Color(0xFF30B968) else colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun TvInlineBanner(
    title: String,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(ContinuousGlassShape(18.dp))
            .background(colors.onSurface.copy(alpha = if (dark) 0.07f else 0.045f))
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            fontSize = 15.sp,
            color = colors.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        TvGlassPillButton(onClick = onAction, prominent = true, enabled = enabled) {
            Text(actionLabel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun TvPlaylistMenu(model: CodaModel, entry: CatalogEntry, menu: CodaMenuState, onDelete: (CatalogEntry) -> Unit) {
    val canDelete = model.canEditPlaylist(entry)
    val canUnsubscribe = model.canSubscribePlaylist(entry) && model.isPlaylistSubscribed(entry)
    CodaMenu(menu, "歌单操作", width = 212.dp) {
        CodaMenuItem(stringResource(R.string.media_play), icon = PlayerIcons.Play) {
            menu.dismiss()
            model.playLibraryPlaylist(entry)
        }
        if (canDelete || canUnsubscribe) CodaMenuDivider()
        if (canDelete) {
            CodaMenuItem(
                "删除歌单",
                icon = Icons.Default.Delete,
                destructive = true,
                enabled = !model.cloudLibraryUpdating,
            ) {
                menu.dismiss()
                onDelete(entry)
            }
        } else if (canUnsubscribe) {
            CodaMenuItem("取消收藏", icon = PlayerIcons.Star, enabled = !model.cloudLibraryUpdating) {
                menu.dismiss()
                if (model.isPlaylistSubscribed(entry)) model.togglePlaylistSubscription(entry)
            }
        }
    }
}
