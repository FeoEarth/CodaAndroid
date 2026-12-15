// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

private fun MusicProvider.canStartHeartbeat() =
    PluginHub.supports(this, "recommendations@1", "getIntelligenceList") &&
        PluginHub.supports(this, "library@1", "getLikedSongs")

private fun MusicProvider.hasStationShelf() = scriptPlatform()?.let {
    it.has("explore@1", "getSectionItems") && ScriptDiscovery(it).shelves(false).any { shelf -> shelf.key == "电台" }
} == true

internal fun carMenu(parent: String, access: CarAccess, now: Track? = null, radio: RadioMode? = null, playing: Boolean = false): List<CarRow> {
    val signed = access.accounts.keys
    fun browse(member: String) = access.providers.any { PluginHub.supports(it, "coda.browse@1", member) }
    val charts = access.providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }
    return buildList {
        fun folder(key: String, title: String, group: String? = null) {
            add(CarRow("auto/$key", title, group = group))
        }
        fun daily() {
            for (provider in signed) if (provider.supportsDailySongs()) {
                add(CarRow("auto/daily-${provider.name}", aggregateDailyTitle(provider), provider.label, group = "每日推荐"))
            }
        }
        when (parent) {
            CAR_HOME -> {
                daily()
                if (signed.any { it.playsAggregateRadio() }) folder("radio", "私人漫游")
                for (p in signed.filter { it.canStartHeartbeat() }) {
                    add(CarRow("auto/heartbeat-${p.sourceId}", "心动模式", p.label, playable = true))
                }
                if (signed.any { PluginHub.supports(it, "coda.browse@1", "getRadarPlaylists") }) folder("radar", "雷达歌单")
                if (access.providers.any { PluginHub.supports(it, "recommendations@1", "getRecommendedCollections") })
                    folder("recommended", "推荐歌单")
                if (browse("getNewAlbums")) folder("new", "新碟上架")
                if (browse("getTopArtists")) folder("artists", "推荐歌手")
                if (charts) folder("charts", "排行榜")
                folder("history", "最近播放")
                folder("downloads", "离线下载")
            }
            CAR_EXPLORE -> {
                if (browse("getHighQualityPlaylists")) folder("quality", "精品歌单")
                if (browse("getCategoryPlaylists")) {
                    folder("hot", "热门歌单")
                    folder("official", "官方歌单")
                    folder("chinese", "华语歌单")
                }
                if (charts) folder("charts", "排行榜")
                if (browse("getNewAlbums")) folder("new", "新碟上架")
                if (browse("getTopArtists")) folder("artists", "热门歌手")
                if (access.providers.any { it.hasStationShelf() }) folder("stations", "推荐电台")
                folder("local", "本地音乐")
            }
            CAR_RADIO -> {
                for (mode in RadioMode.entries) if (mode.provider in signed) {
                    val active = mode == radio
                    val label = when {
                        !active -> mode.title
                        playing -> "换一首"
                        else -> "继续漫游"
                    }
                    add(CarRow(mode.id(access), label, if (active) now?.title.orEmpty() else mode.provider.label,
                        if (active) now?.artwork else null, if (active) "正在漫游" else null, playable = true))
                }
            }
            CAR_MINE -> {
                folder("queue", "播放队列")
                if (now != null && now.playbackProvider in access.providers) {
                    val related = listOfNotNull(now.albumDestination()) + now.artistDestinations()
                    addAll(collectionPage(CAR_MINE, related, access).rows.map { it.copy(group = "正在播放") })
                }
                folder("favorites", "本地收藏")
                folder("history", "最近播放")
                folder("local", "本地音乐")
                folder("downloads", "离线下载")
                if (signed.any { MusicPlatformCapabilities.supports(it, PlatformCapability.UserPlaylists) }) {
                    folder("likes", "我喜欢的音乐")
                    folder("created", "创建的歌单")
                    folder("saved", "收藏的歌单")
                }
                if (signed.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Collections) }) {
                    folder("albums", "收藏的专辑")
                    folder("following", "关注的歌手")
                }
                if (signed.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud) }) folder("cloud", "音乐云盘")
                daily()
            }
        }
    }
}

internal fun carPermittedLists(access: CarAccess): Set<String> =
    listOf(CAR_HOME, CAR_MINE, CAR_EXPLORE).flatMap { carMenu(it, access) }.mapTo(hashSetOf(), CarRow::id)

internal fun authorizedDownloads(context: Context, scopes: List<String>): List<OfflineAudioRecord> {
    return OfflineStore.obtain(context).records(scopes).filter(OfflineAudioRecord::deviceOwned)
}

