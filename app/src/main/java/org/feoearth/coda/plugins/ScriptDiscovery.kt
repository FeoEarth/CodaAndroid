// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject

// Only an explicit guest rejection is sticky. Public operations on the same provider stay available.
internal fun Throwable?.guestLoginRequired(account: String?): Boolean =
    account == null && this is PluginFailure && code == "auth-required"

internal inline fun <T> homeRequest(block: () -> T): Result<T> =
    runRequest(block).onFailure {
        if (it.pluginCancelled()) throw kotlinx.coroutines.CancellationException("Home cancelled").apply { initCause(it) }
    }

internal data class ScriptShelf(val key: String, val title: String)
internal data class ScriptBlock(val slot: String, val title: String, val state: DiscoveryState)

// The schema can rule out the entire atomic feed or just the playlist slot.
// Undeclared slots have no restriction, including on older format-1 plugins.
internal data class HomeLoginRequirements(val feed: Boolean, val playlists: Boolean)

internal fun homeLoginRequirements(schema: JSONObject?, signedIn: Boolean): HomeLoginRequirements {
    val blocks = schema?.opt("blocks").scriptItems()
    val playlists = blocks.filter { it.string("slot") == "playlists" }
    fun locked(rows: List<JSONObject>) = !signedIn && rows.isNotEmpty() && rows.all { it.opt("requiresLogin") == true }
    return HomeLoginRequirements(locked(blocks), locked(playlists))
}

// Some plugins omit individual slots when one of their parallel requests
// fails. Keep that slot without discarding successful siblings.
internal fun scriptHomeBlocks(schema: JSONObject?, body: JSONObject?, initial: ProviderHomeData, retrySlots: Set<String>? = null): List<ScriptBlock> {
    val previous = initial.blocks.associateBy { it.slot }
    return schema?.opt("blocks").scriptItems().mapNotNull { block ->
        val slot = block.string("slot") ?: return@mapNotNull null
        if (!initial.isSignedIn && block.optBoolean("requiresLogin")) return@mapNotNull null
        // getHomeFeed is atomic in format 1. Ignore sibling values on a targeted retry.
        if (retrySlots != null && slot !in retrySlots) return@mapNotNull previous[slot]
        val value = body?.opt(slot)
        if (value == null && body != null && block.optBoolean("optional") && slot !in previous)
            return@mapNotNull null
        val state = homeRequest {
            val rows = value.checkedScriptRows()
            if (block.string("layout") == "songs") DiscoveryState(tracks = rows.scriptTracks(initial.provider))
            else DiscoveryState(entries = rows.scriptEntries(initial.provider))
        }.getOrElse {
            val cached = previous[slot]?.state ?: DiscoveryState()
            if (cached.awaitingLogin) cached else cached.copy(error = "加载失败", loading = false)
        }
        ScriptBlock(slot, block.text("title") ?: slot, state)
    }
}

/** Coda 0.1.6 HomeDiscoveryModel fills missing song slots through the same
 * provider. An explicit, successfully returned empty list stays empty. */
internal suspend fun fillScriptHomeSongs(
    home: ProviderHomeData, region: Int, scheduler: HomeRequestScheduler = HomeRequestScheduler(), songs: (Int) -> List<Track>,
): ProviderHomeData = coroutineScope {
    val areas = buildMap {
        if (home.blocks.any { it.slot == "trending" && it.state.error != null }) put("trending", listOf(0))
        if (home.blocks.any { it.slot == "regional" && (it.state.error != null || region != 0) }) {
            put("regional", if (region != 0) listOf(region) else listOf(7, 96, 8, 16))
        }
    }
    if (areas.isEmpty()) return@coroutineScope home
    val responses = areas.values.flatten().distinct().associateWith { area ->
        async { homeRequest { scheduler.request { songs(area) } } }
    }
    val feeds = home.feeds.toMutableMap()
    val blocks = home.blocks.map { block ->
        val requested = areas[block.slot] ?: return@map block
        val results = requested.map { responses.getValue(it).await() }
        val groups = results.mapNotNull { it.getOrNull() }
        val key = when {
            block.slot == "trending" -> DiscoveryFeed.Trending
            region != 0 -> DiscoveryFeed.RegionalSelection
            else -> DiscoveryFeed.Regional
        }
        val state = when {
            groups.isNotEmpty() -> DiscoveryState(tracks = interleave(groups, emptySet(), limit = 100))
            results.all { it.exceptionOrNull().guestLoginRequired(home.accountId) } ->
                (feeds[key] ?: block.state).copy(loading = false, error = null, awaitingLogin = true)
            else -> (feeds[key] ?: block.state).copy(loading = false, error = "加载失败",
                failureCode = results.firstNotNullOfOrNull { it.exceptionOrNull().homeCode })
        }
        feeds[key] = state
        block.copy(state = state)
    }
    home.copy(feeds = feeds, blocks = blocks)
}

