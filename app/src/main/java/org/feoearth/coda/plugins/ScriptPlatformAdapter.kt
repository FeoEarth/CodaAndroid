// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

// Ownership is separate from availability. A disabled or partially implemented
// source must never fall through to a native request with a different session.
internal fun MusicProvider.scriptPlatform(): ScriptPlatformAdapter? =
    PlatformRegistry.adapter(this) as? ScriptPlatformAdapter

internal fun MusicProvider.requirePlatform(): ScriptPlatformAdapter = scriptPlatform()
    ?: throw PluginFailure("unsupported", "来源未启用，请在「设置 → 插件」中安装或启用对应插件")

internal fun unsupportedPlatform(): Nothing = throw IOException("此平台暂不支持该功能")

internal fun Any?.pageOffset(offset: Int, limit: Int): Int? {
    val count = when (this) {
        is JSONArray -> length()
        is JSONObject -> optJSONArray("items")?.length() ?: 0
        else -> 0
    }
    if (count == 0) return null
    val next = offset + count
    val page = this as? JSONObject
    return next.takeIf {
        when {
            page?.has("hasMore") == true -> page.optBoolean("hasMore")
            page?.has("total") == true -> next < page.optInt("total")
            else -> count >= limit
        }
    }
}

/** Worker-thread gateway to format 1 members. Optional reads may return
 * empty content. Missing write capabilities always fail explicitly. */
internal class ScriptPlatformAdapter(val provider: MusicProvider) : PlatformAdapter {
    override val id get() = SourceId(provider.sourceId)
    val revision = PluginHub.revision(provider)
    fun has(capability: String, member: String) = PluginHub.supports(provider, capability, member)
    fun metadata(capability: String) = PluginHub.metadata(provider, capability)
    fun call(capability: String, member: String, vararg args: Any?): Any? {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (!has(capability, member)) unsupportedPlatform()
        return PluginHub.call(provider, capability, member, JSONArray().apply {
            for (arg in args) put(arg ?: JSONObject.NULL)
        }, revision)
    }

    fun optional(capability: String, member: String, vararg args: Any?): Any? =
        if (has(capability, member)) call(capability, member, *args) else null

    fun search(keyword: String, kind: CatalogKind, limit: Int, offset: Int): CatalogResults {
        val page = optional("search@1", "search${kind.name}", keyword, limit, offset)
        val next = page.pageOffset(offset, limit)
        return if (kind == CatalogKind.Songs)
            CatalogResults(tracks = completeSongs(page.scriptTracks(provider)), nextOffset = next)
        else CatalogResults(entries = page.scriptEntries(provider, kind), nextOffset = next)
    }

    fun suggestions(keyword: String) = optional("search@1", "suggestions", keyword, 8)
        .scriptStrings().map { SearchKeyword(it) }

    fun songs(tracks: List<Track>): List<Track> {
        if (!has("songs@1", "getSongs")) return tracks
        require(tracks.all { it.playbackProvider == provider })
        return tracks.chunked(500).flatMap { batch ->
            val found = call("songs@1", "getSongs", JSONArray(batch.map(Track::scriptSong)))
                .scriptTracks(provider).associateBy { it.remoteKey }
            batch.map { found[it.remoteKey] ?: it }
        }
    }

    private fun completeSongs(input: List<Track>): List<Track> {
        if (!has("songs@1", "getSongs")) return input
        val unknown = input.filter { it.title.isEmpty() }
        if (unknown.isEmpty()) return input
        val byId = runRequest { songs(unknown).associateBy(Track::id) }.getOrNull() ?: return input
        return input.map { byId[it.id] ?: it }
    }

    fun artistTracks(entry: CatalogEntry, offset: Int): CatalogResults {
        val page = call("catalog@1", "getArtistTracks", entry.scriptItem(), 50, offset)
        return CatalogResults(tracks = completeSongs(page.scriptTracks(provider)), nextOffset = page.pageOffset(offset, 50))
    }

    fun artistAliases(entry: CatalogEntry) =
        optional("catalog@1", "getArtistAliases", entry.scriptItem()).scriptStrings()

    fun artistAlbums(entry: CatalogEntry, offset: Int): CatalogPage {
        val page = call("catalog@1", "getArtistAlbums", entry.scriptItem(), ARTIST_ALBUM_PAGE_SIZE, offset)
        return CatalogPage(page.scriptEntries(provider, CatalogKind.Albums),
            page.pageOffset(offset, ARTIST_ALBUM_PAGE_SIZE)?.toString())
    }

