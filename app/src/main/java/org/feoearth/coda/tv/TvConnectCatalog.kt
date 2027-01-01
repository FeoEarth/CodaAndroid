// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cohesive TV Connect catalog & cast gateway:
 * - Searches TV's enabled music plugins and local library on behalf of Phone Remote / Web UI.
 * - Exposes TV's music library (Daily, Favorites, History, Downloads, Local, Platform Playlists).
 * - Resolves playlist / album / artist collections and safely sanitizes remotely cast tracks.
 */
internal object TvConnectCatalog {
    private const val MAX_SEARCH_SONGS = 30
    private const val MAX_SEARCH_ENTRIES = 16
    private const val MAX_COLLECTION_TRACKS = 200
    private const val MAX_CAST_TRACKS = 200

    fun trackToWireJson(track: Track): JSONObject =
        track.toJson().put("providerLabel", track.libraryProvider?.label ?: if (track.localUri != null) "本地音乐" else "Coda")

    fun entryToWireJson(entry: CatalogEntry): JSONObject = JSONObject()
        .put("id", entry.id)
        .put("title", entry.title)
        .put("subtitle", entry.subtitle)
        .put("artwork", entry.artwork ?: "")
        .put("kind", entry.kind.name)
        .put("provider", entry.provider.sourceId)
        .put("providerLabel", entry.provider.label)
        .put("providerSource", entry.providerSource)
        .put("remoteKey", entry.remoteKey ?: JSONObject.NULL)
        .put("remoteId", entry.remoteId ?: JSONObject.NULL)
        .put("opaqueData", entry.opaqueData ?: JSONObject.NULL)
        .put("owned", entry.owned)
        .put("likedList", entry.likedList)
        .put("isChart", entry.isChart)
        .put("trackCount", entry.trackCount)
        .put("creatorName", entry.creatorName ?: JSONObject.NULL)

    fun entryFromWireJson(json: JSONObject): CatalogEntry? {
        val providerId = json.optString("provider", "").trim()
        if (providerId.isEmpty()) return null
        val kindName = json.optString("kind", CatalogKind.Playlists.name)
        val kind = CatalogKind.entries.firstOrNull { it.name.equals(kindName, ignoreCase = true) } ?: CatalogKind.Playlists
        return CatalogEntry(
            id = json.optLong("id", 0L),
            title = json.optString("title", ""),
            subtitle = json.optString("subtitle", ""),
            artwork = json.optString("artwork", "").ifBlank { null },
            kind = kind,
            provider = MusicProvider.of(providerId),
            providerSource = json.optInt("providerSource", 0),
            remoteKey = if (json.isNull("remoteKey")) null else json.optString("remoteKey", "").ifBlank { null },
            owned = json.optBoolean("owned", false),
            likedList = json.optBoolean("likedList", false),
            isChart = json.optBoolean("isChart", false),
            trackCount = json.optInt("trackCount", -1),
            remoteId = if (json.isNull("remoteId")) null else json.optString("remoteId", "").ifBlank { null },
            opaqueData = if (json.isNull("opaqueData")) null else json.optString("opaqueData", "").ifBlank { null },
            creatorName = if (json.isNull("creatorName")) null else json.optString("creatorName", "").ifBlank { null },
        )
    }

    /**
     * Parses a Track pushed from Phone Remote or Web UI while preventing untrusted localUri injection.
     * Local URIs are only allowed if that exact track ID exists in this TV's own local music index.
     */
    fun sanitizeRemoteTrack(app: Context, json: JSONObject): Track? {
        val parsed = runCatching { Track.fromJson(json) }.getOrNull() ?: return null
        if (parsed.id.isBlank()) return null
        if (parsed.localUri == null) return parsed
        val verifiedLocal = runCatching {
            (app.applicationContext as? CodaApplication)?.music?.index?.find(parsed.id, visibleOnly = true)?.track
        }.getOrNull()
        return verifiedLocal ?: parsed.copy(localUri = null, localInfo = null)
    }

