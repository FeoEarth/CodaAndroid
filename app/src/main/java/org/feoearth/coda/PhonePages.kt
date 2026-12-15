package org.feoearth.coda

import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal enum class PhoneTab(val title: String, val icon: ImageVector) {
    Home("推荐", Icons.Default.Home), Explore("探索", CodaNavigationIcons.Explore), Library("音乐库", CodaNavigationIcons.Library)
}

internal enum class PhonePage(val title: String) {
    Charts("排行榜"), Playlists("推荐歌单"), ExploreCategory("歌单"), Daily("每日推荐"), Radio("私人漫游"),
    PluginSongs("推荐歌曲"), Trending("近期热播"), Regional("分地区热门"), NewSongs("新歌速递"), Radios("电台"),
    LikedSuggestions("根据你喜爱的歌曲推荐"), SongSuggestions("根据歌曲为你推荐"),
    CreatedPlaylists("创建的歌单"), SavedPlaylists("收藏的歌单"),
    Favorites("本地收藏"), LikedSongs("我喜欢的音乐"), Collections("我的收藏"),
    SavedAlbums("收藏的专辑"), FollowedArtists("收藏的歌手"),
    Report("听歌报告"), History("本机播放记录"), OnlineHistory("最近播放"), ListeningRank("播放排行"),
    Cloud("音乐云盘"), Files("本地音乐"), Downloads("我的下载");

    fun titleFor(provider: MusicProvider?): String = when {
        provider == null -> title
        this == CreatedPlaylists -> provider.scriptPlatform()?.metadata("library@1")?.text("playlistSectionTitle") ?: "我的歌单"
        this == Daily -> aggregateDailyTitle(provider)
        else -> title
    }

    internal val recommendation: DiscoveryFeed? get() = when (this) {
        Trending -> DiscoveryFeed.Trending
        Regional -> DiscoveryFeed.Regional
        NewSongs -> DiscoveryFeed.NewSongs
        Radios -> DiscoveryFeed.Radios
        LikedSuggestions -> DiscoveryFeed.LikedSuggestions
        SongSuggestions -> DiscoveryFeed.SongSuggestions
        else -> null
    }

    val subscriptionKind: CatalogKind? get() = when (this) {
        SavedAlbums -> CatalogKind.Albums
        FollowedArtists -> CatalogKind.Artists
        else -> null
    }
}

