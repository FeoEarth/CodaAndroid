// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.Serializable
import java.text.CollationKey
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

internal enum class DownloadCategory(val title: String, val kind: CatalogKind? = null) {
    Songs("歌曲"), Playlists("歌单", CatalogKind.Playlists), Albums("专辑", CatalogKind.Albums),
    Artists("歌手", CatalogKind.Artists), Platforms("音乐平台"),
}

internal sealed interface DownloadLibraryRoute : Serializable {
    data class Category(val category: DownloadCategory) : DownloadLibraryRoute
    data class Collection(val category: DownloadCategory, val key: String) : DownloadLibraryRoute
    data object Tasks : DownloadLibraryRoute
}

internal val OfflineAudioRecord.downloadKey get() = scope to trackId
// An alternate platform may own this download even though the original
// song keeps its identity. LX has a shared scope, so use its matched platform.
internal val OfflineAudioRecord.downloadPlatform get() = OfflineScope.scopedProvider(scope)
    ?: meta.sourcePlatform ?: track.playbackProvider ?: MusicProvider.of("unknown")

internal data class DownloadedLibrarySnapshot(val scopes: List<String>, val library: DownloadedLibrary)

internal data class DownloadLibraryCollection(
    val key: String,
    val title: String,
    val subtitle: String?,
    val records: List<OfflineAudioRecord>,
    val savedId: String? = null,
) {
    val bytes: Long = records.sumOf { it.meta.bytes }
    val coverTracks: List<Track> = buildList(4) {
        val seen = HashSet<String>(8)
        for (record in records) {
            val art = record.track.artwork
            if (!art.isNullOrBlank() && seen.add(art)) {
                add(record.track)
                if (size == 4) break
            }
        }
    }
}

/** A projection of the current account's completed records. Only saved collections own audio. */
internal class DownloadedLibrary(records: List<OfflineAudioRecord>, collections: List<DownloadCollectionRecord>) {
    val songs: List<OfflineAudioRecord> = run {
        val seen = HashSet<Pair<String, String>>(records.size * 2)
        val out = ArrayList<OfflineAudioRecord>(records.size)
        for (record in records) {
            if (record.state == OfflineAudioState.Complete && seen.add(record.downloadKey)) {
                out.add(record)
            }
        }
        out
    }
    val bytes: Long = songs.sumOf { it.meta.bytes }
    private val byOwner: Map<String, List<OfflineAudioRecord>> = run {
        val map = HashMap<String, MutableList<OfflineAudioRecord>>()
        for (record in songs) {
            for (owner in record.collections) {
                if (owner != OfflineStore.MANUAL_OWNER) {
                    map.getOrPut(owner) { ArrayList() }.add(record)
                }
            }
        }
        map
    }
    private val parsedArtists by lazy {
        Array(songs.size) { idx -> LyricMatching.artists(songs[idx].track) }
    }

    private val saved: Map<CatalogKind, List<DownloadLibraryCollection>> by lazy {
        val seenKeys = HashSet<String>()
        val grouped = HashMap<CatalogKind, MutableList<DownloadLibraryCollection>>()
        for (collection in collections.sortedByDescending { it.scope != null }) {
            val owned = byOwner[collection.id] ?: continue
            val filtered = if (collection.scope == null) owned else owned.filter { it.scope == collection.scope }
            if (filtered.isEmpty()) continue
            for ((scope, retained) in filtered.groupBy(OfflineAudioRecord::scope)) {
                val colKey = key("saved", scope, collection.id)
                if (!seenKeys.add(colKey)) continue
                val byId = retained.associateBy(OfflineAudioRecord::trackId)
                val ordered = ArrayList<OfflineAudioRecord>(retained.size)
                val seen = HashSet<Pair<String, String>>(retained.size * 2)
                for (tid in collection.trackIds) {
                    val rec = byId[tid]
                    if (rec != null && seen.add(rec.downloadKey)) ordered.add(rec)
                }
                for (rec in retained) {
                    if (seen.add(rec.downloadKey)) ordered.add(rec)
                }
                grouped.getOrPut(collection.kind) { ArrayList() }.add(
                    DownloadLibraryCollection(colKey, collection.title, collection.provider.label, ordered, collection.id)
                )
            }
        }
        grouped
    }

    private val albums by lazy { albumGroups() }
    private val artists by lazy { artistGroups() }
    private val platforms by lazy {
        songs.groupBy { it.downloadPlatform }.map { (platform, list) ->
            DownloadLibraryCollection(key("platform", platform.name), platform.label, null, list)
        }
    }