    fun search(
        app: Context,
        model: CodaModel?,
        query: String,
        providerId: String? = null,
        kindFilter: String? = null,
    ): JSONObject {
        val clean = query.trim()
        val result = JSONObject().put("ok", true).put("query", clean)
        val providersArr = JSONArray()
        val activeProviders = model?.musicAccounts?.searchProviders.orEmpty()
        activeProviders.forEach { p ->
            providersArr.put(JSONObject().put("id", p.sourceId).put("label", p.label))
        }
        result.put("providers", providersArr)
        if (clean.isEmpty()) {
            return result.put("songs", JSONArray()).put("playlists", JSONArray()).put("albums", JSONArray())
        }

        val targetProviders = if (!providerId.isNullOrBlank() && providerId != "all" && providerId != "local") {
            activeProviders.filter { it.sourceId == providerId }
        } else {
            activeProviders
        }

        val wantSongs = kindFilter.isNullOrBlank() || kindFilter == "all" || kindFilter == "songs"
        val wantPlaylists = kindFilter.isNullOrBlank() || kindFilter == "all" || kindFilter == "playlists"
        val wantAlbums = kindFilter.isNullOrBlank() || kindFilter == "all" || kindFilter == "albums"

        val songs = mutableListOf<Track>()
        val playlists = mutableListOf<CatalogEntry>()
        val albums = mutableListOf<CatalogEntry>()

        if (wantSongs && (providerId.isNullOrBlank() || providerId == "all" || providerId == "local")) {
            runCatching {
                (app.applicationContext as? CodaApplication)?.music?.index
                    ?.page(LocalQuery(search = clean), 0, 12, playableOnly = true)
                    ?.songs?.map { it.track }
            }.getOrNull()?.let { songs += it }
        }

        if (providerId != "local" && targetProviders.isNotEmpty()) {
            val perProviderSongLimit = if (targetProviders.size <= 1) MAX_SEARCH_SONGS else 14
            val perProviderEntryLimit = if (targetProviders.size <= 1) MAX_SEARCH_ENTRIES else 8
            val fetched = runBlocking(Dispatchers.IO) {
                targetProviders.map { provider ->
                    async {
                        withTimeoutOrNull(8_000L) {
                            val adapter = provider.scriptPlatform()
                                ?: return@withTimeoutOrNull Triple(emptyList<Track>(), emptyList<CatalogEntry>(), emptyList<CatalogEntry>())
                            val s = async {
                                if (wantSongs && adapter.has("search@1", "searchSongs")) {
                                    runCatching { adapter.search(clean, CatalogKind.Songs, perProviderSongLimit, 0).tracks }.getOrDefault(emptyList())
                                } else emptyList()
                            }
                            val p = async {
                                if (wantPlaylists && adapter.has("search@1", "searchPlaylists")) {
                                    runCatching { adapter.search(clean, CatalogKind.Playlists, perProviderEntryLimit, 0).entries }.getOrDefault(emptyList())
                                } else emptyList()
                            }
                            val a = async {
                                if (wantAlbums && adapter.has("search@1", "searchAlbums")) {
                                    runCatching { adapter.search(clean, CatalogKind.Albums, perProviderEntryLimit, 0).entries }.getOrDefault(emptyList())
                                } else emptyList()
                            }
                            Triple(s.await(), p.await(), a.await())
                        }
                    }
                }.mapNotNull { it.await() }
            }
            for ((s, p, a) in fetched) {
                songs += s
                playlists += p
                albums += a
            }
        }

        val songsArr = JSONArray()
        songs.distinctBy { it.id }.take(MAX_SEARCH_SONGS).forEach { songsArr.put(trackToWireJson(it)) }

        val playlistsArr = JSONArray()
        playlists.distinctBy { it.searchKey() }.take(MAX_SEARCH_ENTRIES).forEach { playlistsArr.put(entryToWireJson(it)) }

        val albumsArr = JSONArray()
        albums.distinctBy { it.searchKey() }.take(MAX_SEARCH_ENTRIES).forEach { albumsArr.put(entryToWireJson(it)) }

        return result
            .put("songs", songsArr)
            .put("playlists", playlistsArr)
            .put("albums", albumsArr)
    }

    suspend fun libraryOverview(app: Context, model: CodaModel?, refresh: Boolean, offset: Int): JSONObject {
        val playlists = loadTvPlaylists(model, refresh, offset)
        val (favorites, history, ready) = withContext(Dispatchers.Main.immediate) {
            Triple(model?.favorites.orEmpty(), model?.history.orEmpty(),
                model != null && model.musicAccounts.initialized && model.localLibraryLoaded)
        }
        val downloads = runCatching { model?.downloadManager?.downloaded?.value.orEmpty() }.getOrDefault(emptyList())
        val localCount = runCatching {
            (app.applicationContext as? CodaApplication)?.music?.index
                ?.page(LocalQuery(), 0, 1, playableOnly = true)?.songs?.size ?: 0
        }.getOrDefault(0)

        val providers = model?.musicAccounts?.providers.orEmpty()
        val dailyProviders = JSONArray()
        val playlistGroups = JSONArray()
        val errors = JSONArray()

        for (provider in providers) {
            if (PluginHub.supports(provider, "recommendations@1", "getDailySongs")) {
                dailyProviders.put(JSONObject().put("id", provider.sourceId).put("label", provider.label))
            }
        }
        for (page in playlists) {
            if (page.failed) errors.put(page.provider.label)
            if (page.entries.isEmpty()) continue
            val items = JSONArray()
            page.entries.forEach { items.put(entryToWireJson(it)) }
            playlistGroups.put(
                JSONObject()
                    .put("providerId", page.provider.sourceId)
                    .put("providerLabel", page.provider.label)
                    .put("items", items),
            )
        }

        val favPreview = JSONArray()
        favorites.take(30).forEach { favPreview.put(trackToWireJson(it)) }
        val histPreview = JSONArray()
        history.take(30).forEach { histPreview.put(trackToWireJson(it)) }

        return JSONObject()
            .put("ok", true)
            .put(
                "counts",
                JSONObject()
                    .put("favorites", favorites.size)
                    .put("history", history.size)
                    .put("downloads", downloads.size)
                    .put("hasLocal", localCount > 0),
            )
            .put("dailyProviders", dailyProviders)
            .put("playlistGroups", playlistGroups)
            .put("playlistsLoading", !ready || playlists.any { it.loading })
            .put("playlistErrors", errors)
            .put("playlistSources", playlists.size)
            .put("nextPlaylistOffset", if (playlists.any { it.hasMore }) offset + TV_PLAYLIST_PAGE_SIZE else JSONObject.NULL)
            .put("favorites", favPreview)
            .put("history", histPreview)
    }