internal class CarCatalog(
    private val context: Context, private val library: Library, scope: CoroutineScope,
    private val access: () -> CarAccess, private val connected: () -> Boolean,
) {
    private data class Key(val access: CarAccess, val id: String)
    private val pages = CarCache<Key, CarPage>(scope)
    private val playlists = CarCache<Key, List<CatalogEntry>>(scope, capacity = 5)

    @Volatile private var verified: CarAccess? = null

    fun verify(state: CarAccess) {
        if (verified == state) return
        for ((provider, account) in state.accounts) {
            if (PlaybackStreams.accountRevision(provider) != account) {
                throw SecurityException("账号正在切换")
            }
        }
        if (access() != state) throw SecurityException()
        verified = state
    }

    fun clear() {
        verified = null
        pages.invalidate()
        playlists.invalidate()
    }

    fun changed(id: String) {
        pages.invalidate { it.id.startsWith(id) || it.id.startsWith("auto/search-") }
    }

    /** Each provider gets a separate timeout. A failed adapter doesn't hide another provider's results. */
    private suspend fun <T> merge(
        state: CarAccess, sources: List<MusicProvider>, load: suspend (MusicProvider) -> List<T>,
    ): List<List<T>> = coroutineScope {
        val results = sources.map { provider ->
            async(Dispatchers.IO) {
                val result = withTimeoutOrNull(6_000) {
                    runRequest {
                        check(access() == state)
                        load(provider)
                    }
                }
                if (result == null && CodaLogger.enabled()) {
                    CodaLogger.event(LogModule.AUTO, "catalog.provider.timeout", LogLevel.WARN)
                }
                result?.onFailure { logFailure(LogModule.AUTO, "catalog.provider", it, candidate = true) }?.getOrNull()
            }
        }.awaitAll()
        if (results.isNotEmpty() && results.all { it == null }) throw IOException("加载失败")
        results.filterNotNull()
    }

    private suspend fun personalPlaylists(state: CarAccess, provider: MusicProvider): List<CatalogEntry> {
        requireNotNull(state.uid(provider))
        return playlists.get(Key(state, provider.name), connected(), { emptyList() }) {
            check(state == access())
            provider.requirePlatform().library(CatalogKind.Playlists)
        }
    }

    private suspend fun entries(id: String, state: CarAccess): List<CatalogEntry> {
        val signed = state.accounts.keys.toList()
        val groups = when (id) {
            "auto/recommended" -> merge(state, state.providers.filter {
                PluginHub.supports(it, "recommendations@1", "getRecommendedCollections")
            }) { ScriptDiscovery(it.requirePlatform()).recommended() }
            "auto/radar" -> merge(state, signed.filter { PluginHub.supports(it, "coda.browse@1", "getRadarPlaylists") }) {
                it.requirePlatform().call("coda.browse@1", "getRadarPlaylists").scriptEntries(it)
            }
            "auto/stations" -> merge(state, state.providers.filter { it.hasStationShelf() }) {
                ScriptDiscovery(it.requirePlatform()).page("电台", null).entries
            }
            "auto/artists" -> merge(state, state.providers.filter { PluginHub.supports(it, "coda.browse@1", "getTopArtists") }) {
                ScriptDiscovery(it.requirePlatform()).page("热门歌手", null).entries
            }
            "auto/charts" -> merge(state, state.providers.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }, ::fetchProviderCharts)
            "auto/likes", "auto/created", "auto/saved" -> merge(state, signed.filter {
                MusicPlatformCapabilities.supports(it, PlatformCapability.UserPlaylists)
            }) { provider ->
                personalPlaylists(state, provider).filter {
                    when (id) {
                        "auto/likes" -> it.likedList
                        "auto/created" -> !it.likedList && it.owned
                        else -> !it.likedList && !it.owned
                    }
                }
            }
            "auto/albums", "auto/following" -> {
                val kind = if (id == "auto/albums") CatalogKind.Albums else CatalogKind.Artists
                merge(state, signed.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Collections) }) {
                    it.requirePlatform().library(kind)
                }
            }
            else -> throw IllegalArgumentException()
        }
        return interleaveCatalogEntries(groups)
    }

    private suspend fun discover(id: String, state: CarAccess, cursors: Map<MusicProvider, Long>): CarPage {
        val base = id.substringBefore('!')
        val sources = state.providers.filter { provider ->
            (cursors.isEmpty() || provider in cursors) &&
                PluginHub.supports(provider, "coda.browse@1", when (base) {
                    "auto/new" -> "getNewAlbums"
                    "auto/quality" -> "getHighQualityPlaylists"
                    else -> "getCategoryPlaylists"
                })
        }
        val pages = merge(state, sources) { provider ->
            val offset = cursors[provider] ?: 0L
            val page = provider.requirePlatform().let { adapter ->
                val category = when (base) {
                    "auto/new" -> "新碟"
                    "auto/quality" -> "精品歌单"
                    "auto/hot" -> "全部"
                    "auto/official" -> "官方"
                    "auto/chinese" -> "华语"
                    else -> throw IllegalArgumentException()
                }
                ScriptDiscovery(adapter).page(category, offset.toString())
            }
            listOf(provider to page)
        }.flatten()
        return collectionPage(id, interleaveCatalogEntries(pages.map { it.second.entries }), state).more(id,
            pages.mapNotNull { (provider, result) -> result.next?.toLongOrNull()?.let { provider to it } })
    }

    private fun downloads(state: CarAccess): List<CarSong> {
        val stored = OfflineStore.obtain(context).allRecords().map { it.scope }.filter(OfflineScope::isPlatformFile)
        return authorizedDownloads(context, (state.scopes + stored).distinct())
        .filter { state.permits(it.track, it.scope) }
        .map { CarSong(it.track, intent = PlaybackIntent.Download, download = it.scope) }
    }
    private val localBrowser by lazy { LocalMediaBrowser(library, context.localMusic) }

    fun localCount() = localBrowser.searchCount("")

    /** Selection still resolves the complete list, but opening a 50k-song library should
     * deserialize only the requested page. Queries use the same playable-only sort order. */
    fun localRows(parent: String, page: Int, size: Int, state: CarAccess) =
        carLocalSlice(parent, page, size, localCount(), state) { offset, limit ->
            context.localMusic.index.page(LocalQuery(), offset, limit, playableOnly = true).songs.map(LocalSong::track)
        }

    private fun local(key: String, state: CarAccess, query: String = ""): List<CarSong> {
        val tracks = if (key == Library.LOCAL) localBrowser.songs(query)
            else context.localMusic.resolve(library.tracks(key))
        return tracks.filter(state::permits).map { CarSong(it) }
    }

    private suspend fun load(id: String, state: CarAccess, entry: CatalogEntry?): CarPage {
        check(state == access())
        fun tracks(items: List<Track>, source: Long = 0) =
            songPage(id, items.filter(state::permits).map { CarSong(it, source) }, state)
        if (entry != null) {
            require(entry.provider in state.providers)
            val source = if (entry.kind == CatalogKind.Playlists) entry.id else 0
            return tracks(detailsFor(entry).tracks, source)
        }
        val base = id.substringBefore('!')
        val cursors = carCursors(id, state)
        parseCarSearch(base)?.let { (query, kind) -> return search(id, query, kind, state, cursors) }
        if (base in setOf("auto/new", "auto/quality", "auto/hot", "auto/official", "auto/chinese")) {
            return discover(id, state, cursors)
        }
        return when {
            id.startsWith("auto/daily-") -> {
                val provider = MusicProvider.valueOf(id.substringAfter('-'))
                require(provider in state.accounts && provider.supportsDailySongs())
                tracks(ScriptDiscovery(provider.requirePlatform()).daily())
            }
            id == CAR_RECENT -> {
                val local = local(Library.HISTORY, state)
                val recent = runRequest {
                    merge(state, state.accounts.keys.filter { it.hasOnlineHistory }) {
                        it.requirePlatform().listening(ListeningPeriod.Recent)
                    }
                }.getOrElse { if (local.isEmpty()) throw it else emptyList() }.flatten()
                tracks((local.map(CarSong::track) + recent.sortedByDescending { it.playedAtMillis }.map { it.track }).distinctBy(Track::id))
            }
            id == "auto/cloud" -> tracks(merge(state, state.accounts.keys.filter {
                MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud)
            }) {
                    it.requirePlatform().cloud().files.mapNotNull(ScriptCloudItem::track)
            }.flatten())
            else -> collectionPage(id, entries(id, state), state)
        }
    }

    suspend fun page(id: String, state: CarAccess, entry: CatalogEntry? = null): CarPage {
        val base = id.substringBefore('!')
        require(entry != null || base in carPermittedLists(state) || parseCarSearch(base) != null)
        if (entry == null && '!' in id) carCursors(id, state)
        return when (id) {
            CAR_FAVORITES, CAR_LOCAL -> pages.get(Key(state, id)) {
                val key = if (id == CAR_LOCAL) Library.LOCAL else Library.FAVORITES
                songPage(id, local(key, state), state)
            }
            CAR_DOWNLOADS -> songPage(id, downloads(state), state)
            else -> {
                val online = connected()
                val key = Key(state, id)
                pages.get(key, online, { fallback(id, state) }) { load(id, state, entry) }
            }
        }
    }

    private suspend fun fallback(id: String, state: CarAccess): CarPage {
        parseCarSearch(id)?.let { (query, kind) ->
            // Keep offline search snapshots distinct: reconnect must still query online providers.
            return offlineSearch(query, kind, state)
        }
        return when {
            id == CAR_RECENT -> songPage(id, local(Library.HISTORY, state), state)
            else -> throw IOException("网络不可用")
        }
    }

    private suspend fun offlineSearch(query: String, kind: CatalogKind, state: CarAccess): CarPage {
        val key = Key(state, "${carSearchId(query, kind)}/offline")
        return pages.get(key) { localSearch(query, kind, state) }
    }

    /** A precise local recording need not wait for all providers to finish their search.
     * The normal search snapshot remains independent and may include additional versions. */
    suspend fun localRecording(request: MediaQuery, state: CarAccess): CarSong? {
        if (request.kind != CatalogKind.Songs || request.shuffle || request.searchTerm.isBlank()) return null
        return offlineSearch(request.searchTerm, request.kind, state).songs.firstOrNull { song ->
            (song.download != null || song.track.localUri != null) &&
                song.track.title.equals(request.searchTerm, true) && request.matches(song.track)
        }
    }

    private fun localSearch(query: String, kind: CatalogKind, state: CarAccess): CarPage {
        if (kind == CatalogKind.Playlists) return CarPage(emptyList())
        val sources = downloads(state) + local(Library.LOCAL, state, query) + local(Library.FAVORITES, state) + local(Library.HISTORY, state)
        val terms = query.split(' ')
        val matches = sources.filter { item ->
            val track = item.track
            when (kind) {
                CatalogKind.Albums -> track.album.contains(query, true)
                CatalogKind.Artists -> track.artist.contains(query, true)
                CatalogKind.Playlists -> false
                CatalogKind.Songs -> terms.all { term ->
                    listOf(track.title, track.artist, track.album).any { it.contains(term, true) }
                }
            }
        }.distinctBy { it.track.id }
        return songPage(carSearchId(query, kind), matches, state, playAll = false)
    }

    private suspend fun search(
        id: String, query: String, kind: CatalogKind, state: CarAccess, cursors: Map<MusicProvider, Long>,
    ): CarPage {
        val local = if (cursors.isEmpty()) offlineSearch(query, kind, state) else CarPage(emptyList())
        val sources = state.providers.filter { cursors.isEmpty() || it in cursors }
        val results = runRequest {
            merge(state, sources) { listOf(it to fetchSearchPage(it, query, kind, cursors[it]?.toInt())) }.flatten()
        }.getOrElse { if (local.songs.isEmpty()) throw it else return local }
        val next = results.mapNotNull { (provider, data) ->
            data.nextOffset?.takeIf { it > 0 && (data.entries.isNotEmpty() || data.tracks.isNotEmpty()) }
                ?.let { provider to it.toLong() }
        }
        if (kind != CatalogKind.Songs) {
            val entries = interleaveCatalogEntries(results.map { it.second.entries })
            return if (entries.isEmpty()) local else collectionPage(id, entries, state).more(id, next)
        }
        val groups = SearchGroups(state.providers, SearchIdentity::song, { it.fee == 0 })
        groups.append(results.flatMap { (provider, result) ->
            result.tracks.filter(state::permits).mapIndexed { rank, track -> SearchGroups.Hit(provider, track, rank) }
        })
        val remote = groups.results.map { (track, versions) ->
            playbackVersions.remember(track, versions, aggregate = true)
            CarSong(track, intent = PlaybackIntent.Aggregate)
        }
        val songs = (local.songs + remote).distinctBy { it.track.id }.sortedByDescending { it.track.title.equals(query, true) }
        val categories = if (cursors.isNotEmpty() || sources.isEmpty()) emptyList() else CatalogKind.entries.filterNot { it == CatalogKind.Songs }.map {
            CarRow(carSearchId(query, it), "搜索${it.label}", query)
        }
        return songPage(id, songs, state, playAll = false, extra = categories).more(id, next)
    }

    suspend fun heartbeat(state: CarAccess, provider: MusicProvider): List<CarSong> {
        require(provider in state.accounts && provider.canStartHeartbeat())
        val adapter = provider.requirePlatform()
        val liked = adapter.library(CatalogKind.Playlists).firstOrNull { it.likedList }
        val seed = adapter.call("library@1", "getLikedSongs").scriptTracks(provider).randomOrNull()
            ?: throw IOException("还没有喜欢的歌曲")
        return ScriptDiscovery(adapter).intelligence(seed, liked).map { CarSong(it) }
    }
}