    private val groupsByCategory by lazy {
        DownloadCategory.entries.associateWith { category ->
            val automatic = when (category) {
                DownloadCategory.Albums -> albums
                DownloadCategory.Artists -> artists
                DownloadCategory.Platforms -> platforms
                else -> emptyList()
            }
            sortCollections(saved[category.kind].orEmpty()) + sortCollections(automatic)
        }
    }

    fun groups(category: DownloadCategory): List<DownloadLibraryCollection> = groupsByCategory.getValue(category)

    fun count(category: DownloadCategory): Int = if (category == DownloadCategory.Songs) songs.size else groups(category).size

    private fun sortCollections(items: List<DownloadLibraryCollection>): List<DownloadLibraryCollection> {
        if (items.size <= 1) return items
        class Keyed(val item: DownloadLibraryCollection, val sortKey: CollationKey)
        val keyed = Array(items.size) { idx ->
            val item = items[idx]
            Keyed(item, zhCollationKey(item.title))
        }
        keyed.sortWith { a, b ->
            val cmp = a.sortKey.compareTo(b.sortKey)
            if (cmp != 0) cmp else a.item.key.compareTo(b.item.key)
        }
        return List(keyed.size) { keyed[it].item }
    }

    private fun albumGroups(): List<DownloadLibraryCollection> {
        val artistLists = parsedArtists
        fun primaryArtist(idx: Int): String = artistLists[idx].firstOrNull()?.name ?: songs[idx].track.artist
        val nameKeys = Array(songs.size) { idx ->
            val rec = songs[idx]
            key(rec.scope, rec.track.album.libraryText(), primaryArtist(idx).libraryText())
        }
        val remotes = Array(songs.size) { idx ->
            val t = songs[idx].track
            t.albumMid?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let { "mid:$it" }
                ?: t.albumId?.takeIf { it > 0 }?.let { "id:$it" }
        }
        val knownMap = HashMap<String, String?>()
        for (idx in songs.indices) {
            val r = remotes[idx] ?: continue
            val nk = nameKeys[idx]
            if (!knownMap.containsKey(nk)) knownMap[nk] = r
            else if (knownMap[nk] != r) knownMap[nk] = null
        }
        val grouped = LinkedHashMap<String, MutableList<Int>>()
        for (idx in songs.indices) {
            val rec = songs[idx]
            val nk = nameKeys[idx]
            val id = remotes[idx] ?: knownMap[nk]
            val gk = key("album", rec.scope, id ?: if (rec.track.album.isBlank()) "unknown" else nk)
            grouped.getOrPut(gk) { ArrayList() }.add(idx)
        }
        return grouped.map { (gk, indices) ->
            val first = songs[indices[0]]
            var title = "未知专辑"
            for (idx in indices) {
                val trimmed = songs[idx].track.album.trim()
                if (trimmed.isNotEmpty()) {
                    title = trimmed
                    break
                }
            }
            var singleArtist: String? = null
            var artistCount = 0
            for (idx in indices) {
                val a = primaryArtist(idx)
                if (a.isNotBlank()) {
                    if (artistCount == 0) {
                        singleArtist = a
                        artistCount = 1
                    } else if (singleArtist != a) {
                        singleArtist = null
                        artistCount = 2
                        break
                    }
                }
            }
            val subtitle = if (singleArtist != null) "$singleArtist · ${first.downloadPlatform.label}" else first.downloadPlatform.label
            DownloadLibraryCollection(gk, title, subtitle, indices.map(songs::get))
        }
    }

    private fun artistGroups(): List<DownloadLibraryCollection> {
        fun remote(artist: TrackArtist) = artist.mid?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let { "mid:$it" }
            ?: artist.id.takeIf { it > 0 }?.let { "id:$it" }

        class Credit(val record: OfflineAudioRecord, val artist: TrackArtist, val nameKey: String, val remoteId: String?)
        val credits = ArrayList<Credit>(songs.size * 2)
        val knownMap = HashMap<String, String?>()
        val artistLists = parsedArtists
        for (idx in songs.indices) {
            val record = songs[idx]
            val list = artistLists[idx].ifEmpty { UnknownArtistList }
            for (artist in list) {
                val nk = key(record.scope, artist.name.libraryText())
                val rem = remote(artist)
                if (rem != null) {
                    if (!knownMap.containsKey(nk)) knownMap[nk] = rem
                    else if (knownMap[nk] != rem) knownMap[nk] = null
                }
                credits.add(Credit(record, artist, nk, rem))
            }
        }
        val grouped = LinkedHashMap<String, Pair<Credit, MutableList<OfflineAudioRecord>>>()
        val seenInGroup = HashMap<String, MutableSet<Pair<String, String>>>()
        for (credit in credits) {
            val gk = key("artist", credit.record.scope, credit.remoteId ?: knownMap[credit.nameKey] ?: credit.nameKey)
            val bucket = grouped.getOrPut(gk) { credit to ArrayList() }
            if (seenInGroup.getOrPut(gk) { HashSet() }.add(credit.record.downloadKey)) {
                bucket.second.add(credit.record)
            }
        }
        return grouped.map { (gk, pair) ->
            val (firstCredit, list) = pair
            DownloadLibraryCollection(gk, firstCredit.artist.name, firstCredit.record.downloadPlatform.label, list)
        }
    }