    fun resolveCollection(app: Context, model: CodaModel?, req: JSONObject): JSONObject {
        val type = req.optString("type", "").trim().lowercase()
        var title = req.optString("title", "")
        var subtitle = ""
        var artwork = ""
        val tracks: List<Track> = when (type) {
            "favorites" -> {
                title = title.ifBlank { "本地收藏" }
                model?.favorites.orEmpty()
            }
            "history" -> {
                title = title.ifBlank { "最近播放" }
                model?.history.orEmpty()
            }
            "downloads" -> {
                title = title.ifBlank { "我的下载" }
                runCatching { model?.downloadManager?.downloaded?.value.orEmpty().map { it.track } }.getOrDefault(emptyList())
            }
            "local" -> {
                title = title.ifBlank { "本地音乐" }
                runCatching {
                    (app.applicationContext as? CodaApplication)?.music?.index
                        ?.page(LocalQuery(), 0, MAX_COLLECTION_TRACKS, playableOnly = true)
                        ?.songs?.map { it.track }.orEmpty()
                }.getOrDefault(emptyList())
            }
            "daily" -> {
                val pid = req.optString("providerId", "").trim()
                val provider = model?.musicAccounts?.providers?.firstOrNull { it.sourceId == pid }
                    ?: model?.musicAccounts?.providers?.firstOrNull { PluginHub.supports(it, "recommendations@1", "getDailySongs") }
                if (provider == null) {
                    emptyList()
                } else {
                    title = title.ifBlank { "${provider.label} · 每日推荐" }
                    val cached = model?.aggregateHome?.dailyFor(provider)?.tracks.orEmpty()
                    if (cached.isNotEmpty()) cached
                    else runCatching {
                        provider.scriptPlatform()?.call("recommendations@1", "getDailySongs")
                            ?.checkedScriptRows()?.scriptTracks(provider).orEmpty()
                    }.getOrDefault(emptyList())
                }
            }
            "collection" -> {
                fun failed() = JSONObject().put("ok", false).put("error", "无法加载曲目，请检查电视端的平台连接后重试")
                val entry = req.optJSONObject("entry")?.let(::entryFromWireJson) ?: return failed()
                title = title.ifBlank { entry.title }
                subtitle = entry.subtitle
                artwork = entry.artwork.orEmpty()
                val adapter = entry.provider.scriptPlatform() ?: return failed()
                try {
                    if (entry.kind == CatalogKind.Artists) {
                        adapter.artistTracks(entry, 0).tracks
                    } else {
                        val details = adapter.details(entry)
                        if (!details.title.isNullOrBlank()) title = details.title
                        if (!details.subtitle.isNullOrBlank()) subtitle = details.subtitle
                        if (!details.artwork.isNullOrBlank()) artwork = details.artwork
                        details.tracks
                    }
                } catch (_: Exception) {
                    return failed()
                }
            }
            else -> emptyList()
        }

        val arr = JSONArray()
        tracks.take(MAX_COLLECTION_TRACKS).forEach { arr.put(trackToWireJson(it)) }
        return JSONObject()
            .put("ok", true)
            .put("type", type)
            .put("title", title)
            .put("subtitle", subtitle)
            .put("artwork", artwork)
            .put("tracks", arr)
    }

    fun resolvePlayPayload(app: Context, model: CodaModel?, body: JSONObject): Pair<List<Track>, Int> {
        val index = body.optInt("index", 0).coerceAtLeast(0)
        body.optJSONArray("tracks")?.let { arr ->
            val list = buildList {
                for (i in 0 until minOf(arr.length(), MAX_CAST_TRACKS)) {
                    val obj = arr.optJSONObject(i) ?: continue
                    sanitizeRemoteTrack(app, obj)?.let(::add)
                }
            }
            if (list.isNotEmpty()) return list to index.coerceIn(0, list.lastIndex)
        }
        body.optJSONObject("track")?.let { obj ->
            sanitizeRemoteTrack(app, obj)?.let { return listOf(it) to 0 }
        }
        body.optJSONObject("collection")?.let { colReq ->
            val resolved = resolveCollection(app, model, colReq)
            val arr = resolved.optJSONArray("tracks")
            if (arr != null) {
                val list = buildList {
                    for (i in 0 until minOf(arr.length(), MAX_CAST_TRACKS)) {
                        val obj = arr.optJSONObject(i) ?: continue
                        sanitizeRemoteTrack(app, obj)?.let(::add)
                    }
                }
                if (list.isNotEmpty()) return list to index.coerceIn(0, list.lastIndex)
            }
        }
        return emptyList<Track>() to 0
    }
}