@Composable
internal fun PhonePages(
    model: CodaModel, pageStates: SaveableStateHolder, destination: PhoneDestination,
    query: String, bottom: Dp, wide: Boolean,
    searchKeywords: SearchSuggestions?,
    onSongs: (MusicProvider, String) -> Unit,
    onPage: (PhonePage, MusicProvider?) -> Unit, onExploreCategory: (String, MusicProvider?) -> Unit,
    onCollection: (CatalogEntry) -> Unit,
    onBack: () -> Unit, onQuery: (String) -> Unit, onSearchResults: (SearchResultRoute) -> Unit,
    onDownloads: (DownloadLibraryRoute) -> Unit,
    onSubmit: (String) -> Unit, onAccount: (MusicProvider) -> Unit, onManageAccounts: () -> Unit,
    onSettings: (SettingsPage) -> Unit,
    searchFocus: (() -> Unit)? = null,
) {
    val tab = destination.tab
    val page = destination.page
    if (page == PhonePage.Report) {
        pageStates.SaveableStateProvider(destination.pageStateKey) {
            ListeningReportPage(model, bottom, onBack)
        }
        return
    }
    if (page == PhonePage.Files) {
        pageStates.SaveableStateProvider(destination.pageStateKey) {
            LocalMusicScreen(model, bottom, showBack = !wide || !destination.isSidebarRoot, onBack,
                downloads = { onPage(PhonePage.Downloads, null) })
        }
        return
    }
    if (page == PhonePage.Downloads) {
        pageStates.SaveableStateProvider(destination.pageStateKey) {
            DownloadsScreen(model, destination.downloadRoute, bottom, showBack = !wide || !destination.isSidebarRoot,
                back = onBack, open = onDownloads)
        }
        return
    }
    destination.searchResults?.let { route ->
        pageStates.SaveableStateProvider(destination.pageStateKey) {
            SearchKindResults(model, route, bottom, wide, onBack, onCollection)
        }
        return
    }
    val platform = destination.platform
    val accounts = model.musicAccounts
    val tabVisible = LocalPhoneTabVisible.current
    val listeningProviders = when (page) {
        PhonePage.OnlineHistory -> if (platform != null) listOf(platform) else accounts.providers.filter { it.hasOnlineHistory }
        PhonePage.ListeningRank -> if (platform != null) listOf(platform)
            else accounts.providers.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.PlayRanking) }
        else -> emptyList()
    }
    val listeningSignedIn = listeningProviders.any { model.profileNickname(it) != null }
    var rankPeriod by rememberSaveable { mutableStateOf(ListeningPeriod.Week) }
    val ranking = if (page == PhonePage.ListeningRank) listeningProviders.singleOrNull()?.scriptPlatform() else null
    val periods = ranking?.takeIf { it.has("coda.stats@1", "getListeningRank") }?.rankPeriods().orEmpty()
    var periodIndex by rememberSaveable(periods) { mutableIntStateOf(periods.indexOfFirst { "周" in it.first }.coerceAtLeast(0)) }
    val rank = periods.getOrNull(periodIndex)?.second ?: periods.firstOrNull()?.second
    val listeningPeriod = when (page) {
        PhonePage.OnlineHistory -> ListeningPeriod.Recent
        PhonePage.ListeningRank -> rankPeriod
        else -> null
    }
    LaunchedEffect(tabVisible, listeningProviders, listeningPeriod, rank, model.subscriptionSessionVersion) {
        if (tabVisible && listeningPeriod != null) {
            listeningProviders.filter { model.profileNickname(it) != null }.forEach { model.loadListening(listeningPeriod, it, rank = rank) }
        }
    }
    val subscriptionKind = page?.subscriptionKind
    LaunchedEffect(tabVisible, subscriptionKind, platform, model.subscriptionSessionVersion) {
        val kind = subscriptionKind ?: return@LaunchedEffect
        if (!tabVisible) return@LaunchedEffect
        val targets = if (platform != null) listOf(platform) else accounts.providers.filter {
            MusicPlatformCapabilities.supports(it, PlatformCapability.Collections)
        }
        targets.forEach { model.loadSubscriptions(kind, it) }
    }
    val cloudProviders = when {
        page != PhonePage.Cloud -> emptyList()
        platform != null && MusicPlatformCapabilities.supports(platform, PlatformCapability.Cloud) -> listOf(platform)
        platform == null -> accounts.providers.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud) }
        else -> emptyList()
    }
    val scriptClouds = cloudProviders.filter(PluginHub::isScript).map { provider ->
        key(provider) { rememberScriptCloud(provider, accounts.generation(provider), tabVisible) }
    }
    LaunchedEffect(tabVisible, page, platform, model.subscriptionSessionVersion) {
        if (!tabVisible || page == null) return@LaunchedEffect
        when (page) {
            PhonePage.Charts -> model.aggregateExplore.loadCharts()
            PhonePage.Daily, PhonePage.Playlists, PhonePage.Radio, PhonePage.Regional,
            PhonePage.Trending, PhonePage.NewSongs, PhonePage.Radios, PhonePage.PluginSongs,
            PhonePage.LikedSuggestions, PhonePage.SongSuggestions -> if (platform != null) model.aggregateHome.loadAll()
            else -> Unit
        }
    }
    val stateKey = "${tab.name}/${page?.name.orEmpty()}/${platform?.name.orEmpty()}"
    val exploreCategory = destination.exploreCategory
    pageStates.SaveableStateProvider(if (exploreCategory == null) stateKey else "$stateKey/$exploreCategory") {
        if (page == null && tab == PhoneTab.Explore) {
            ExploreRoot(model, query, bottom, wide, searchKeywords, onQuery, onSubmit,
                onSearchResults, onCollection, { onExploreCategory(it, null) }, searchFocus, { onSettings(SettingsPage.Plugins) }) { onPage(PhonePage.Charts, null) }
            return@SaveableStateProvider
        }
        if (page == PhonePage.ExploreCategory && exploreCategory != null) {
            ExploreCategoryPage(model, exploreCategory, bottom, wide, onBack, onCollection, platform = platform, origin = tab.title)
            return@SaveableStateProvider
        }
        if (page == null && tab == PhoneTab.Home) {
            AggregateHomeView(model, bottom, wide, onPage, onExploreCategory, onCollection, onSongs) {
                if (accounts.directory.order.isEmpty()) onSettings(SettingsPage.Plugins) else onManageAccounts()
            }
            return@SaveableStateProvider
        }
        if (wide && (page == PhonePage.Charts || page == PhonePage.Playlists)) {
            AggregateCatalogPage(model, page, platform, bottom, onBack, onCollection)
            return@SaveableStateProvider
        }
        if (tab == PhoneTab.Library && page == null) {
            LibraryProfile(model, bottom, onPage, onCollection, {
                val login = accounts.directory.loginTarget(accounts.saved)
                if (login != null) onAccount(login) else onSettings(SettingsPage.Plugins)
            }, onManageAccounts, onSettings, wide = wide)
            return@SaveableStateProvider
        }
        if (page == PhonePage.Collections) {
            LibraryCollections(model, bottom, wide, showBack = !wide || !destination.isSidebarRoot, onBack, onCollection, onManageAccounts)
            return@SaveableStateProvider
        }
        if (!wide && (page == PhonePage.History || page == PhonePage.Favorites)) {
            LocalSongCollection(model, page, bottom, onBack)
            return@SaveableStateProvider
        }
        if (page == PhonePage.LikedSongs) {
            AggregateLikedSongs(
                model = model,
                bottom = bottom,
                wide = wide,
                showBack = !wide || !destination.isSidebarRoot,
                back = onBack,
                onManageAccounts = onManageAccounts,
            )
            return@SaveableStateProvider
        }
        if (page != null && (page == PhonePage.CreatedPlaylists || page == PhonePage.SavedPlaylists ||
                !wide && subscriptionKind != null)) {
            LibrarySectionPage(model, page, subscriptionKind, platform, bottom, wide, onBack, onCollection)
            return@SaveableStateProvider
        }
        if (!wide && page == PhonePage.OnlineHistory) {
            LibraryRecents(model, listeningProviders, bottom, {
                val target = (platform ?: listeningProviders.firstOrNull())?.takeIf {
                    MusicPlatformCapabilities.supports(it, PlatformCapability.Login)
                } ?: accounts.directory.loginTarget(accounts.saved)
                if (target != null) onAccount(target) else onSettings(SettingsPage.Plugins)
            }, onBack)
            return@SaveableStateProvider
        }
        Column(Modifier.widthIn(max = 700.dp).fillMaxSize()) {
            if (page != null && (!wide || !destination.isSidebarRoot)) BackLabel(tab.title, onBack)
            LazyColumn(contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = bottom + 16.dp)) {
                item {
                    val source = platform
                    val title = when {
                        page == PhonePage.PluginSongs && source != null ->
                            model.aggregateHome.songBlock(source, destination.songSlot)?.title ?: page.title
                        page == PhonePage.SongSuggestions && source != null ->
                            model.aggregateHome.feedFor(source, DiscoveryFeed.SongSuggestions).seed
                                ?.let { "根据「${it.title}」为你推荐" } ?: page.title
                        page != null -> page.titleFor(source ?: accounts.baseProvider)
                        else -> tab.title
                    }
                    PageTitle(title, root = page == null) {
                        when {
                            listeningPeriod != null && listeningSignedIn ->
                                IconButton(onClick = {
                                    listeningProviders.forEach { model.loadListening(listeningPeriod, it, refresh = true, rank = rank) }
                                }, enabled = listeningProviders.none { model.listeningContent(listeningPeriod, it).loading }) {
                                    Icon(Icons.Default.Refresh, "刷新播放记录")
                                }
                            page == PhonePage.History && model.history.isNotEmpty() ->
                                TextButton(onClick = model::clearHistory) { Text("清空") }
                            else -> Unit
                        }
                    }
                }
                when {
                    listeningPeriod != null -> {
                        if (!listeningSignedIn) {
                            val target = (platform ?: listeningProviders.firstOrNull())?.takeIf {
                                MusicPlatformCapabilities.supports(it, PlatformCapability.Login)
                            }
                            item {
                                if (target != null) TextButton(onClick = { onAccount(target) }) { Text("登录${target.label}后查看") }
                                else Column { PlatformPrompt(accounts, PlatformArea.Library, onManageAccounts) }
                            }
                        } else {
                            if (page == PhonePage.ListeningRank && ranking != null) item {
                                val uid = accounts.requestContext(ranking.provider).accountID
                                val statistics = produceState<ListeningStatistics?>(null, uid, ranking.revision) {
                                        value = null
                                        if (uid != null) value = runRequest {
                                            kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { ranking.statistics(uid) }
                                        }.getOrNull()
                                    }.value
                                statistics?.let { stats ->
                                    val items = listOfNotNull(
                                        stats.level?.let { "等级 $it" },
                                        stats.songs?.let { "累计听歌 $it 首" },
                                        stats.follows?.let { "关注 $it" },
                                        stats.followers?.let { "粉丝 $it" },
                                        stats.playlists?.let { "歌单 $it" },
                                    )
                                    if (items.isNotEmpty()) MutedText(items.joinToString(" · "))
                                }
                                if (periods.size > 1) {
                                    CodaSegmentedControl(periods.map { it.first }, periodIndex.coerceIn(periods.indices),
                                        "排行时间", Modifier.padding(vertical = 12.dp)) { periodIndex = it }
                                } else if (periods.isEmpty() && listeningProviders.size == 1) {
                                    CodaSegmentedControl(listOf("最近一周", "所有时间"),
                                        if (rankPeriod == ListeningPeriod.Week) 0 else 1, "排行时间",
                                        Modifier.padding(vertical = 12.dp)) {
                                        rankPeriod = if (it == 0) ListeningPeriod.Week else ListeningPeriod.Overall
                                    }
                                }
                            }
                            listeningRows(model, listeningPeriod, listeningProviders, rank)
                        }
                    }
                    page == PhonePage.Cloud -> {
                        if (cloudProviders.isEmpty()) {
                            item { MutedText("请启用支持音乐云盘的插件并登录") }
                        }
                        scriptClouds.forEach { scriptCloudRows(it, model) }
                    }
                    page == PhonePage.Charts || page == PhonePage.Playlists ||
                        page == PhonePage.Radio || page?.isSongRecommendation == true || page == PhonePage.Radios -> {
                        aggregateDetailRows(model, page, platform, onCollection, onAccount, destination.songSlot)
                    }
                    page == PhonePage.Favorites || page == PhonePage.History -> {
                        val tracks = if (page == PhonePage.History) model.history else model.favorites
                        when (localLibraryPageState(model.localLibraryLoaded, model.localLibraryLoadFailed, tracks.size)) {
                            LocalLibraryPageState.Loading -> item { FeedStatus(true, false, "") {} }
                            LocalLibraryPageState.Failed -> item { MutedText("本地曲库读取失败") }
                            LocalLibraryPageState.Empty -> item {
                                MutedText(if (page == PhonePage.History) "暂无播放记录" else "暂无收藏的歌曲")
                            }
                            LocalLibraryPageState.Content -> trackRows(tracks, model)
                        }
                    }
                    else -> item { MutedText("暂无内容") }
                }
            }
        }
    }
}