    private fun key(vararg parts: String): String = buildString {
        for (p in parts) {
            append(p.length).append(':').append(p)
        }
    }

    companion object {
        private val UnknownArtistList = listOf(TrackArtist("未知歌手"))
    }
}

internal enum class DownloadSort(val title: String) {
    Original("原始顺序"), Recent("最近下载"), Title("歌曲名称"), Artist("歌手"), Size("文件大小");

    fun tracks(records: List<OfflineAudioRecord>, query: String): List<OfflineAudioRecord> {
        val words = query.libraryText().split(spaces).filter(String::isNotBlank)
        val filtered = if (words.isEmpty()) records else records.filter { record ->
            val text = recordSearchIndex(record)
            words.all(text::contains)
        }
        if (filtered.size <= 1) return filtered
        return when (this) {
            Original -> filtered
            Recent -> filtered.sortedByDescending(OfflineAudioRecord::downloadedAt)
            Size -> filtered.sortedByDescending { it.meta.bytes }
            Title, Artist -> {
                class Keyed(val record: OfflineAudioRecord, val sortKey: CollationKey)
                val keyed = Array(filtered.size) { idx ->
                    val rec = filtered[idx]
                    Keyed(rec, zhCollationKey(rec.sortText()))
                }
                keyed.sortWith { a, b -> a.sortKey.compareTo(b.sortKey) }
                List(keyed.size) { keyed[it].record }
            }
        }
    }

    private fun OfflineAudioRecord.sortText() = if (this@DownloadSort == Title) track.title else track.artist
}

private val spaces = Regex("\\s+")
private val libraryTextCache = FastLruCache<String, String>(2048)
private val searchBlobCache = FastLruCache<Pair<Track, MusicProvider>, String>(2048)
private val zhCollator = ThreadLocal.withInitial { Collator.getInstance(Locale.SIMPLIFIED_CHINESE) }
private val collationKeyCache = FastLruCache<String, CollationKey>(4096)

private fun zhCollationKey(text: String): CollationKey =
    collationKeyCache.getOrPut(text) { zhCollator.get()!!.getCollationKey(text) }

private fun recordSearchIndex(record: OfflineAudioRecord): String {
    val track = record.track
    val platform = record.downloadPlatform
    return searchBlobCache.getOrPut(Pair(track, platform)) {
        val raw = buildString {
            append(track.title).append(' ')
            append(track.artist).append(' ')
            append(track.album).append(' ')
            append(platform.label)
            for (alias in track.aliases) append(' ').append(alias)
            for (artist in track.artists) {
                append(' ').append(artist.name)
                for (alias in artist.aliases) append(' ').append(alias)
            }
        }
        computeLibraryText(raw)
    }
}

private fun String.libraryText(): String {
    if (isEmpty()) return ""
    if (length <= 160) return libraryTextCache.getOrPut(this) { computeLibraryText(this) }
    return computeLibraryText(this)
}

private fun computeLibraryText(input: String): String {
    val len = input.length
    var asciiOrCjk = true
    for (i in 0 until len) {
        val code = input[i].code
        if (!(code < 0x80 || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF)) {
            asciiOrCjk = false
            break
        }
    }
    if (asciiOrCjk) {
        val sb = StringBuilder(len)
        var inSpace = true
        for (i in 0 until len) {
            val c = input[i]
            if (c <= ' ') {
                if (!inSpace) {
                    sb.append(' ')
                    inSpace = true
                }
            } else {
                sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
                inSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
        return sb.toString()
    }
    return Normalizer.normalize(input, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).trim().replace(spaces, " ")
}
