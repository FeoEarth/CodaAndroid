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
    data class Category(val category: DownloadCategory) : DownloadLibraryRoute {
        private companion object {
            const val serialVersionUID = 1L
        }
    }
    data class Collection(val category: DownloadCategory, val key: String) : DownloadLibraryRoute {
        private companion object {
            const val serialVersionUID = 1L
        }
    }
    data object Tasks : DownloadLibraryRoute {
        private const val serialVersionUID = 1L
        private fun readResolve(): Any = Tasks
    }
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
        for (record in records) {
            val art = record.track.artwork
            if (!art.isNullOrBlank() && none { it.artwork == art }) {
                add(record.track)
                if (size == 4) break
            }
        }
    }
}

/** A projection of the current account's completed records. Only saved collections own audio. */
internal class DownloadedLibrary(records: List<OfflineAudioRecord>, collections: List<DownloadCollectionRecord>) {
    val songs: List<OfflineAudioRecord> = run {
        val seen = HashMap<String, HashSet<String>>()
        val out = ArrayList<OfflineAudioRecord>(records.size)
        for (record in records) {
            if (record.state == OfflineAudioState.Complete && seen.getOrPut(record.scope) { HashSet() }.add(record.trackId)) {
                out.add(record)
            }
        }
        out
    }
    val bytes: Long = songs.sumOf { it.meta.bytes }

    private fun savedGroups(collections: List<DownloadCollectionRecord>): Map<CatalogKind, List<DownloadLibraryCollection>> {
        if (collections.isEmpty()) return emptyMap()
        val byOwner = HashMap<String, MutableList<OfflineAudioRecord>>()
        for (record in songs) {
            for (owner in record.collections) {
                if (owner != OfflineStore.MANUAL_OWNER) {
                    byOwner.getOrPut(owner) { ArrayList() }.add(record)
                }
            }
        }
        val seenKeys = HashSet<String>()
        val grouped = HashMap<CatalogKind, MutableList<DownloadLibraryCollection>>()
        for (collection in collections.sortedByDescending { it.scope != null }) {
            val owned = byOwner[collection.id] ?: continue
            val filtered = if (collection.scope == null) owned else owned.filter { it.scope == collection.scope }
            if (filtered.isEmpty()) continue
            for ((scope, retained) in filtered.groupBy(OfflineAudioRecord::scope)) {
                val colKey = key("saved", scope, collection.id)
                if (!seenKeys.add(colKey)) continue
                // Remaining entries keep their download order, including tracks
                // missing from a legacy collection's explicit order.
                val byId = retained.associateByTo(LinkedHashMap(retained.size * 2), OfflineAudioRecord::trackId)
                val ordered = ArrayList<OfflineAudioRecord>(retained.size)
                for (tid in collection.trackIds) byId.remove(tid)?.let(ordered::add)
                ordered.addAll(byId.values)
                grouped.getOrPut(collection.kind) { ArrayList() }.add(
                    DownloadLibraryCollection(colKey, collection.title, collection.provider.label, ordered, collection.id)
                )
            }
        }
        return grouped
    }