@Composable
private fun TabletCatalogPage(
    origin: String, title: String, entries: List<CatalogEntry>, bottom: Dp,
    back: () -> Unit, open: (CatalogEntry) -> Unit, footer: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        CatalogBackBar(origin, title, back)
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val width = maxWidth
            LazyColumn(Modifier.fillMaxSize().clipToBounds(), contentPadding = PaddingValues(top = 8.dp, bottom = bottom + 16.dp)) {
                catalogGrid(entries, width, catalogInset(true), open)
                item(key = "catalog status") { footer() }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryRecents(
    model: CodaModel, providers: List<MusicProvider>, bottom: Dp, onAccount: () -> Unit, back: () -> Unit,
) {
    val states = providers.map { model.listeningContent(ListeningPeriod.Recent, it) }
    val tracks = remember(states) { states.flatMap { it.entries.map(ListeningEntry::track) }.distinctBy(Track::id) }
    val loading = states.any { it.loading }
    val error = states.isNotEmpty() && states.all { it.error }
    val signedIn = providers.any { model.profileNickname(it) != null }
    val refresh = { providers.forEach { model.loadListening(ListeningPeriod.Recent, it, refresh = true) } }
    Column(Modifier.fillMaxSize()) {
        CatalogBackBar("我的", PhonePage.OnlineHistory.title, back)
        if (!signedIn) {
            Box(Modifier.fillMaxWidth().heightIn(min = 300.dp), contentAlignment = Alignment.Center) {
                val target = providers.firstOrNull { MusicPlatformCapabilities.supports(it, PlatformCapability.Login) }
                if (target == null) Column { PlatformPrompt(model.musicAccounts, PlatformArea.Library, onAccount) }
                else TextButton(onClick = onAccount) { Text("登录${target.label}后查看") }
            }
        } else PullToRefreshBox(
            isRefreshing = loading && tracks.isNotEmpty(), onRefresh = refresh, modifier = Modifier.weight(1f),
        ) {
            LazyColumn(contentPadding = PaddingValues(bottom = bottom + 16.dp)) {
                if (!(loading && tracks.isEmpty())) item(key = "recent controls") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = catalogInset(false)).padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.End) {
                        Row(Modifier.heightIn(min = 44.dp).clip(CircleShape)
                            .background(Brush.linearGradient(listOf(Color(0xFFF85B5B), Color(0xFFC92929))),
                                alpha = if (tracks.isEmpty()) .35f else 1f)
                            .clickable(enabled = tracks.isNotEmpty(), role = Role.Button) { model.play(tracks, 0) }
                            .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(PlayerIcons.Play, null, Modifier.size(16.dp), tint = Color.White)
                            Text("播放全部", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (tracks.isEmpty() || error) item(key = "recent state") {
                    Box(Modifier.fillMaxWidth().heightIn(min = if (tracks.isEmpty()) 300.dp else 0.dp),
                        contentAlignment = Alignment.Center) {
                        FeedStatus(loading, error, "暂无播放记录", refresh)
                    }
                }
                val trackKeys = stableLazyKeys(tracks.map { "track:${it.id}" })
                itemsIndexed(tracks, key = { index, _ -> trackKeys[index] }) { index, track ->
                    Column(Modifier.padding(horizontal = catalogInset(false) - 12.dp)) {
                        TrackRow(track, model, play = { model.play(tracks, index) }, libraryStyle = true)
                        if (index + 1 < tracks.size) CatalogTrackDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun AggregateCatalogPage(
    model: CodaModel,
    page: PhonePage,
    platform: MusicProvider?,
    bottom: Dp,
    back: () -> Unit,
    open: (CatalogEntry) -> Unit,
) {
    val entries = aggregateCatalogEntries(model, page, platform)
    val failed = if (page == PhonePage.Charts)
        platform?.let(model.aggregateExplore::chartsFailed) ?: model.aggregateExplore.chartsError
    else platform?.let { model.aggregateHome.feedFor(it, DiscoveryFeed.Playlists).error } != null
    TabletCatalogPage(page.title, page.titleFor(platform ?: model.musicAccounts.baseProvider), entries, bottom, back, open) {
        FeedStatus(aggregateCatalogLoading(model, page, platform), failed, if (entries.isEmpty()) "暂无内容" else "") {
            if (page == PhonePage.Charts) model.aggregateExplore.retryFailedCharts(platform) else model.aggregateHome.retryFailed(platform)
        }
    }
}

private fun aggregateCatalogEntries(model: CodaModel, page: PhonePage, platform: MusicProvider?): List<CatalogEntry> {
    if (page == PhonePage.Charts) {
        return if (platform != null) model.aggregateExplore.chartsFor(platform) else model.aggregateExplore.interleavedCharts
    }
    val source = platform ?: return emptyList()
    return model.aggregateHome.feedFor(source, DiscoveryFeed.Playlists).entries
}

private fun aggregateCatalogLoading(model: CodaModel, page: PhonePage, platform: MusicProvider?): Boolean =
    if (page == PhonePage.Charts) model.aggregateExplore.chartsLoading && aggregateCatalogEntries(model, page, platform).isEmpty()
    else platform?.let { model.aggregateHome.feedFor(it, DiscoveryFeed.Playlists).loading } == true

private fun LazyListScope.aggregateDetailRows(
    model: CodaModel,
    page: PhonePage,
    platform: MusicProvider?,
    onCollection: (CatalogEntry) -> Unit,
    onAccount: (MusicProvider) -> Unit,
    songSlot: String?,
) {
    if (page == PhonePage.Charts) {
        val entries = aggregateCatalogEntries(model, page, platform)
        if (entries.isEmpty()) item {
            val failed = platform?.let(model.aggregateExplore::chartsFailed) ?: model.aggregateExplore.chartsError
            val empty = if (model.aggregateExplore.chartsAwaitingLogin(platform)) "登录后查看排行榜" else "暂无排行榜"
            FeedStatus(model.aggregateExplore.chartsLoading, failed, empty) {
                model.aggregateExplore.retryFailedCharts(platform)
            }
        } else catalogRows(entries, onCollection)
        return
    }
    val source = platform
    if (source == null) {
        item { MutedText("无法确定这条推荐属于哪个平台") }
        return
    }
    val feed = when (page) {
        PhonePage.PluginSongs -> null
        PhonePage.Daily -> DiscoveryFeed.Daily
        PhonePage.Regional -> model.aggregateHome.regionFeed(source)
        PhonePage.Playlists -> DiscoveryFeed.Playlists
        else -> page.recommendation ?: DiscoveryFeed.Radio
    }
    val discovery = when (feed) {
        null -> model.aggregateHome.songsFor(source, songSlot)
        DiscoveryFeed.Daily -> model.aggregateHome.dailyFor(source)
        else -> model.aggregateHome.feedFor(source, feed)
    }
    val account = model.homeAccountState(source)
    val requiresLogin = feed in setOf(DiscoveryFeed.Daily, DiscoveryFeed.Radio, DiscoveryFeed.Radios, DiscoveryFeed.LikedSuggestions) &&
        PluginHub.isScript(source)
    if (page == PhonePage.Regional && PluginHub.supports(source, "coda.home@1", "getHomeSongs")) item { RegionPicker(model, source) }
    if ((requiresLogin || discovery.awaitingLogin) && account != HomeAccountState.SignedIn) {
        item {
            if (account == HomeAccountState.Restoring) FeedStatus(true, false, "") {}
            else HomeLoginPrompt(source, account, "此内容为个性化推荐，需登录后查看", minHeight = 240.dp) { onAccount(source) }
        }
        return
    }
    if (discovery.entries.isNotEmpty()) catalogRows(discovery.entries, onCollection)
    val tracks = discovery.tracks
    if ((tracks.isEmpty() && discovery.entries.isEmpty()) || discovery.error != null) item {
        val empty = when (feed) {
            DiscoveryFeed.LikedSuggestions -> "收藏一些喜欢的歌曲，发现更多相似音乐"
            DiscoveryFeed.SongSuggestions -> "播放一首歌曲，发现更多相似音乐"
            DiscoveryFeed.Radios -> "暂无电台"
            else -> "暂无歌曲"
        }
        FeedStatus(discovery.loading, discovery.error != null, empty) {
            if (feed == DiscoveryFeed.RegionalSelection) model.aggregateHome.loadRegion(source, model.aggregateHome.regionFor(source))
            else model.aggregateHome.retryFailed(source)
        }
    }
    if (tracks.isNotEmpty()) {
        val playTrack: (Int) -> Unit = { index ->
            if (page == PhonePage.Radio) model.playRadio(tracks, index, source) else model.play(tracks, index)
        }
        item { TextButton(onClick = { playTrack(0) }) { Icon(Icons.Default.PlayArrow, null); Text("播放全部") } }
        val trackKeys = stableLazyKeys(tracks.map { "track:${it.id}" })
        itemsIndexed(tracks, key = { index, _ -> trackKeys[index] }) { index, song ->
            TrackRow(song, model, { playTrack(index) }, remove = if (page == PhonePage.Daily && (source.scriptPlatform()?.has("recommendations@1", "dislikeSong") == true)) {
                { model.dislikeDaily(song) }
            } else null, removeLabel = "不感兴趣")
        }
    }
}

@Composable
internal fun RegionPicker(model: CodaModel, source: MusicProvider) {
    val selected = model.aggregateHome.regionFor(source)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = selected.ordinal)
    LazyRow(state = list, contentPadding = PaddingValues(horizontal = 12.dp)) {
        items(HomeRegion.entries) { region ->
            TextButton(onClick = { model.aggregateHome.loadRegion(source, region) }, enabled = selected != region) {
                Text(region.label, color = if (selected == region) MaterialTheme.colorScheme.primary else
                    MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun LazyListScope.listeningRows(model: CodaModel, period: ListeningPeriod, providers: List<MusicProvider>, rank: Int?) {
    val states = providers.map { model.listeningContent(period, it) }
    val entries = states.flatMap { it.entries }.distinctBy { it.track.id to it.playedAtMillis }
    val loading = states.any { it.loading }
    val failed = states.isNotEmpty() && states.all { it.error }
    if (loading || failed || entries.isEmpty()) item {
        FeedStatus(loading, failed, if (entries.isEmpty()) "暂无播放记录" else "") {
            providers.forEach { model.loadListening(period, it, refresh = true, rank = rank) }
        }
    }
    val tracks = entries.map(ListeningEntry::track)
    val rowKeys = stableLazyKeys(entries.map { "listening:${it.track.id}:${it.playedAtMillis ?: "unknown"}" })
    itemsIndexed(entries, key = { index, _ -> rowKeys[index] }) { index, row ->
        Column {
            TrackRow(row.track, model, play = { model.play(tracks, index) })
            val detail = when {
                row.count != null -> "播放 ${row.count} 次"
                row.playedAtMillis != null -> android.text.format.DateUtils.formatDateTime(
                    LocalContext.current, row.playedAtMillis,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME,
                )
                else -> null
            }
            if (detail != null) Text(detail, Modifier.padding(start = 56.dp, bottom = 5.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun LazyListScope.trackRows(tracks: List<Track>, model: CodaModel) {
    val trackKeys = stableLazyKeys(tracks.map { "track:${it.id}" })
    itemsIndexed(tracks, key = { index, _ -> trackKeys[index] }) { index, track ->
        TrackRow(track, model, { model.play(tracks, index) })
    }
}

private fun LazyListScope.catalogRows(
    entries: List<CatalogEntry>,
    open: (CatalogEntry) -> Unit,
) {
    val rowKeys = stableCatalogRowKeys(entries, columns = 2)
    items((entries.size + 1) / 2, key = { row -> rowKeys[row] }) { row ->
        Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            for (column in 0..1) {
                val entry = entries.getOrNull(2 * row + column)
                when {
                    entry == null -> Spacer(Modifier.weight(1f))
                    else -> Column(Modifier.weight(1f).clickable { open(entry) }) {
                        val coverTrack = remember(entry) { entry.displayTrack() }
                        Artwork(coverTrack, Modifier.fillMaxWidth().aspectRatio(1f), 18.dp)
                        Text(entry.title, Modifier.padding(top = 6.dp), fontSize = 15.sp, lineHeight = 19.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (entry.subtitle.isNotBlank()) MutedText(entry.subtitle)
                    }
                }
            }
        }
    }
}

@Composable
internal fun PageTitle(title: String, root: Boolean = true, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(top = if (root) 32.dp else 6.dp, bottom = 20.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, fontSize = 34.sp, lineHeight = 40.sp,
            fontWeight = FontWeight.Bold, letterSpacing = (-1).sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        trailing()
    }
}

@Composable
internal fun SectionTitle(title: String, action: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (action != null) Modifier.clickable(onClick = action) else Modifier)
        .padding(top = 20.dp, bottom = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f, fill = false).semantics { heading() }, fontSize = 22.sp, lineHeight = 28.sp,
            fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (action != null) Chevron()
    }
}

@Composable
internal fun Chevron() { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary) }

@Composable
internal fun BackLabel(title: String, onBack: () -> Unit) {
    catalogBackButton(title, onBack)
}

@Composable
internal fun MutedText(text: String) {
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, lineHeight = 19.sp,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun FeedStatus(loading: Boolean, failed: Boolean, empty: String, retry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 18.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        when {
            loading -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            failed -> TextButton(onClick = retry) { Text("加载失败，重试") }
            empty.isNotBlank() -> MutedText(empty)
        }
    }
}

@Composable
internal fun SearchField(
    value: String, change: (String) -> Unit, hint: String, submit: () -> Unit,
    modifier: Modifier = Modifier, height: Dp = 40.dp, capsule: Boolean = false,
    enabled: Boolean = true, cancellable: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(if (capsule) 14.dp else 12.dp)
    val fill = searchFieldFill(colors, LocalGlassController.current?.runtime?.reduceTransparency == true)
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    fun finishEditing() {
        keyboard?.hide()
        focus.clearFocus()
    }
    BasicTextField(value = value, onValueChange = change, singleLine = true, enabled = enabled,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { finishEditing(); submit() }), decorationBox = { field ->
            Row(Modifier.fillMaxWidth().background(fill, shape).heightIn(min = height).padding(start = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Search, null, Modifier.size(18.dp),
                    tint = if (focused) colors.primary else colors.onSurfaceVariant.copy(alpha = .80f))
                Box(Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 5.dp)) {
                    if (value.isEmpty()) Text(hint, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = colors.onSurface.copy(alpha = .74f))
                    field()
                }
                if (value.isNotEmpty()) IconButton(onClick = { change("") }, enabled = enabled, modifier = Modifier.size(40.dp)) {
                    Box(Modifier.size(17.dp).clip(CircleShape).background(colors.onSurfaceVariant.copy(alpha = .82f)),
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Close, "清空搜索", Modifier.size(12.dp), tint = colors.surface)
                    }
                }
                if (cancellable && (focused || value.isNotEmpty())) {
                    Box(Modifier.heightIn(min = 40.dp).widthIn(min = 48.dp)
                        .clickable(role = Role.Button) { change(""); finishEditing() },
                        contentAlignment = Alignment.Center) {
                        Text("取消", fontSize = 14.sp, maxLines = 1, color = colors.primary)
                    }
                }
            }
        })
}