// Explicit module lists control visibility. Older registrations may expose only the member pair.
internal fun hasListeningScenes(schema: JSONObject?, hasList: Boolean, hasFeed: Boolean): Boolean =
    hasList && hasFeed && (schema?.has("modules") != true || "scenes" in schema.opt("modules").scriptStrings())

internal fun ScriptPlatformAdapter.supportsScenes() = hasListeningScenes(metadata("coda.home@1"),
    has("coda.home@1", "getListeningScenes"), has("coda.home@1", "getSceneFeed"))

internal fun ListeningScene.toSceneJson() = JSONObject().put("title", title).put("mode", mode)
    .put("sceneId", id ?: JSONObject.NULL)

internal fun parseListeningScenes(raw: Any?): List<ListeningScene> {
    val rows = raw as? JSONArray ?: (raw as? JSONObject)?.optJSONArray("items")
        ?: throw PluginFailure("invalid-response", "插件未返回听歌模式列表")
    val seen = mutableSetOf<String>()
    val modes = rows.objects().asSequence().mapNotNull { row ->
        val title = row.text("title")?.takeIf { it.length <= 128 } ?: return@mapNotNull null
        val mode = row.text("mode")?.takeIf { it.length <= 128 && it.none(Char::isISOControl) && seen.add(it) }
            ?: return@mapNotNull null
        ListeningScene(title, mode, row.string("sceneId")?.toIntOrNull())
    }.take(512).toList()
    if (rows.length() > 0 && modes.isEmpty()) throw PluginFailure("invalid-response", "插件未返回有效听歌模式")
    return modes
}

internal class ScriptDiscovery(private val adapter: ScriptPlatformAdapter) {
    private val provider get() = adapter.provider

    fun shelves(refresh: Boolean): List<ScriptShelf> {
        val list = if (refresh) adapter.optional("explore@1", "getShelves") else null
        val rows = (list ?: adapter.metadata("explore@1")?.opt("shelves")).scriptItems()
        return rows.mapNotNull { row ->
            ScriptShelf(row.string("id") ?: return@mapNotNull null, row.text("title") ?: return@mapNotNull null)
        }.ifEmpty {
            buildList {
                if (adapter.has("recommendations@1", "getRecommendedCollections")) add(ScriptShelf("推荐歌单", "推荐歌单"))
                if (adapter.has("coda.browse@1", "getCategoryPlaylists")) add(ScriptShelf("全部", "热门歌单"))
                if (adapter.has("coda.browse@1", "getHighQualityPlaylists")) add(ScriptShelf("精品歌单", "精品歌单"))
            }
        }
    }

