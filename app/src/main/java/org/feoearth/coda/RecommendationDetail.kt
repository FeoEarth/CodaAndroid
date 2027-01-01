// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.LocalDate

internal val PhonePage.isSongRecommendation get() = when (this) {
    PhonePage.Daily, PhonePage.Trending, PhonePage.Regional, PhonePage.NewSongs,
    PhonePage.PluginSongs, PhonePage.LikedSuggestions, PhonePage.SongSuggestions -> true
    else -> false
}

@Composable
internal fun RecommendationPage(
    model: CodaModel, destination: PhoneDestination, bottom: Dp, modifier: Modifier, back: () -> Unit,
    account: (MusicProvider) -> Unit, onColorScheme: (Boolean) -> Unit,
) {
    val page = requireNotNull(destination.page)
    val provider = requireNotNull(destination.platform)
    val visible = LocalPhoneTabVisible.current
    LaunchedEffect(visible, provider, model.subscriptionSessionVersion) {
        if (visible) model.aggregateHome.loadAll()
    }
    val daily = page == PhonePage.Daily
    val region = page == PhonePage.Regional && PluginHub.supports(provider, "coda.home@1", "getHomeSongs")
    val login = model.homeAccountState(provider)
    if ((daily || page == PhonePage.LikedSuggestions) && PluginHub.isScript(provider) && login != HomeAccountState.SignedIn) {
        val dark = MaterialTheme.colorScheme.isDarkAppearance()
        val tv = LocalTvEnvironment.current.active
        LaunchedEffect(dark) { onColorScheme(dark) }
        Column(
            modifier.then(if (tv) Modifier else Modifier.statusBarsPadding())
                .padding(top = if (LocalWideBrowse.current && !tv) TabletTopClearance else 0.dp),
        ) {
            if (!tv) CatalogBackBar(destination.tab.title, back = back)
            if (login == HomeAccountState.Restoring) FeedStatus(true, false, "") {}
            else HomeLoginPrompt(provider, login, "此内容为个性化推荐，需登录后查看", minHeight = 240.dp) {
                account(provider)
            }
        }
        return
    }
    val home = model.aggregateHome
    val state = when {
        daily -> home.dailyFor(provider)
        page == PhonePage.PluginSongs -> home.songsFor(provider, destination.songSlot)
        region -> home.feedFor(provider, home.regionFeed(provider))
        else -> home.feedFor(provider, requireNotNull(page.recommendation))
    }
    val title = when {
        page == PhonePage.SongSuggestions && state.seed != null -> "根据「${state.seed.title}」为你推荐"
        daily -> page.titleFor(provider)
        page == PhonePage.PluginSongs -> home.songBlock(provider, destination.songSlot)?.title ?: page.title
        else -> home.dataFor(provider)?.blocks?.firstOrNull {
            it.slot.equals(page.recommendation?.name, true)
        }?.title ?: page.titleFor(provider)
    }
    val note = if (daily) provider.scriptPlatform()?.metadata("recommendations@1")?.text("dailyRefreshNote") else null
    val filterKey = if (region) home.regionFor(provider).name else destination.songSlot ?: "default"
    val states = rememberSaveableStateHolder()
    states.SaveableStateProvider(filterKey) {
        RecommendedSongs(model, provider, title, destination.tab.title, state, bottom, modifier,
            owner = "aggregate:${provider.sourceId}:$page:$filterKey:${LocalDate.now()}",
            back = back, onColorScheme = onColorScheme, updateNote = note,
            retry = {
                if (region) home.loadRegion(provider, home.regionFor(provider)) else home.retryFailed(provider)
            },
            empty = if (state.awaitingLogin) "登录后查看推荐" else when (page) {
                PhonePage.LikedSuggestions -> "收藏一些喜欢的歌曲，发现更多相似音乐"
                PhonePage.SongSuggestions -> "播放一首歌曲，发现更多相似音乐"
                else -> "暂无推荐歌曲"
            },
            remove = if (daily && PluginHub.supports(provider, "recommendations@1", "dislikeSong"))
                ({ model.dislikeDaily(it) }) else null,
            filters = { if (region) RegionPicker(model, provider) })
    }
}

@Composable
internal fun RecommendedSongs(
    model: CodaModel, provider: MusicProvider, title: String, origin: String, state: DiscoveryState, bottom: Dp,
    modifier: Modifier, owner: String, back: () -> Unit, retry: () -> Unit, onColorScheme: (Boolean) -> Unit = {},
    empty: String = "暂无相似歌曲", updateNote: String? = null, remove: ((Track) -> Unit)? = null,
    filters: @Composable () -> Unit = {},
) {
    val tracks = state.tracks
    val cover = Track(owner, title, provider.label, artwork = tracks.firstOrNull()?.artwork)
    val metadata = listOfNotNull("${tracks.size} 首歌曲", updateNote).joinToString(" · ")
    val wide = LocalWideBrowse.current
    val tv = LocalTvEnvironment.current.active
    val appearance = rememberDetailAppearance(if (wide) null else cover.artwork, MaterialTheme.colorScheme.isDarkAppearance())
    val visible = LocalPhoneTabVisible.current
    LaunchedEffect(appearance.dark, visible) { if (visible) onColorScheme(appearance.dark) }
    MaterialTheme(colorScheme = if (appearance.dark) CodaNight else CodaDay) {
        Surface(modifier, color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
            Box {
                val background = rememberGlassScene(enabled = visible)
                DetailBackdrop(appearance, Modifier.matchParentSize().glassSource(scene = background))
                CompositionLocalProvider(LocalInlineGlass provides background) {
                    Column(
                        Modifier.fillMaxSize()
                            .then(if (tv) Modifier else Modifier.statusBarsPadding())
                            .padding(top = if (wide && !tv) TabletTopClearance else 0.dp),
                    ) {
                        if (!tv) CatalogBackBar(origin, back = back)
                        SongCollectionPanel(model, tracks, cover, metadata, "在推荐中搜索", bottom, state.loading,
                            state.error != null, retry, empty = empty, remove = remove, removeLabel = "不感兴趣",
                            filters = filters) { displayed, order, change ->
                            SongGroupActions(model, title, owner, tracks, displayed, order, change)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SongGroupActions(
    model: CodaModel, title: String, owner: String, tracks: List<Track>, displayed: List<Track>,
    order: SongOrder, change: (SongOrder) -> Unit, hasTimes: Boolean = false, extra: @Composable (CodaMenuState) -> Unit = {},
) {
    val menu = rememberCodaMenuState()
    var download by remember { mutableStateOf(false) }
    if (download && LocalPhoneTabVisible.current) BatchDownloadSheet(title, tracks, model.downloadManager,
        collectionId = owner) { download = false }
    DetailActionRow {
        DetailPrimaryButton(stringResource(R.string.media_play), PlayerIcons.Play, Modifier.weight(1f), enabled = displayed.isNotEmpty()) {
            model.play(displayed, 0)
        }
        Box {
            DetailIconButton(PlayerIcons.More, stringResource(R.string.nav_more_actions), glass = true) { menu.open() }
            SongMoreMenu(menu, order, hasTimes, change) {
                CodaMenuItem(stringResource(R.string.nav_download_all), PlayerIcons.Downloads, enabled = tracks.any(model::canDownload)) {
                    menu.dismiss()
                    download = true
                }
                extra(menu)
            }
        }
    }
}
