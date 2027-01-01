// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val LocalBrowseTelevision = compositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun TelevisionSourceButton() {
    val choose = LocalBrowseTelevision.current ?: return
    val tv = LocalRemoteTarget.current ?: return
    IconButton(choose) { Icon(TvIcons.Tv, "浏览${tv.tvName}", tint = MaterialTheme.colorScheme.primary) }
}

/** A source belongs to one tab and one paired identity. Never replace the local search editor or account. */
@Composable
internal fun MediaSourceRoot(
    model: CodaModel, tab: PhoneTab, bottom: Dp, wide: Boolean, local: @Composable () -> Unit,
) {
    val tv = LocalRemoteTarget.current
    val client = LocalPlayerRemote.current?.client
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    val pages = rememberSaveableStateHolder()
    if (tv == null || client == null || selected != tv.deviceId) {
        val open: (() -> Unit)? = if (tv == null || client == null) null else ({
            if (client.session.value.controlTarget()?.deviceId != tv.deviceId) client.connect(tv)
            selected = tv.deviceId
        })
        CompositionLocalProvider(LocalBrowseTelevision provides open) {
            pages.SaveableStateProvider("local") { local() }
        }
        return
    }
    key(tv.deviceId) {
        TvMediaBrowser(model, client, tv, tab, bottom, wide) { selected = null }
    }
}

private data class TvCollection(val title: String, val type: String, val provider: String? = null,
    val entry: TvRemoteWireEntry? = null, val phoneTracks: List<Track>? = null, val playlist: CatalogEntry? = null)