    fun page(key: String, cursor: String?, limit: Int = 50): CatalogPage {
        val offset = cursor?.toIntOrNull() ?: 0
        val kind = when (key) {
            "新碟" -> CatalogKind.Albums
            "热门歌手" -> CatalogKind.Artists
            else -> CatalogKind.Playlists
        }
        val raw = when {
            kind == CatalogKind.Albums -> adapter.call("coda.browse@1", "getNewAlbums", limit, offset)
            kind == CatalogKind.Artists -> adapter.call("coda.browse@1", "getTopArtists", limit)
            adapter.has("explore@1", "getSectionItems") -> adapter.call("explore@1", "getSectionItems", key, offset, limit)
            key == "精品歌单" -> adapter.call("coda.browse@1", "getHighQualityPlaylists", "全部", limit, cursor?.toLongOrNull() ?: 0L)
            key == "推荐歌单" -> return CatalogPage(recommended(limit))
            else -> adapter.call("coda.browse@1", "getCategoryPlaylists", key, "hot", limit, offset)
        }
        val next = if (kind == CatalogKind.Artists || raw.pageOffset(offset, limit) == null) null
            else (raw as? JSONObject)?.string("before") ?: (offset + limit).toString()
        return CatalogPage(raw.checkedScriptRows().scriptEntries(provider, kind), next)
    }

    fun daily() = adapter.call("recommendations@1", "getDailySongs").checkedScriptRows().scriptTracks(provider)
    fun recommended(limit: Int = 30) = adapter.call("recommendations@1", "getRecommendedCollections", limit).checkedScriptRows().scriptEntries(provider)
    fun radio(guess: Boolean) = adapter.call("recommendations@1",
        if (guess) "getRecommendedSongs" else "getPersonalFm").scriptTracks(provider)
    fun intelligence(seed: Track, playlist: CatalogEntry?) = adapter.call("recommendations@1", "getIntelligenceList",
        seed.scriptSong(), playlist?.takeUnless { it.likedList && it.remoteKey == "@liked" && it.remoteId == null }?.scriptItem()).scriptTracks(provider)
    fun dislike(track: Track, daily: Boolean) = (adapter.call("recommendations@1", "dislikeSong",
        track.scriptSong(), if (daily) "daily" else "fm") as? JSONObject)?.scriptTrack(provider)
    fun regional(area: Int) = DiscoveryState(tracks = adapter.call("coda.home@1", "getHomeSongs", area).checkedScriptRows().scriptTracks(provider))

    fun listeningScenes() = parseListeningScenes(adapter.call("coda.home@1", "getListeningScenes"))

    fun sceneFeed(state: ListeningFeedState, history: List<ListeningHistoryItem>, excluded: Set<String>): ListeningFeedPage {
        val arg = JSONObject().put("state", JSONObject().put("startedAt", state.startedAt)
            .put("requestCount", state.count).put("cursor", state.cursor).put("hasMore", state.more))
            .put("excluding", JSONArray(excluded.filter { it.startsWith("${provider.sourceId}:") }.map { it.substringAfter(':') }))
            .put("played", JSONArray(history.map { it.json() }))
        when (val kind = state.kind) {
            is ListeningFeed.Scene -> arg.put("kind", "scene").put("scene", kind.value.toSceneJson())
            is ListeningFeed.Radio -> with(kind.value) {
                arg.put("kind", "radio").put("radio", JSONObject().put("id", id).put("flowType", flow).put("triggerInfo", trigger))
            }
        }
        val page = adapter.call("coda.home@1", "getSceneFeed", arg) as JSONObject
        val next = page.getJSONObject("state")
        return ListeningFeedPage(page.opt("songs").scriptTracks(provider), state.copy(
            startedAt = next.optLong("startedAt", state.startedAt), count = next.optInt("requestCount", state.count + 1),
            cursor = next.optString("cursor"), more = next.optBoolean("hasMore")))
    }

