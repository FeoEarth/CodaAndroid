// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.5 LibraryView.swift, AggregateLibrarySections.swift, and CollectionsView.swift.
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun LibraryProfile(
    model: CodaModel,
    bottom: Dp,
    onPage: (PhonePage, MusicProvider?) -> Unit,
    onCollection: (CatalogEntry) -> Unit,
    onAccount: () -> Unit,
    onManageAccounts: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    wide: Boolean = false,
) {
    val localRoot = !wide && model.musicAccounts.directory.localLibraryOnly
    val pages = rememberSaveableStateHolder()
    pages.SaveableStateProvider(if (localRoot) "local" else "platforms") {
        if (localRoot) {
            val downloads = { onPage(PhonePage.Downloads, null) }
            LocalMusicScreen(model, bottom, showBack = false, back = {}, downloads = downloads) { openSources ->
                LocalLibraryHeader(
                    directory = model.musicAccounts.directory, openSources = openSources, onSettings = onSettings,
                    onManageAccounts = onManageAccounts, onDownloads = downloads,
                    onRecents = { onPage(PhonePage.History, null) },
                ) { side ->
                    ProfileMore(model, false, false, onPage, onManageAccounts, side, localRoot = true)
                }
            }
        } else {
            PlatformLibraryProfile(model, bottom, onPage, onCollection, onAccount, onManageAccounts, onSettings, wide)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PlatformLibraryProfile(
    model: CodaModel,
    bottom: Dp,
    onPage: (PhonePage, MusicProvider?) -> Unit,
    onCollection: (CatalogEntry) -> Unit,
    onAccount: () -> Unit,
    onManageAccounts: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    wide: Boolean,
) {
    val accounts = model.musicAccounts
    val providers = accounts.providers
    val hasLibrary = accounts.hasLibrary
    val tabVisible = LocalPhoneTabVisible.current
    LoadScriptPlaylists(model, providers)

    LaunchedEffect(tabVisible, providers, accounts.directory.order, model.subscriptionSessionVersion) {
        if (tabVisible && hasLibrary) {
            model.aggregateCollections.refresh()
        }
    }

    val preferences = rememberPlaylistPreferences()
    val playlists = rememberLibraryPlaylists(model, providers, preferences.order)
    val merged = preferences.layout == LibraryPlaylistLayout.Merged
    val sessions = providers.map(accounts::requestContext)
    val creators = sessions.filter { it.accountID != null &&
        MusicPlatformCapabilities.supports(it.provider, PlatformCapability.PlaylistCreation) }.map { it.provider }
    val writable = !model.cloudLibraryUpdating && !accounts.busy
    var creating by remember(sessions) { mutableStateOf<MusicRequestContext?>(null) }
    var sorting by remember(sessions) { mutableStateOf<List<LibraryPlaylist>?>(null) }
    if (tabVisible) {
        creating?.takeIf { it.provider in creators && it == accounts.requestContext(it.provider) }?.let { target ->
            key(target) { CreateCloudPlaylistDialog(model, target.provider) { creating = null } }
        }
        sorting?.let { initial ->
            LibraryPlaylistOrderWindow(initial, { sorting = null }) { keys, reset ->
                preferences.save(keys, reset)
                sorting = null
            }
        }
    }

    val scroll = rememberLazyListState()
    val compactTitle by remember { derivedStateOf { scroll.firstVisibleItemIndex > 0 } }
    val inset = catalogInset(wide)
    var refreshing by remember { mutableStateOf(false) }
    val combinedFailures = providers.filter {
        PluginHub.isScript(it) && model.subscriptionContent(CatalogKind.Playlists, it).error != null
    }.takeIf { merged || it.size > 1 }.orEmpty()
    val busy = model.aggregateCollections.isLoading || providers.any { model.profilePlaylistStatus(it) == "正在载入我的歌单" }
    LaunchedEffect(refreshing, busy) {
        if (refreshing && !busy) refreshing = false
    }
    val refreshLibrary = {
        if (!refreshing) {
            refreshing = true
            providers.forEach { provider ->
                model.refreshProviderAccount(provider)
            }
            model.aggregateCollections.refresh(force = true)
            if (providers.isEmpty()) refreshing = false
        }
    }

    Box(Modifier.fillMaxSize()) {
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = refreshLibrary, modifier = Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val width = maxWidth
                LazyColumn(
                    state = scroll,
                    contentPadding = PaddingValues(top = if (wide) 8.dp else 0.dp, bottom = bottom + 16.dp),
                    verticalArrangement = Arrangement.spacedBy(if (merged && providers.isNotEmpty()) 10.dp else if (wide) 22.dp else 18.dp),
                ) {
                    if (!wide) item(key = "profile title") {
                        Box(Modifier.padding(horizontal = inset)) {
                            PageTitle(PhoneTab.Library.title) { SettingsGear(onSettings) }
                        }
                    }
                    item(key = "profile header") {
                        LibraryAccountHeader(
                            model = model,
                            inset = inset,
                            onLogin = onAccount, wide = wide,
                            onLocal = { onPage(PhonePage.Files, null) },
                            onCloud = { if (accounts.hasCloud) onPage(PhonePage.Cloud, null) },
                            onRecents = { onPage(PhonePage.History, null) },
                            onDownloads = { onPage(PhonePage.Downloads, null) },
                        ) { side ->
                            ProfileMore(model, hasLibrary, wide, onPage, onManageAccounts, side)
                        }
                    }
                    if (providers.isEmpty()) {
                        item(key = "empty-library") {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = inset, vertical = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (wide) CodaAction(prominent = true, onClick = { onPage(PhonePage.Files, null) }) { Text(stringResource(R.string.nav_manage_local)) }
                                PlatformPrompt(accounts, PlatformArea.Library, onManageAccounts, wide)
                            }
                        }
                    } else {
                        item(key = "playlist-controls") {
                            Box(Modifier.padding(horizontal = inset)) {
                                LibraryPlaylistControls(preferences, playlists.size, creators, writable,
                                    reorder = { sorting = playlists }, create = { creating = accounts.requestContext(it) })
                            }
                        }
                        if (combinedFailures.isNotEmpty()) item(key = "playlist-failures") {
                            LibraryStatusLine("${combinedFailures.joinToString("、") { it.label }}歌单加载失败", inset) {
                                combinedFailures.forEach { model.refreshProviderAccount(it) }
                            }
                            PlatformRecovery(combinedFailures.toList(), Modifier.padding(horizontal = inset), PlatformArea.Library)
                        }
                        if (merged) {
                            if (playlists.isEmpty() && (busy || combinedFailures.isEmpty())) item(key = "playlist-empty") {
                                Box(Modifier.fillMaxWidth().heightIn(min = 120.dp), contentAlignment = Alignment.Center) {
                                    if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                    else MutedText("暂无歌单")
                                }
                            }
                            libraryPlaylistGrid(playlists, width, inset, model, onCollection)
                        } else for (provider in providers) {
                            item(key = "platform-playlists:${provider.name}") {
                                AggregatePlatformPlaylistShelf(
                                    provider = provider,
                                    model = model,
                                    playlists = playlists.filter { it.entry.provider == provider },
                                    inset = inset,
                                    status = model.profilePlaylistStatus(provider),
                                    canCreate = provider in creators && writable,
                                    onCreate = { creating = accounts.requestContext(provider) },
                                    onOpenAll = { onPage(PhonePage.CreatedPlaylists, provider) },
                                    onRetry = if (provider in combinedFailures) null else ({
                                        model.refreshProviderAccount(provider)
                                    }),
                                    onCollection = onCollection,
                                )
                            }
                        }
                        val savedAlbums = model.aggregateCollections.albums
                        if (savedAlbums.isNotEmpty() || model.aggregateCollections.isLoading) {
                            item(key = "aggregate-saved-albums") {
                                AggregateCollectedShelf(
                                    title = "收藏的专辑",
                                    items = savedAlbums.take(24),
                                    totalCount = savedAlbums.size,
                                    inset = inset,
                                    loading = model.aggregateCollections.isLoading && savedAlbums.isEmpty(),
                                    empty = "还没有收藏专辑",
                                    onOpenAll = { onPage(PhonePage.Collections, null) },
                                    onCollection = onCollection,
                                )
                            }
                        }
                        val savedArtists = model.aggregateCollections.artists
                        if (savedArtists.isNotEmpty()) {
                            item(key = "aggregate-followed-artists") {
                                AggregateCollectedShelf(
                                    title = "收藏的歌手",
                                    items = savedArtists.take(24),
                                    totalCount = savedArtists.size,
                                    inset = inset,
                                    loading = false,
                                    empty = "还没有收藏歌手",
                                    onOpenAll = { onPage(PhonePage.Collections, null) },
                                    onCollection = onCollection,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (!wide) AnimatedVisibility(compactTitle, enter = fadeIn(CodaMotion.fade()), exit = fadeOut(CodaMotion.fade())) {
            Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
                Text(PhoneTab.Library.title, Modifier.semantics { heading() }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                SettingsGear(onSettings, Modifier.align(Alignment.CenterEnd).padding(end = 8.dp))
            }
        }
    }
}

@Composable
private fun AggregatePlatformPlaylistShelf(
    provider: MusicProvider,
    model: CodaModel,
    playlists: List<LibraryPlaylist>,
    inset: Dp,
    status: String?,
    canCreate: Boolean,
    onCreate: () -> Unit,
    onOpenAll: () -> Unit,
    onRetry: (() -> Unit)?,
    onCollection: (CatalogEntry) -> Unit,
) {
    val failed = status?.contains("失败") == true
    val loading = !failed && playlists.isEmpty() && status?.startsWith("正在") == true
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LibrarySectionTitle(
            inset = inset,
            mark = provider,
            title = provider.label,
            count = playlists.size.takeUnless { it == 0 && (loading || failed) },
            countDescription = "${playlists.size} 个歌单",
            onOpen = onOpenAll,
            trailing = if (canCreate) {
                {
                    IconButton(onClick = onCreate, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Add, "在${provider.label}新建歌单", Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            } else null,
        )
        when {
            playlists.isNotEmpty() -> LazyRow(
                contentPadding = PaddingValues(horizontal = inset),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                items(playlists, key = { it.key }) { item ->
                    LibraryPlaylistCard(item, model, Modifier.width(CatalogCoverSize), onCollection)
                }
            }
            loading -> Box(Modifier.fillMaxWidth().heightIn(min = 120.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            }
            !failed -> Box(Modifier.fillMaxWidth().heightIn(min = 120.dp), contentAlignment = Alignment.Center) {
                MutedText(status ?: "暂无歌单")
            }
        }
        if (failed && onRetry != null) LibraryStatusLine(status ?: "歌单加载失败", inset, onRetry)
    }
}

@Composable
private fun AggregateCollectedShelf(
    title: String,
    items: List<CollectedItem>,
    totalCount: Int,
    inset: Dp,
    loading: Boolean,
    empty: String,
    onOpenAll: () -> Unit,
    onCollection: (CatalogEntry) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        LibrarySectionTitle(
            inset = inset,
            mark = null,
            title = title,
            count = totalCount.takeUnless { it == 0 && loading },
            countDescription = "$totalCount 张",
            onOpen = onOpenAll,
        )
        when {
            items.isNotEmpty() -> LazyRow(
                contentPadding = PaddingValues(horizontal = inset),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                val collectedKeys = stableLazyKeys(items.map(CollectedItem::id))
                itemsIndexed(items, key = { index, _ -> collectedKeys[index] }) { _, item ->
                    val entry = item.shown
                    val itemWidth = if (entry.kind == CatalogKind.Artists) 80.dp else CatalogCoverSize
                    Box(Modifier.width(itemWidth)) {
                        CatalogCoverCard(
                            entry = entry,
                            modifier = Modifier.fillMaxWidth(),
                            open = onCollection,
                            subtitle = profileCoverSubtitle(entry),
                            reserveTitleSpace = false,
                        )
                        if (entry.kind == CatalogKind.Albums && item.providers.isNotEmpty()) {
                            CoverPlatformMarks(
                                providers = item.providers,
                                modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                            )
                        }
                    }
                }
            }
            loading -> FeedStatus(true, false, "") {}
            else -> Box(Modifier.padding(horizontal = inset)) { MutedText(empty) }
        }
    }
}

@Composable
private fun ProfileMore(
    model: CodaModel,
    hasLibrary: Boolean,
    wide: Boolean,
    onPage: (PhonePage, MusicProvider?) -> Unit,
    onManageAccounts: () -> Unit,
    side: Dp,
    localRoot: Boolean = false,
) {
    val accounts = model.musicAccounts
    val hasPlayRanking = accounts.providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.PlayRanking) }
    val menu = rememberCodaMenuState()
    Box {
        if (localRoot) LocalLibraryShortcut(PlayerIcons.More, stringResource(R.string.nav_more), side) { menu.open() }
        else LibraryShortcut(PlayerIcons.More, stringResource(R.string.nav_more_actions), side) { menu.open() }
        CodaMenu(menu, stringResource(R.string.nav_more_actions), anchorVisible = LocalPhoneTabVisible.current, width = 220.dp) {
            if (hasLibrary) {
                CodaMenuItem(stringResource(R.string.nav_all_saved), icon = PlayerIcons.Star) {
                    menu.dismiss()
                    onPage(PhonePage.Collections, null)
                }
            }
            if (!wide) CodaMenuItem(stringResource(R.string.lr_title), icon = PlayerIcons.AutoMix) {
                menu.dismiss()
                onPage(PhonePage.Report, null)
            }
            if (!wide && hasPlayRanking) {
                CodaMenuItem(stringResource(R.string.nav_play_rank), icon = PlayerIcons.PlayRanking) {
                    menu.dismiss()
                    onPage(PhonePage.ListeningRank, null)
                }
            }
            CodaMenuItem(stringResource(R.string.media_favorites), icon = PlayerIcons.Star) {
                menu.dismiss()
                onPage(PhonePage.Favorites, null)
            }
            if (!localRoot) {
                CodaMenuItem(stringResource(R.string.nav_local_music), icon = PlayerIcons.Folder) {
                    menu.dismiss()
                    onPage(PhonePage.Files, null)
                }
                CodaMenuDivider()
                CodaMenuItem(stringResource(R.string.nav_accounts), icon = Icons.Default.AccountCircle) {
                    menu.dismiss()
                    onManageAccounts()
                }
            }
        }
    }
}

@Composable
internal fun LibrarySectionPage(
    model: CodaModel,
    page: PhonePage,
    kind: CatalogKind?,
    platform: MusicProvider?,
    bottom: Dp,
    wide: Boolean,
    back: () -> Unit,
    onCollection: (CatalogEntry) -> Unit,
) {
    val targets = model.musicAccounts.providers.filter { platform == null || it == platform }
    if (kind == null) LoadScriptPlaylists(model, targets)
    val ordered = if (kind == null) rememberLibraryPlaylists(model, targets, rememberPlaylistPreferences().order) else emptyList()
    val entries = when (kind) {
        CatalogKind.Albums -> model.aggregateCollections.albums.map(CollectedItem::shown)
        CatalogKind.Artists -> model.aggregateCollections.artists.map(CollectedItem::shown)
        else -> ordered.map { it.entry }
    }
    val supportsFlow = wide && (page == PhonePage.SavedAlbums || page == PhonePage.CreatedPlaylists || page == PhonePage.SavedPlaylists) && entries.isNotEmpty()
    var showsFlow by rememberSaveable(page) { mutableStateOf(false) }
    val focusStore = LocalCoverFlowFocusStore.current
    val focusKey = "section:aggregate:${page.name}"
    val focusedId = if (page == PhonePage.SavedAlbums) focusStore.focusedAlbumId else focusStore.getByKey(focusKey)
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { CatalogBackBar(stringResource(R.string.nav_library), page.titleFor(platform ?: model.musicAccounts.baseProvider), back) }
            if (supportsFlow) {
                TextButton(
                    onClick = { showsFlow = !showsFlow },
                    modifier = Modifier.padding(end = 12.dp),
                ) {
                    Text(if (showsFlow) "网格" else "封面流")
                }
            }
        }
        if (supportsFlow && showsFlow) {
            val playback = rememberCoverFlowPlayback(model)
            val items = remember(entries, kind) {
                if (kind == CatalogKind.Albums) CoverFlowItemBuilders.albums(entries)
                else CoverFlowItemBuilders.playlists(entries)
            }
            CoverFlowView(
                items = items,
                initialId = focusedId,
                playback = playback,
                isPlaying = model.playbackRequested,
                onFocus = { id ->
                    if (page == PhonePage.SavedAlbums) focusStore.focusedAlbumId = id
                    else focusStore.setByKey(focusKey, id)
                },
                onPlay = { playback.toggleOrPlay(it.target) },
                onOpen = { item ->
                    when (val target = item.target) {
                        is CoverFlowTarget.Album -> onCollection(target.entry)
                        is CoverFlowTarget.Playlist -> onCollection(target.entry)
                        is CoverFlowTarget.TrackItem -> Unit
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = catalogInset(wide))
                    .padding(top = 8.dp, bottom = bottom + 16.dp)
                    .clip(ContinuousGlassShape(24.dp)),
            )
        } else {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val width = maxWidth
                LazyColumn(contentPadding = PaddingValues(top = 16.dp, bottom = bottom + 16.dp)) {
                    if (entries.isEmpty()) item {
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = 300.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (kind != null) {
                                FeedStatus(model.aggregateCollections.isLoading, model.aggregateCollections.failures.isNotEmpty(), "暂无内容") {
                                    model.aggregateCollections.refresh(force = true)
                                }
                            } else {
                                val states = targets.map(model::profilePlaylistStatus)
                                FeedStatus(states.any { it?.startsWith("正在") == true },
                                    states.any { it?.contains("失败") == true }, "暂无歌单") {
                                    targets.forEach {
                                        model.refreshProviderAccount(it)
                                    }
                                }
                            }
                        }
                    }
                    if (kind == null) libraryPlaylistGrid(ordered, width, catalogInset(wide), model, onCollection)
                    else catalogGrid(
                        entries,
                        width,
                        catalogInset(wide),
                        onCollection,
                        artistSize = if (wide) 100.dp else 80.dp,

                        subtitle = ::profileCoverSubtitle,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryCollections(
    model: CodaModel,
    bottom: Dp,
    wide: Boolean,
    showBack: Boolean,
    back: () -> Unit,
    open: (CatalogEntry) -> Unit,
    onManageAccounts: () -> Unit,
) {
    val visible = LocalPhoneTabVisible.current
    val providers = model.musicAccounts.providers.filter {
        MusicPlatformCapabilities.supports(it, PlatformCapability.Collections)
    }
    val hasLibrary = providers.isNotEmpty()
    val kinds = listOf(CatalogKind.Albums, CatalogKind.Artists)
    var kind by rememberSaveable { mutableStateOf(CatalogKind.Albums) }
    var selectedPlatform by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    if (selectedPlatform != null && selectedPlatform !in providers) selectedPlatform = null

    var showsFlow by rememberSaveable { mutableStateOf(false) }
    val focusStore = LocalCoverFlowFocusStore.current
    val wallScroll = rememberLazyListState()

    LaunchedEffect(visible, providers, model.musicAccounts.directory.order, model.subscriptionSessionVersion) {
        if (visible && hasLibrary) model.aggregateCollections.refresh()
    }

    val filteredAlbums = remember(model.aggregateCollections.albums, selectedPlatform) {
        model.aggregateCollections.albumsFor(selectedPlatform)
    }
    val filteredArtists = remember(model.aggregateCollections.artists, selectedPlatform) {
        model.aggregateCollections.artistsFor(selectedPlatform)
    }
    val activeItems = if (kind == CatalogKind.Albums) filteredAlbums else filteredArtists
    var search by rememberSaveable { mutableStateOf("") }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val displayEntries = remember(activeItems, selectedPlatform, search, wide) {
        val query = search.trim()
        activeItems.map { it.displayFor(selectedPlatform) }.filter {
            wide || query.isEmpty() || it.title.contains(query, true) || it.subtitle.contains(query, true)
        }
    }
    val canShowFlow = wide && kind == CatalogKind.Albums && filteredAlbums.isNotEmpty()
    val albumFlowItems = remember(filteredAlbums, selectedPlatform) {
        CoverFlowItemBuilders.collectedAlbums(filteredAlbums, selectedPlatform)
    }

    LaunchedEffect(showsFlow, wide, kind, albumFlowItems) {
        if ((!showsFlow || !wide) && kind == CatalogKind.Albums && albumFlowItems.isNotEmpty()) {
            val focused = focusStore.focusedAlbumId ?: return@LaunchedEffect
            val idx = albumFlowItems.indexOfFirst { it.id == focused }
            if (idx >= 0) {
                val columns = if (wide) 4 else 2
                val targetRow = 1 + idx / columns
                wallScroll.scrollToItem(targetRow)
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (showBack) CatalogBackBar(stringResource(R.string.nav_library), PhonePage.Collections.title, back)
        if (!hasLibrary) {
            CenterMessage {
                Text("启用支持收藏的音乐平台后查看我的收藏")
                TextButton(onClick = onManageAccounts) { Text(stringResource(R.string.nav_accounts)) }
            }
        } else if (canShowFlow && showsFlow) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = catalogInset(wide), vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CodaSegmentedControl(kinds.map { it.label }, kinds.indexOf(kind), "收藏类型",
                    Modifier.widthIn(max = 240.dp).weight(1f, fill = false)) { kind = kinds[it] }
                CodaAction(onClick = { showsFlow = false }) { Text("专辑墙") }
            }
            if (providers.size > 1) {
                CollectionPlatformFilterRow(providers, selectedPlatform, catalogInset(wide)) {
                    selectedPlatform = it
                }
            }
            val playback = rememberCoverFlowPlayback(model)
            CoverFlowView(
                items = albumFlowItems,
                initialId = focusStore.focusedAlbumId,
                playback = playback,
                isPlaying = model.playbackRequested,
                onFocus = { focusStore.focusedAlbumId = it },
                onPlay = { playback.toggleOrPlay(it.target) },
                onOpen = { item ->
                    if (item.target is CoverFlowTarget.Album) open(item.target.entry)
                },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = catalogInset(wide))
                    .padding(bottom = bottom + 16.dp)
                    .clip(ContinuousGlassShape(24.dp)),
            )
        } else BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val width = maxWidth
            LazyColumn(Modifier.imePadding(), state = wallScroll, contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
                item(key = "collections header") {
                    if (!wide) SearchField(search, { search = it }, "搜索收藏的专辑或歌手", { focus.clearFocus() },
                        Modifier.padding(horizontal = catalogInset(false)), capsule = true, cancellable = true)
                    val cover = Track(
                        "saved-collections",
                        PhonePage.Collections.title,
                        "我的音乐",
                        artwork = filteredAlbums.firstOrNull()?.shown?.artwork,
                    )
                    CoverDetailHero(
                        cover,
                        if (!wide && search.isNotBlank()) "找到 ${displayEntries.size} 项"
                        else "${filteredAlbums.size} 张专辑 · ${filteredArtists.size} 位歌手",
                        width,
                        wide,
                        circularArtwork = false,
                        showsAvatar = false,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CodaSegmentedControl(kinds.map { it.label }, kinds.indexOf(kind), "收藏类型",
                                Modifier.widthIn(max = 240.dp).weight(1f, fill = false)) { kind = kinds[it] }
                            if (canShowFlow) {
                                CodaAction(onClick = { showsFlow = true }) { Text("封面流") }
                            }
                        }
                    }
                }
                if (providers.size > 1) {
                    item(key = "collections platform filter") {
                        CollectionPlatformFilterRow(providers, selectedPlatform, catalogInset(wide)) {
                            selectedPlatform = it
                        }
                    }
                }
                val failures = model.aggregateCollections.failures.filter { selectedPlatform == null || it.first == selectedPlatform }
                if (failures.isNotEmpty()) {
                    item(key = "collections failures") {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = catalogInset(wide), vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "${failures.joinToString("、") { it.first.label }}收藏加载失败",
                                Modifier.weight(1f),
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(onClick = { model.aggregateCollections.refresh(force = true) }) {
                                Text("重试")
                            }
                        }
                    }
                }
                if (failures.isEmpty() && (model.aggregateCollections.isLoading || displayEntries.isEmpty())) {
                    item(key = "collection status") {
                        Box(
                            Modifier.fillMaxWidth().heightIn(min = if (displayEntries.isEmpty()) 200.dp else 0.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            FeedStatus(
                                model.aggregateCollections.isLoading && displayEntries.isEmpty(),
                                false,
                                if (displayEntries.isNotEmpty()) ""
                                else if (!wide && search.isNotBlank()) "没有匹配的收藏"
                                else if (kind == CatalogKind.Albums) "还没有收藏专辑"
                                else "还没有关注歌手",
                            ) {
                                model.aggregateCollections.refresh(force = true)
                            }
                        }
                    }
                }
                catalogGrid(
                    displayEntries,
                    width,
                    catalogInset(wide),
                    open,
                    artistSize = if (wide) 100.dp else 80.dp,
                    subtitle = ::profileCoverSubtitle,
                )
            }
        }
    }
}

@Composable
internal fun CollectionPlatformFilterRow(
    providers: List<MusicProvider>,
    selected: MusicProvider?,
    inset: Dp,
    allTitle: String? = "全部",
    allSelected: Boolean = selected == null,
    leading: (@Composable () -> Unit)? = null,
    onSelect: (MusicProvider?) -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth().padding(bottom = 12.dp),
        contentPadding = PaddingValues(horizontal = inset),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (leading != null) item(key = "leading") { leading() }
        if (allTitle != null) item(key = "all") {
            CodaFilter(
                selected = allSelected,
                onClick = { onSelect(null) },
                label = { Text(allTitle) },
            )
        }
        items(providers, key = { "provider/" + it.sourceId }) { provider ->
            CodaFilter(
                selected = selected == provider,
                onClick = { onSelect(provider) },
                leadingIcon = {
                    Icon(PlatformMarks[provider], null, Modifier.size(16.dp))
                },
                label = { Text(provider.label) },
            )
        }
    }
}

@Composable
private fun LibrarySectionTitle(
    inset: Dp,
    mark: MusicProvider?,
    title: String,
    count: Int?,
    countDescription: String,
    onOpen: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = inset).heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.weight(1f, fill = false).clickable(role = Role.Button, onClick = onOpen),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (mark != null) {
                    Icon(PlatformMarks[mark], null, Modifier.size(20.dp), MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, Modifier.weight(1f, fill = false), fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(17.dp), MaterialTheme.colorScheme.primary)
                }
            }
            if (count != null) Text(
                "$count",
                Modifier.semantics { contentDescription = countDescription },
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        trailing?.invoke()
    }
}

@Composable
private fun LibraryStatusLine(message: String, inset: Dp, retry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = inset).heightIn(min = 44.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(message, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        TextButton(onClick = retry) { Text("重试") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AggregateLikedSongs(
    model: CodaModel,
    bottom: Dp,
    wide: Boolean,
    showBack: Boolean,
    back: () -> Unit,
    onManageAccounts: () -> Unit,
) {
    val visible = LocalPhoneTabVisible.current
    val providers = model.musicAccounts.providers
    LoadScriptPlaylists(model, providers)
    val lists = likedPlaylistsOf(providers, model::profilePlaylists)
    var selected by rememberSaveable { mutableStateOf<MusicProvider?>(null) }
    if (selected != null && lists.none { it.provider == selected }) selected = null
    val shown = if (selected == null) lists else lists.filter { it.provider == selected }
    LaunchedEffect(visible, shown.map(CatalogEntry::searchKey)) {
        if (visible) shown.forEach { model.loadCollection(it) }
    }
    val contents = shown.map { model.collectionContent(it) }
    val merged = remember(contents) { mergeLikedDetails(contents.map { it.details }) }
    val tracks = merged.tracks
    val loading = contents.any { it.loading }
    val errors = shown.zip(contents).mapNotNull { (entry, state) -> state.error?.let { "${entry.provider.label}：$it" } }
    val refresh = {
        providers.forEach { provider ->
            model.refreshProviderAccount(provider)
        }
        shown.forEach { model.loadCollection(it, refresh = true) }
    }
    Column(Modifier.fillMaxSize()) {
        if (showBack) CatalogBackBar(stringResource(R.string.nav_library), PhonePage.LikedSongs.title, back)
        val statuses = providers.map(model::profilePlaylistStatus)
        val playlistsLoading = statuses.any { it?.startsWith("正在") == true }
        val playlistsFailed = statuses.any { it?.contains("失败") == true }
        if (lists.isEmpty() && (playlistsLoading || playlistsFailed)) {
            FeedStatus(playlistsLoading, playlistsFailed, "", refresh)
        } else if (lists.isEmpty()) {
            CenterMessage {
                Text("暂无喜欢的音乐")
                MutedText("登录音乐平台后，可在这里查看各平台的红心歌曲")
                TextButton(onClick = onManageAccounts) { Text(stringResource(R.string.nav_accounts)) }
            }
        } else if (!wide) {
            val owner = "liked:${selected?.sourceId ?: "all"}"
            val title = PhonePage.LikedSongs.title
            val cover = Track(owner, title, shown.joinToString(" · ") { it.provider.label },
                artwork = tracks.firstOrNull()?.artwork)
            val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            pages.SaveableStateProvider(owner) {
                PullToRefreshBox(isRefreshing = loading && tracks.isNotEmpty(), onRefresh = refresh, modifier = Modifier.weight(1f)) {
                    SongCollectionPanel(model, tracks, cover, "${tracks.size} 首歌曲", "在喜欢的音乐中搜索",
                        bottom, loading, errors.isNotEmpty(), refresh, empty = "还没有喜欢的歌曲",
                        addedTimes = merged.addedTimes, filters = {
                            if (lists.size > 1) CollectionPlatformFilterRow(lists.map { it.provider }, selected, catalogInset(false)) {
                                selected = it
                            }
                        }) { visibleTracks, order, change ->
                        SongGroupActions(model, title, owner, tracks, visibleTracks, order, change, merged.addedTimes.isNotEmpty())
                    }
                }
            }
        } else {
            if (lists.size > 1) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = catalogInset(wide)),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(key = "all") {
                        CodaFilter(selected = selected == null, onClick = { selected = null }, label = { Text("全部平台") })
                    }
                    items(lists, key = CatalogEntry::searchKey) { entry ->
                        CodaFilter(
                            selected = selected == entry.provider,
                            onClick = { selected = entry.provider },
                            leadingIcon = { Icon(PlatformMarks[entry.provider], null, Modifier.size(16.dp)) },
                            label = { Text(entry.provider.label) },
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = catalogInset(wide), vertical = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { model.play(tracks, 0) }, enabled = tracks.isNotEmpty()) { Text("播放全部") }
            }
            PullToRefreshBox(isRefreshing = loading && tracks.isNotEmpty(), onRefresh = refresh, modifier = Modifier.weight(1f)) {
                LazyColumn(contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
                    if (tracks.isEmpty()) item {
                        Box(Modifier.fillMaxWidth().heightIn(min = 300.dp), contentAlignment = Alignment.Center) {
                            when {
                                loading -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                errors.isNotEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(errors.joinToString("\n"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    TextButton(onClick = refresh) { Text("重试") }
                                }
                                else -> MutedText("还没有喜欢的歌曲")
                            }
                        }
                    } else {
                        if (errors.isNotEmpty()) item {
                            LibraryStatusLine(errors.joinToString("\n"), catalogInset(wide), refresh)
                        }
                        val trackKeys = stableLazyKeys(tracks.map { "track:${it.id}" })
                        itemsIndexed(tracks, key = { index, _ -> trackKeys[index] }) { index, track ->
                            TrackRow(track, model, play = { model.play(tracks, index) }, libraryStyle = true)
                        }
                    }
                }
            }
        }
    }
}

private fun playlistSongCount(entry: CatalogEntry): String? = entry.songCountLabel

private fun profileCoverSubtitle(entry: CatalogEntry): String? = when (entry.kind) {
    CatalogKind.Playlists -> playlistSongCount(entry)
    CatalogKind.Albums -> entry.subtitle
    else -> null
}

internal val MusicProvider.separatesSavedPlaylists: Boolean
    get() = scriptPlatform()?.has("mutations@1", "subscribePlaylist")
        ?: false

internal fun CodaModel.profileNickname(provider: MusicProvider): String? =
    providerAccounts[provider]?.nickname

internal fun CodaModel.profilePlaylists(provider: MusicProvider = musicAccounts.baseProvider): List<CatalogEntry> =
    if (musicAccounts.requestContext(provider).accountID == null) emptyList()
    else subscriptionContent(CatalogKind.Playlists, provider).entries

internal fun CodaModel.allEnabledPlaylists(): List<CatalogEntry> =
    musicAccounts.providers.flatMap { provider ->
        orderedPlatformPlaylists(provider, profilePlaylists(provider))
    }

internal fun CodaModel.profilePlaylistStatus(provider: MusicProvider = musicAccounts.baseProvider): String? =
    subscriptionContent(CatalogKind.Playlists, provider).let { if (it.loading) "正在载入我的歌单" else it.error }

@Composable
private fun LoadScriptPlaylists(model: CodaModel, providers: List<MusicProvider>) {
    val visible = LocalPhoneTabVisible.current
    LaunchedEffect(visible, providers, model.subscriptionSessionVersion) {
        if (visible) providers.filter(PluginHub::isScript).forEach {
            model.loadSubscriptions(CatalogKind.Playlists, it)
        }
    }
}

@Composable
internal fun LocalFavorites(model: CodaModel, bottom: Dp, back: () -> Unit) {
    val title = stringResource(R.string.media_favorites)
    val owner = "library:Favorites"
    val tracks = model.favorites
    val cover = Track(owner, title, "", artwork = tracks.firstOrNull()?.artwork)
    Column(Modifier.fillMaxSize()) {
        CatalogBackBar(PhoneTab.Library.title, back = back)
        SongCollectionPanel(model, tracks, cover, stringResource(R.string.nav_song_count, tracks.size),
            stringResource(R.string.nav_favorites_search), bottom,
            !model.localLibraryLoaded, model.localLibraryLoadFailed, model::retryLibrary,
            empty = stringResource(R.string.nav_no_favorites)) { displayed, order, change ->
            SongGroupActions(model, title, owner, tracks, displayed, order, change)
        }
    }
}