@Composable
private fun TvMediaBrowser(
    model: CodaModel, client: TvRemoteClient, tv: SavedTvEndpoint, tab: PhoneTab, bottom: Dp, wide: Boolean,
    local: () -> Unit,
) {
    val sessionState = client.session.collectAsState()
    val connected by remember(client, tv.deviceId) { derivedStateOf {
        sessionState.value.connected && sessionState.value.activeTv?.deviceId == tv.deviceId
    } }
    val explore = tab == PhoneTab.Explore
    val notify = rememberCodaToast()
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var edit by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var kind by rememberSaveable { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var collection by remember { mutableStateOf<TvCollection?>(null) }
    var library by remember { mutableStateOf<TvRemoteLibraryOverview?>(null) }
    var search by remember { mutableStateOf<TvRemoteSearchResult?>(null) }
    var songs by remember { mutableStateOf<List<TvRemoteWireTrack>?>(null) }
    var phoneSongs by remember { mutableStateOf<List<Track>?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    val current = collection
    val rootList = rememberLazyListState()
    val list = if (current == null) rootList else key(current) { rememberLazyListState() }
    val back = { if (collection != null) collection = null else local() }
    BackHandler(LocalPhoneTabVisible.current && !LocalPlayerCoversHome.current) { back() }
    LaunchedEffect(current, connected, query, retry) {
        failure = null
        songs = null
        phoneSongs = null
        if (!connected) return@LaunchedEffect
        loading = true
        try {
            when {
                current?.phoneTracks != null -> phoneSongs = current.phoneTracks
                current?.playlist != null -> phoneSongs = withContext(Dispatchers.IO) {
                    val entry = current.playlist
                    entry.provider.scriptPlatform()?.details(entry)?.tracks.orEmpty()
                }
                current != null -> songs = client.fetchTvCollection(current.type, current.provider,
                    current.entry?.rawJson, current.title).getOrThrow().tracks
                explore && query.isNotEmpty() -> search = client.searchTvCatalog(query).getOrThrow()
                !explore -> library = client.fetchTvLibrary().getOrThrow()
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) {
            throw cancel
        } catch (error: Exception) {
            failure = error.message ?: "读取失败"
        } finally {
            loading = false
        }
    }
    fun send(block: suspend () -> Result<String>) {
        scope.launch {
            if (client.session.value.controlTarget()?.deviceId != tv.deviceId) return@launch
            block().onSuccess(notify).onFailure { notify(it.message ?: "投播失败") }
        }
    }
    fun LazyListScope.tracks(rows: List<TvRemoteWireTrack>, phone: List<Track>? = null) {
        val count = phone?.size ?: rows.size
        if (count == 0) item { SettingsLine("没有找到歌曲", enabled = false) }
        items(count) { index ->
            val track = phone?.get(index) ?: remember(rows, index) {
                val song = rows[index]
                Track(song.id, song.title, song.artist, song.album, artwork = song.artwork.ifBlank { null },
                    duration = song.durationMs)
            }
            fun play(mode: String) = send {
                val all = mode == "play"
                if (phone != null) client.playTracksOnTv(if (all) phone else listOf(track), if (all) index else 0, mode, tv)
                else client.playWireTracksOnTv(if (all) rows else listOf(rows[index]), if (all) index else 0, mode)
            }
            TrackRow(track, model, play = { play("play") }, externalMenu = { menu ->
                CodaMenu(menu, track.title) {
                    CodaMenuItem("在${tv.tvName}播放") { menu.dismiss(); play("play") }
                    CodaMenuItem("下一首播放") { menu.dismiss(); play("next") }
                    CodaMenuItem("加入待播队列") { menu.dismiss(); play("append") }
                }
            })
        }
    }
    fun LazyListScope.entries(rows: List<TvRemoteWireEntry>) {
        items(rows) { entry ->
            SettingsLine(entry.title, subtitle = entry.subtitle.ifBlank { entry.providerLabel },
                kind = SettingsRowKind.Page, trailing = {
                    IconButton({ send { client.playCollectionOnTv("collection", entry = entry.rawJson) } }) {
                        Icon(PlayerIcons.Play, "播放${entry.title}")
                    }
                }) { collection = TvCollection(entry.title, "collection", entry = entry) }
        }
    }
    val result = search
    val overview = library
    LazyColumn(Modifier.fillMaxSize().imePadding(), state = list,
        contentPadding = PaddingValues(start = catalogInset(wide), end = catalogInset(wide),
            top = if (wide) TabletTopClearance else 0.dp, bottom = bottom + 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            PageTitle(current?.title ?: tab.title, root = !wide) {
                IconButton(back) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, if (current == null) "返回本机" else "返回") }
                IconButton({ retry++ }) { Icon(Icons.Default.Refresh, "刷新") }
            }
            CodaSegmentedControl(listOf("本机", tv.tvName), 1, "内容来源") { if (it == 0) local() }
        }
        if (current == null && explore) item {
            SearchField(edit, { edit = it }, "搜索${tv.tvName}的歌曲、歌单和专辑", {
                focus.clearFocus()
                query = edit.trim()
                kind = 0
                search = null
                retry++
            })
        }
        when {
            !connected -> item { SettingsLine("正在连接${tv.tvName}…", enabled = false) }
            loading -> item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
            failure != null -> item { SettingsLine("重新加载", subtitle = failure, accent = true) { retry++ } }
            current != null -> {
                val localRows = phoneSongs
                val wireRows = songs.orEmpty()
                if (!localRows.isNullOrEmpty() || wireRows.isNotEmpty()) item {
                    SettingsLine("全部在电视播放", icon = PlayerIcons.Play, accent = true) {
                        send {
                            if (localRows != null) client.playTracksOnTv(localRows, targetTv = tv)
                            else client.playWireTracksOnTv(wireRows)
                        }
                    }
                }
                tracks(wireRows, localRows)
            }
            explore && result != null -> {
                item { CodaSegmentedControl(listOf("歌曲", "歌单", "专辑"), kind, "搜索类型") { kind = it } }
                if (kind == 0) tracks(result.songs)
                else {
                    val matches = if (kind == 1) result.playlists else result.albums
                    if (matches.isEmpty()) item { SettingsLine("未找到匹配内容", enabled = false) }
                    entries(matches)
                }
            }
            !explore && overview != null -> {
                item {
                    SettingsSection("电视音乐库") {
                        fun open(title: String, type: String, provider: String? = null) {
                            collection = TvCollection(title, type, provider)
                        }
                        overview.dailyProviders.forEach { (id, name) ->
                            SettingsLine("$name · 每日推荐", kind = SettingsRowKind.Page) { open("每日推荐", "daily", id) }
                            SettingsDivider()
                        }
                        SettingsLine("收藏", overview.favoritesCount.toString(), kind = SettingsRowKind.Page) { open("收藏", "favorites") }
                        SettingsDivider()
                        SettingsLine("最近播放", overview.historyCount.toString(), kind = SettingsRowKind.Page) { open("最近播放", "history") }
                        if (overview.downloadsCount > 0) {
                            SettingsDivider()
                            SettingsLine("已下载", overview.downloadsCount.toString(), kind = SettingsRowKind.Page) { open("已下载", "downloads") }
                        }
                        if (overview.hasLocal) {
                            SettingsDivider()
                            SettingsLine("本地音乐", kind = SettingsRowKind.Page) { open("本地音乐", "local") }
                        }
                    }
                }
                overview.playlistGroups.forEach { group ->
                    item { SectionTitle(group.providerLabel) }
                    entries(group.items)
                }
                item {
                    val downloaded by model.downloadManager.downloaded.collectAsState()
                    SettingsSection("从本机投播") {
                        SettingsLine("收藏", kind = SettingsRowKind.Page) { collection = TvCollection("本机收藏", "phone", phoneTracks = model.favorites) }
                        SettingsDivider()
                        SettingsLine("最近播放", kind = SettingsRowKind.Page) { collection = TvCollection("本机最近播放", "phone", phoneTracks = model.history) }
                        if (downloaded.isNotEmpty()) {
                            SettingsDivider()
                            SettingsLine("已下载", subtitle = "使用在线音源", kind = SettingsRowKind.Page) {
                                collection = TvCollection("本机下载", "phone", phoneTracks = downloaded.map { it.track })
                            }
                        }
                    }
                }
                items(model.musicAccounts.providers.flatMap { model.profilePlaylists(it) }) { playlist ->
                    SettingsLine(playlist.title, subtitle = playlist.subtitle, kind = SettingsRowKind.Page) {
                        collection = TvCollection(playlist.title, "phone", playlist = playlist)
                    }
                }
                if (overview.history.isNotEmpty()) {
                    item { SectionTitle("电视最近播放") }
                    tracks(overview.history)
                }
            }
        }
    }
}