    fun home(initial: ProviderHomeData, refresh: Boolean, failedOnly: Boolean = false): ProviderHomeData {
        val schema = adapter.metadata("coda.home@1")
        val declared = schema?.opt("blocks").scriptItems().mapNotNull { it.string("slot") }.toSet()
        val retrySlots = if (!failedOnly) null else initial.blocks.filter {
            it.slot in declared && it.state.error != null && when (it.slot) {
                "trending", "regional" -> !adapter.has("coda.home@1", "getHomeSongs")
                "playlists" -> !adapter.has("recommendations@1", "getRecommendedCollections")
                else -> true
            }
        }.mapTo(mutableSetOf()) { it.slot }
        val requestBody = !failedOnly || initial.primaryFailed || !retrySlots.isNullOrEmpty()
        if (!requestBody) return initial
        val login = homeLoginRequirements(schema, initial.isSignedIn)
        val body = homeRequest {
            if (!login.feed && !initial.feedAwaitingLogin && adapter.has("coda.home@1", "getHomeFeed"))
                adapter.call("coda.home@1", "getHomeFeed", refresh || failedOnly) as JSONObject
            else null
        }
        val feedAwaitingLogin = login.feed || initial.feedAwaitingLogin || body.exceptionOrNull().guestLoginRequired(initial.accountId)
        val primary = if (feedAwaitingLogin) initial.blocks.map {
            if (it.slot !in declared || it.state.error == null) it
            else it.copy(state = it.state.copy(error = null, awaitingLogin = true))
        } else scriptHomeBlocks(schema, body.getOrNull(), initial, retrySlots).map { block ->
            if (block.state.error == null || retrySlots != null && block.slot !in retrySlots) block
            else block.copy(state = block.state.copy(failureCode = body.exceptionOrNull().homeCode))
        }
        val blocks = primary.associateByTo(linkedMapOf()) { it.slot }
        val feeds = if (failedOnly && !feedAwaitingLogin) initial.feeds.toMutableMap() else mutableMapOf()
        for (feed in DiscoveryFeed.entries) {
            blocks[feed.name.replaceFirstChar { it.lowercase() }]?.let { feeds[feed] = it.state }
        }
        val playlistsAwaitingLogin = login.playlists || initial.playlistsAwaitingLogin
        // A plugin may expose recommendations only as a separate operation. Keep its
        // last good cards visible while this refresh is waiting for the fallback.
        val cached = initial.feeds[DiscoveryFeed.Playlists]
        if (!failedOnly && !playlistsAwaitingLogin && !cached?.entries.isNullOrEmpty() &&
            feeds[DiscoveryFeed.Playlists]?.entries.isNullOrEmpty() &&
            (adapter.has("recommendations@1", "getRecommendedCollections") ||
                adapter.has("explore@1", "getSectionItems") && shelves(false).any { it.title == "推荐歌单" })) {
            val pending = requireNotNull(cached).copy(loading = true, error = null)
            feeds[DiscoveryFeed.Playlists] = pending
            blocks["playlists"] = ScriptBlock("playlists", blocks["playlists"]?.title ?: "推荐歌单", pending)
        }
        val modules = schema?.opt("modules").scriptStrings()
        val updated = (modules + blocks.keys).distinct().mapNotNull(blocks::get)
        val retained = initial.blocks.filter { failedOnly || it.slot in setOf("similar", "songSuggestions", "dailyCollections") }
        retained.firstOrNull { it.slot == "similar" }?.let { feeds[DiscoveryFeed.LikedSuggestions] = it.state }
        return initial.copy(feeds = feeds, blocks = updated + retained.filter { it.slot !in blocks },
            feedAwaitingLogin = feedAwaitingLogin, playlistsAwaitingLogin = playlistsAwaitingLogin,
            primaryCode = body.exceptionOrNull().homeCode, primaryFailed = !feedAwaitingLogin && body.isFailure && declared.isEmpty())
    }