    // Only the final sorted groups survive indexing. Ownership tables, parsed
    // credits and intermediate orderings can be released once the snapshot is built.
    private val groupsByCategory by lazy {
        val saved = savedGroups(collections)
        val artistLists = Array(songs.size) { idx -> LyricMatching.artists(songs[idx].track) }
        DownloadCategory.entries.associateWith { category ->
            val automatic = when (category) {
                DownloadCategory.Albums -> albumGroups(artistLists)
                DownloadCategory.Artists -> artistGroups(artistLists)
                DownloadCategory.Platforms -> songs.groupBy { it.downloadPlatform }.map { (platform, list) ->
                    DownloadLibraryCollection(key("platform", platform.name), platform.label, null, list)
                }
                else -> emptyList()
            }
            val owned = sortCollections(saved[category.kind].orEmpty())
            when {
                automatic.isEmpty() -> owned
                owned.isEmpty() -> sortCollections(automatic)
                else -> owned + sortCollections(automatic)
            }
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

    private fun albumGroups(artistLists: Array<List<TrackArtist>>): List<DownloadLibraryCollection> {
        fun primaryArtist(idx: Int): String = artistLists[idx].firstOrNull()?.name ?: songs[idx].track.artist
        fun nameKey(idx: Int) = key(songs[idx].scope, songs[idx].track.album.libraryText(), primaryArtist(idx).libraryText())
        val remotes = Array(songs.size) { idx ->
            val t = songs[idx].track
            t.albumMid?.trim()?.takeIf { it.isNotEmpty() && it != "0" }?.let { "mid:$it" }
                ?: t.albumId?.takeIf { it > 0 }?.let { "id:$it" }
        }
        val known = HashMap<String, String?>()
        if (remotes.any { it == null }) {
            for (idx in songs.indices) {
                val remote = remotes[idx] ?: continue
                known.recordUnique(nameKey(idx), remote)
            }
        }
        class Album {
            val records = ArrayList<OfflineAudioRecord>()
            var title: String? = null
            var artist: String? = null
            var multipleArtists = false
        }
        val grouped = LinkedHashMap<String, Album>()
        for (idx in songs.indices) {
            val rec = songs[idx]
            val id = remotes[idx] ?: nameKey(idx).let { known[it] ?: if (rec.track.album.isBlank()) "unknown" else it }
            val group = grouped.getOrPut(key("album", rec.scope, id)) { Album() }
            group.records.add(rec)
            if (group.title == null) group.title = rec.track.album.trim().takeIf(String::isNotEmpty)
            if (!group.multipleArtists) {
                val artist = primaryArtist(idx)
                if (artist.isNotBlank()) {
                    if (group.artist == null) group.artist = artist
                    else if (group.artist != artist) group.multipleArtists = true
                }
            }
        }
        return grouped.map { (id, album) ->
            val platform = album.records.first().downloadPlatform.label
            val artist = album.artist
            val subtitle = if (artist != null && !album.multipleArtists) "$artist · $platform" else platform
            DownloadLibraryCollection(id, album.title ?: "未知专辑", subtitle, album.records)
        }
    }

    private fun artistGroups(artistLists: Array<List<TrackArtist>>): List<DownloadLibraryCollection> {
        fun TrackArtist.remoteMid() = mid?.trim()?.takeIf { it.isNotEmpty() && it != "0" }
        fun remote(artist: TrackArtist) = artist.remoteMid()?.let { "mid:$it" }
            ?: artist.id.takeIf { it > 0 }?.let { "id:$it" }
        fun nameKey(record: OfflineAudioRecord, artist: TrackArtist) = key(record.scope, artist.name.libraryText())

        val known = HashMap<String, String?>()
        if (artistLists.any { list -> list.isEmpty() || list.any { it.id <= 0 && it.remoteMid() == null } }) {
            for (idx in songs.indices) {
                for (artist in artistLists[idx]) {
                    val id = remote(artist) ?: continue
                    known.recordUnique(nameKey(songs[idx], artist), id)
                }
            }
        }
        val grouped = LinkedHashMap<String, Pair<String, MutableList<OfflineAudioRecord>>>()
        for (idx in songs.indices) {
            val record = songs[idx]
            for (artist in artistLists[idx].ifEmpty { UnknownArtistList }) {
                val id = remote(artist) ?: nameKey(record, artist).let { known[it] ?: it }
                val bucket = grouped.getOrPut(key("artist", record.scope, id)) { artist.name to ArrayList() }.second
                // Songs are already unique per scope and each song's credits are contiguous.
                if (bucket.lastOrNull() !== record) bucket.add(record)
            }
        }
        return grouped.map { (id, pair) ->
            val (name, records) = pair
            DownloadLibraryCollection(id, name, records.first().downloadPlatform.label, records)
        }
    }

    private fun MutableMap<String, String?>.recordUnique(name: String, remote: String) {
        if (!containsKey(name)) put(name, remote)
        else if (get(name) != remote) put(name, null)
    }

    private fun key(vararg parts: String): String = buildString(parts.sumOf { it.length + 4 }) {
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

    fun tracks(records: List<OfflineAudioRecord>, query: String = ""): List<OfflineAudioRecord> {
        val filtered = if (query.isBlank()) records else DownloadSearchIndex(records).filter(query)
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
private val libraryTextCache = FastLruCache<String, String>(2048, clearOnLowMemory = true)
private val zhCollator = threadLocalValue { Collator.getInstance(Locale.SIMPLIFIED_CHINESE) }
private val collationKeyCache = FastLruCache<String, CollationKey>(4096, clearOnLowMemory = true)

private fun zhCollationKey(text: String): CollationKey {
    if (text.length > 160) return zhCollator.get()!!.getCollationKey(text)
    return collationKeyCache.getOrPut(text) { zhCollator.get()!!.getCollationKey(text) }
}

/** One ordered screen snapshot. Only a search allocates its text index. A single
 * collector fills it progressively, retaining work across cancelled keystrokes
 * without pinning Track objects (including plugin payloads) in a global cache. */
internal class DownloadSearchIndex(private val rows: List<OfflineAudioRecord>) {
    private var text: Array<String?>? = null

    fun filter(query: String, checkActive: () -> Unit = {}): List<OfflineAudioRecord> {
        if (query.isBlank()) return rows
        val words = query.libraryText().split(spaces).filter(String::isNotBlank).toTypedArray()
        if (words.isEmpty()) return rows
        val index = text ?: arrayOfNulls<String>(rows.size).also { text = it }
        // Share the original list when a broad query matches every row.
        var matches: ArrayList<OfflineAudioRecord>? = null
        for (i in rows.indices) {
            if (i and 63 == 0) checkActive()
            val row = rows[i]
            val label = index[i] ?: searchText(row).also { index[i] = it }
            if (words.all(label::contains)) {
                matches?.add(row)
            } else if (matches == null) {
                matches = ArrayList(i)
                for (j in 0 until i) matches.add(rows[j])
            }
        }
        return matches ?: rows
    }

    private fun searchText(record: OfflineAudioRecord): String {
        val track = record.track
        val raw = buildString(track.title.length + track.artist.length + track.album.length + 32) {
            append(track.title).append(' ')
            append(track.artist).append(' ')
            append(track.album).append(' ')
            append(record.downloadPlatform.label)
            for (alias in track.aliases) append(' ').append(alias)
            for (artist in track.artists) {
                append(' ').append(artist.name)
                for (alias in artist.aliases) append(' ').append(alias)
            }
        }
        // This screen already owns an index. Do not displace reusable query
        // and collection keys from the shared cache with one entry per song.
        return computeLibraryText(raw)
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
    var normalized = true
    for (i in 0 until len) {
        val c = input[i]
        if (c.code < 0x80) {
            if (c in 'A'..'Z' || c <= ' ' && (c != ' ' || i == 0 || i == len - 1 || input[i - 1] <= ' ')) {
                normalized = false
            }
        } else if (c.code !in 0x3400..0x4DBF && c.code !in 0x4E00..0x9FFF) {
            asciiOrCjk = false
            break
        }
    }
    if (asciiOrCjk) {
        if (normalized) return input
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