    fun details(entry: CatalogEntry): CollectionDetails {
        require(entry.provider == provider)
        if (entry.likedList && has("library@1", "getLikedSongs")) {
            val liked = readCollectionTracks(entry, call("library@1", "getLikedSongs")) { limit, offset ->
                call("library@1", "getLikedSongs", limit, offset)
            }
            return CollectionDetails(completeSongs(liked.tracks), title = entry.title, subtitle = entry.creatorName,
                addedTimes = liked.addedTimes, trackCount = liked.total, tracksComplete = liked.complete, artwork = entry.artwork,
                avatar = entry.creatorAvatarUrl, ownerId = entry.ownerId)
        }
        val key = when (entry.kind) {
            CatalogKind.Albums -> "Album"
            CatalogKind.Artists -> "Artist"
            CatalogKind.Playlists -> "Playlist"
            else -> unsupportedPlatform()
        }
        val arg = entry.scriptItem()
        val result = optional("catalog@1", "get${key}Detail", arg)
        val info = result as? JSONObject
        val item = info?.optJSONObject(key.lowercase())
        val collection = if (entry.kind == CatalogKind.Artists || result == null) null else
            readCollectionTracks(entry, result) { limit, offset ->
                call("catalog@1", "get${key}Detail", arg, limit, offset)
            }
        val tracks = completeSongs(collection?.tracks ?: (info?.opt("songs") ?: result).scriptTracks(provider)).toMutableList()
        val title = item?.text("title", "name")
        if (entry.kind == CatalogKind.Artists && has("catalog@1", "getArtistTracks")) {
            if (tracks.isEmpty()) tracks.addAll(artistTracks(entry, 0).tracks)
        } else if (result == null) unsupportedPlatform()
        val cover = item?.scriptCover() ?: entry.artwork ?: if (entry.kind == CatalogKind.Playlists)
            scriptArtwork(optional("catalog@1", "getPlaylistCover", arg) as? String) else null
        val album = entry.kind == CatalogKind.Albums
        val artists = if (album) item?.credits().orEmpty().ifEmpty { arg.credits() } else emptyList()
        val creditedArtist = if (album) (item?.optJSONArray("artists")?.optJSONObject(0) ?: item?.optJSONObject("artist")
            ?: arg.optJSONArray("artists")?.optJSONObject(0))?.takeIf { it.string("id") != null && it.text("name") != null }
            ?.scriptEntry(provider, CatalogKind.Artists) else null
        // Some album endpoints give names only. Reuse an actual song credit,
        // never guess an artist from the first track of a compilation.
        val artist = if (!album) null else creditedArtist ?: tracks.firstOrNull()?.artistDestinations()?.firstOrNull { credit ->
            if (artists.isNotEmpty()) credit.title == artists.first().name
            else tracks.all { it.artist == credit.title }
        }
        val playlist = entry.kind == CatalogKind.Playlists
        val creator = if (playlist) item?.scriptCreator(provider) else null
        val outer = if (playlist) info?.scriptCreator(provider) else null
        val ownerId = creator?.id ?: outer?.id ?: entry.ownerId
        val sameOwner = entry.ownerId == null || entry.ownerId == ownerId
        val owned = if (!playlist) null else when {
            info?.commentFlag("isSubscribed") == true || item?.commentFlag("isSubscribed") == true -> false
            ownerId != null && ownerId != PluginHub.accountId(provider) -> false
            else -> info?.commentFlag("isOwned") ?: item?.commentFlag("isOwned") ?: ownerId?.let { true }
        }
        return CollectionDetails(
            tracks = tracks, title = title, ownerId = ownerId, owned = owned,
            tracksComplete = collection?.complete == true, addedTimes = collection?.addedTimes.orEmpty(),
            subtitle = when (entry.kind) {
                CatalogKind.Albums -> artists.joinToString(" / ") { it.name }.ifBlank { artist?.title }
                CatalogKind.Playlists -> creator?.name ?: outer?.name ?: entry.creatorName.takeIf { sameOwner }
                else -> item?.text("creatorName", "description", "company")
            },
            description = item?.text("description") ?: arg.text("description"),
            albumArtist = artist,
            artwork = cover, avatar = artist?.artwork ?: creator?.avatar ?: outer?.avatar
                ?: entry.creatorAvatarUrl.takeIf { sameOwner },
            trackCount = if (entry.kind == CatalogKind.Artists) item?.scriptTrackCount() else collection?.total,
            albumCount = item?.commentCount("albumCount"),
            releaseTime = item?.optLong("releaseDate") ?: 0L, playCount = item?.optLong("playCount") ?: 0L,
        )
    }

    fun charts() = call("coda.charts@1", "getToplists").checkedScriptRows()
        .scriptEntries(provider).map { it.copy(isChart = true) }
        .ifEmpty { throw PluginFailure("invalid-response", "未能获取排行榜") }

    fun chartPreview(entry: CatalogEntry): CollectionDetails {
        if (!has("coda.charts@1", "getToplistPreview")) return details(entry)
        val ranks = mutableMapOf<String, ChartRank>()
        val tracks = call("coda.charts@1", "getToplistPreview", entry.scriptItem()).scriptItems()
            .mapIndexedNotNull { index, row ->
                val song = row.optJSONObject("song") ?: row
                if (song.string("id") == null) return@mapIndexedNotNull null
                val track = song.scriptTrack(provider)
                ranks[track.id] = ChartRank(index + 1, row.commentCount("previousRank"),
                    row.optDouble("growthRatio").takeIf(Double::isFinite))
                track
            }
        return CollectionDetails(tracks, ranks = ranks)
    }
}