    // A slow fallback must not hold back the already parsed getHomeFeed response.
    fun playlists(initial: ProviderHomeData, failedOnly: Boolean): ProviderHomeData {
        val playlists = initial.feeds[DiscoveryFeed.Playlists]
        if (initial.playlistsAwaitingLogin || failedOnly && playlists?.error == null ||
            playlists != null && !playlists.loading && playlists.error == null && playlists.entries.isNotEmpty()) return initial
        val recommendedShelf = shelves(false).find { it.title == "推荐歌单" }
        val state = homeRequest {
            val entries = when {
                adapter.has("recommendations@1", "getRecommendedCollections") -> recommended()
                recommendedShelf != null && adapter.has("explore@1", "getSectionItems") -> page(recommendedShelf.key, null).entries
                else -> return initial
            }
            DiscoveryState(entries = entries)
        }.getOrElse {
            val cached = playlists?.copy(loading = false) ?: DiscoveryState()
            if (it.guestLoginRequired(initial.accountId)) cached.copy(error = null, awaitingLogin = true)
            else cached.copy(error = "推荐歌单加载失败", failureCode = it.homeCode)
        }
        val title = initial.blocks.firstOrNull { it.slot == "playlists" }?.title ?: "推荐歌单"
        return initial.withBlock("playlists", title, state, DiscoveryFeed.Playlists)
            .copy(playlistsAwaitingLogin = state.awaitingLogin)
    }

    suspend fun fillSongs(initial: ProviderHomeData, region: Int, scheduler: HomeRequestScheduler): ProviderHomeData =
        if (adapter.has("coda.home@1", "getHomeSongs")) fillScriptHomeSongs(initial, region, scheduler) { regional(it).tracks }
        else initial

    val hasLikedSuggestions: Boolean get() {
        val modules = adapter.metadata("coda.home@1")?.opt("modules")?.scriptStrings()
        return adapter.has("catalog@1", "getSimilarSongs") && (modules.isNullOrEmpty() || "similar" in modules)
    }

    fun suggestFromLikes(initial: ProviderHomeData, likes: LikedLibrary?): ProviderHomeData {
        val previous = initial.blocks.associateBy { it.slot }
        val blocks = previous.toMutableMap()
        val feeds = initial.feeds.toMutableMap()
        var previousSeeds = initial.previousSeeds
        if (likes != null) {
            val seeds = likes.seeds(previousSeeds)
            var failureCode: String? = null
            val groups = seeds.mapNotNull { song ->
                homeRequest {
                    adapter.call("catalog@1", "getSimilarSongs", song.scriptSong(), 12)
                        .checkedScriptRows().scriptTracks(provider)
                }.onFailure { failureCode = it.homeCode }.getOrNull()
            }
            val state = if (seeds.isNotEmpty() && groups.isEmpty()) {
                (previous["similar"]?.state ?: DiscoveryState()).copy(error = "推荐加载失败", failureCode = failureCode)
            } else {
                previousSeeds = seeds.mapTo(hashSetOf(), Track::id)
                DiscoveryState(tracks = interleave(groups, likes.ids))
            }
            feeds[DiscoveryFeed.LikedSuggestions] = state
            blocks["similar"] = ScriptBlock("similar", PhonePage.LikedSuggestions.title, state)
        } else {
            val state = (previous["similar"]?.state ?: DiscoveryState()).copy(error = "推荐加载失败", failureCode = null)
            feeds[DiscoveryFeed.LikedSuggestions] = state
            blocks["similar"] = ScriptBlock("similar", PhonePage.LikedSuggestions.title, state)
        }
        val modules = adapter.metadata("coda.home@1")?.opt("modules").scriptStrings()
        return initial.copy(previousSeeds = previousSeeds, feeds = feeds,
            blocks = (modules + blocks.keys).distinct().mapNotNull(blocks::get))
    }

    private fun ProviderHomeData.withBlock(
        slot: String, title: String, state: DiscoveryState, feed: DiscoveryFeed? = null,
    ): ProviderHomeData {
        val updated = blocks.associateByTo(linkedMapOf()) { it.slot }
        updated[slot] = ScriptBlock(slot, title, state)
        val modules = adapter.metadata("coda.home@1")?.opt("modules").scriptStrings()
        return copy(feeds = if (feed == null) feeds else feeds + (feed to state),
            blocks = (modules + updated.keys).distinct().mapNotNull(updated::get))
    }

    fun extra(stage: HomeStage, initial: ProviderHomeData, load: HomeLoad): ProviderHomeData {
        val failedOnly = load.failedOnly
        val current = load.seed
        fun browse(key: String, member: String, old: CatalogPageState) = when {
            old.awaitingLogin || failedOnly && !old.error -> old
            adapter.has("coda.browse@1", member) -> homeRequest { CatalogPageState(entries = page(key, null, 20).entries) }
                .getOrElse {
                    val login = it.guestLoginRequired(initial.accountId)
                    old.copy(loading = false, error = !login, awaitingLogin = login, failureCode = it.homeCode)
                }
            else -> CatalogPageState()
        }
        return when (stage) {
            HomeStage.Albums -> initial.copy(albums = browse("新碟", "getNewAlbums", initial.albums))
            HomeStage.Artists -> initial.copy(artists = browse("热门歌手", "getTopArtists", initial.artists))
            HomeStage.Daily -> if (!initial.isSignedIn || failedOnly && initial.daily.error == null ||
                !provider.supportsDailySongs()) initial else initial.copy(daily = homeRequest {
                    DiscoveryState(tracks = daily())
                }.getOrElse { initial.daily.copy(loading = false, error = "每日推荐加载失败", failureCode = it.homeCode) })
            HomeStage.Radars -> if (!initial.isSignedIn || failedOnly && initial.radars.error == null ||
                !adapter.has("coda.browse@1", "getRadarPlaylists")) initial else initial.copy(radars = homeRequest {
                    DiscoveryState(entries = adapter.call("coda.browse@1", "getRadarPlaylists").checkedScriptRows().scriptEntries(provider))
                }.getOrElse { initial.radars.copy(loading = false, error = "雷达加载失败", failureCode = it.homeCode) })
            HomeStage.DailyCollections -> {
                val cached = initial.blocks.firstOrNull { it.slot == "dailyCollections" }?.state
                if (!initial.isSignedIn || failedOnly && cached?.error == null ||
                    !adapter.has("coda.browse@1", "getDailyCollections")) return initial
                val state = homeRequest {
                    DiscoveryState(entries = adapter.call("coda.browse@1", "getDailyCollections").checkedScriptRows().scriptEntries(provider))
                }.getOrElse { (cached ?: DiscoveryState()).copy(error = "今日歌单加载失败", failureCode = it.homeCode) }
                initial.withBlock("dailyCollections", "今日歌单", state)
            }
            HomeStage.CurrentSong -> {
                if (failedOnly && initial.feeds[DiscoveryFeed.SongSuggestions]?.error == null) return initial
                if (!initial.isSignedIn || current?.playbackProvider != provider || !adapter.has("catalog@1", "getSimilarSongs"))
                    return initial.copy(blocks = initial.blocks.filterNot { it.slot == "songSuggestions" },
                        feeds = initial.feeds - DiscoveryFeed.SongSuggestions)
                val state = homeRequest {
                    val songs = adapter.call("catalog@1", "getSimilarSongs", current.scriptSong(), 12)
                        .checkedScriptRows().scriptTracks(provider)
                    DiscoveryState(tracks = songs.filterNot { it.id == current.id }, seed = current)
                }.getOrElse {
                    val cached = initial.blocks.firstOrNull { it.slot == "songSuggestions" }?.state?.takeIf { it.seed?.id == current.id }
                    (cached ?: DiscoveryState(seed = current)).copy(error = "相似歌曲加载失败", failureCode = it.homeCode)
                }
                initial.withBlock("songSuggestions", "与「${current.title}」相似", state, DiscoveryFeed.SongSuggestions)
            }
            else -> error("Not an extra home stage: $stage")
        }
    }
}

internal fun interleave(groups: List<List<Track>>, excluding: Set<String>, limit: Int = 36): List<Track> {
    val seen = excluding.toMutableSet()
    return buildList {
        for (index in 0 until (groups.maxOfOrNull(List<Track>::size) ?: 0)) {
            for (group in groups) {
                val track = group.getOrNull(index) ?: continue
                if (seen.add(track.id)) add(track)
                if (size == limit) return@buildList
            }
        }
    }
}
