// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Base64

internal const val CAR_ROOT = "coda.library"
internal const val CAR_HOME = "auto/home"
internal const val CAR_EXPLORE = "auto/explore"
internal const val CAR_RADIO = "auto/radio"
internal const val CAR_MINE = "auto/mine"
internal const val CAR_QUEUE = "auto/queue"
internal const val CAR_RECENT = "auto/history"
internal const val CAR_LOCAL = "auto/local"
internal const val CAR_FAVORITES = "auto/favorites"
internal const val CAR_DOWNLOADS = "auto/downloads"
internal const val CAR_MAX_PAGE = 100

internal data class CarAccess(
    val providers: List<MusicProvider>,
    val accounts: Map<MusicProvider, PlaybackAccount>,
    val customDownloads: Boolean,
    val generation: Long = 0,
    val disabled: Set<MusicProvider> = emptySet(),
) {
    fun uid(provider: MusicProvider) = accounts[provider]?.id
    val scopes = accounts.mapNotNull { (provider, account) -> OfflineScope.forAccount(provider, account.id) } +
        listOfNotNull(OfflineScope.CUSTOM_SOURCE.takeIf { customDownloads })

    fun permits(track: Track, download: String? = null): Boolean {
        if (track.localUri != null) return download == null && !track.privateCloud
        val provider = track.playbackProvider ?: return false
        if (OfflineScope.isPlatformFile(download) && !track.privateCloud) return true
        if (download == OfflineScope.CUSTOM_SOURCE) return customDownloads && !track.privateCloud
        if (provider in disabled) return false
        if (track.privateCloud && (track.cloudAccount == null || track.cloudAccount != uid(provider))) return false
        return if (download != null) download in scopes else provider in providers
    }

    fun permits(slot: QueueSlot): Boolean = permits(slot.track, slot.offlineScope) &&
        (slot.intent != PlaybackIntent.Download || slot.offlineScope != null) && slot.radio?.allowed(this) != false

    // No raw account ID or credential is included in a media ID.
    fun identity(provider: MusicProvider?) = provider?.let { "${it.name}/${uid(it).orEmpty()}" }.orEmpty()
}

internal fun carDigest(value: String): String = Hashing.sha256Hex(value).take(32)

internal data class CarSong(
    val track: Track, val source: Long = 0, val intent: PlaybackIntent = PlaybackIntent.Normal,
    val download: String? = null,
) {
    fun slot() = QueueSlot(QueueSlot.newId(), track, source, intent, download)
}

internal data class CarRow(
    val id: String, val title: String, val subtitle: String = "", val art: String? = null,
    val group: String? = null, val playable: Boolean = false,
    val entry: CatalogEntry? = null, val index: Int? = null,
    val durationMs: Long? = null, val album: String? = null, val positionMs: Long? = null,
)

internal fun Track.carSongRow(id: String, group: String? = null, index: Int? = null) =
    CarRow(id, title, artist, artwork, group, playable = true, index = index,
        durationMs = duration.takeIf { it > 0 }, album = album.takeIf(String::isNotBlank))

internal val carTabs = listOf(
    CarRow(CAR_HOME, "推荐"), CarRow(CAR_EXPLORE, "精选"), CarRow(CAR_RADIO, "漫游"), CarRow(CAR_MINE, "我的"),
)

internal fun carTabs(limit: Int, tabs: List<CarRow> = carTabs): List<CarRow> {
    if (limit !in 1 until tabs.size) return tabs
    return tabs.take(limit - 1) + CarRow("auto/more$limit", if (limit == 1) "Coda 音乐" else "更多")
}

internal fun carSearchId(query: String, kind: CatalogKind = CatalogKind.Songs): String {
    val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(query.toByteArray())
    return "auto/search-${kind.name}-$encoded"
}

internal fun parseCarSearch(id: String): Pair<String, CatalogKind>? {
    if (!id.startsWith("auto/search-") || id.length > 1100) return null
    val key = id.removePrefix("auto/search-")
    val kind = CatalogKind.entries.firstOrNull { it.name == key.substringBefore('-') } ?: return null
    val query = runCatching { String(Base64.getUrlDecoder().decode(key.substringAfter('-')), Charsets.UTF_8) }.getOrNull()
    return if (query.isNullOrBlank() || query.length > 250 || query.any(Char::isISOControl) || carSearchId(query, kind) != id) null else query to kind
}

/** Provider cursors are independent. Resuming a page never fetches earlier pages or revives disabled sources. */
internal fun carCursors(id: String, access: CarAccess): Map<MusicProvider, Long> {
    if ('!' !in id) return emptyMap()
    val base = id.substringBefore('!')
    require(base in setOf("auto/new", "auto/quality", "auto/hot", "auto/official", "auto/chinese") ||
        parseCarSearch(base) != null)
    val result = linkedMapOf<MusicProvider, Long>()
    for (cursor in id.substringAfter('!').split(',')) {
        val provider = MusicProvider.valueOf(cursor.substringBeforeLast('.'))
        val offset = cursor.substringAfterLast('.').toLong()
        require(provider in access.providers && provider !in result)
        require(offset > 0 && (base == "auto/quality" || offset <= 1_000_000))
        result[provider] = offset
    }
    return result
}

internal fun CarPage.more(id: String, cursors: List<Pair<MusicProvider, Long>>): CarPage {
    if (cursors.isEmpty()) return this
    val next = id.substringBefore('!') + "!" + cursors.joinToString(",") { "${it.first.name}.${it.second}" }
    return if (next == id) this else copy(rows = rows + CarRow(next, "更多"))
}

internal data class CarPage(val rows: List<CarRow>, val songs: List<CarSong> = emptyList()) {
    fun find(id: String): CarRow = rows.firstOrNull { it.id == id } ?: throw IllegalArgumentException("项目已失效")

    fun slice(parent: String, page: Int, size: Int): List<CarRow> =
        carSlice(parent, page, size, rows.size) { start, count -> rows.subList(start, start + count) }
}

// Legacy browsers commonly request Int.MAX_VALUE. Never materialize their entire library.
// Explicit pages use absolute offsets. A browsable continuation keeps unpaged hosts working.
internal inline fun carSlice(
    parent: String, page: Int, size: Int, total: Int, rows: (Int, Int) -> List<CarRow>,
): List<CarRow> {
    require(page >= 0 && size > 0)
    val offset = if ('~' in parent) requireNotNull(parent.substringAfter('~').toIntOrNull()).also { require(it > 0) } else 0
    val start = page.toLong() * size + offset
    if (start >= total) return emptyList()
    val count = minOf(size, total - start.toInt())
    if (count <= CAR_MAX_PAGE) return rows(start.toInt(), count)
    val next = start.toInt() + CAR_MAX_PAGE - 1
    return rows(start.toInt(), CAR_MAX_PAGE - 1) +
        CarRow("${parent.substringBefore('~')}~$next", "更多", "还有 ${total - next} 项")
}

private fun carPlayAll(parent: String, count: Int, access: CarAccess): CarRow {
    val owners = access.accounts.keys.joinToString { access.identity(it) }
    return CarRow("$parent/all-${carDigest(owners)}", "播放全部 · $count 首", playable = true, index = 0)
}

private fun CarSong.key(access: CarAccess) =
    carDigest("${access.identity(track.playbackProvider)}|${track.id}|${download.orEmpty()}")

/** The local index has a unique id per song, so its occurrence is always zero. The displayed
 * media ids must match the complete list the service resolves on an explicit selection. */
internal inline fun carLocalSlice(
    parent: String, page: Int, size: Int, songs: Int, access: CarAccess, load: (Int, Int) -> List<Track>,
): List<CarRow> {
    val total = if (songs > 0) songs + 1 else 0
    return carSlice(parent, page, size, total) { start, count ->
        buildList {
            if (start == 0) add(carPlayAll(CAR_LOCAL, songs, access))
            val first = (start - 1).coerceAtLeast(0)
            if (this.size < count) load(first, count - this.size).forEachIndexed { index, track ->
                if (access.permits(track)) {
                    val key = CarSong(track).key(access)
                    add(track.carSongRow("$CAR_LOCAL/t$key.0", index = first + index))
                }
            }
        }
    }
}

internal fun songPage(
    parent: String, songs: List<CarSong>, access: CarAccess, playAll: Boolean = true,
    extra: List<CarRow> = emptyList(),
): CarPage {
    val occurrences = HashMap<String, Int>()
    val rows = buildList {
        if (playAll && songs.isNotEmpty()) add(carPlayAll(parent, songs.size, access))
        songs.forEachIndexed { index, song ->
            val track = song.track
            val key = song.key(access)
            val occurrence = occurrences[key] ?: 0
            occurrences[key] = occurrence + 1
            add(track.carSongRow("$parent/t$key.$occurrence", index = index))
        }
        addAll(extra)
    }
    return CarPage(rows, songs)
}

internal fun collectionPage(parent: String, entries: List<CatalogEntry>, access: CarAccess): CarPage =
    CarPage(entries.map { entry ->
        val key = carDigest("${access.identity(entry.provider)}|${entry.kind}|${entry.searchKey()}|${entry.isChart}|${entry.isRadio}")
        val subtitle = listOf(entry.provider.label, entry.subtitle).filter(String::isNotBlank).joinToString(" · ")
        CarRow("$parent/e$key", entry.title, subtitle, entry.artwork, entry = entry)
    }.distinctBy(CarRow::id))

/** A host requesting one page should not materialize thousands of CarRows or artwork URIs. */
internal fun queueRows(
    queue: PlaybackQueue, repeat: QueueRepeat, access: CarAccess, parent: String, page: Int, size: Int,
): List<CarRow> {
    val current = queue.slots.getOrNull(queue.currentIndex) ?: return emptyList()
    val upcoming = queue.upcoming(repeat == QueueRepeat.All).filter(access::permits)
    val count = upcoming.count()
    val now = current.takeIf(access::permits)
    val visible = if (now != null) sequenceOf(now) + upcoming else upcoming
    return carSlice(parent, page, size, count + if (now != null) 1 else 0) { start, length ->
        visible.drop(start).take(length).map { slot ->
            val group = if (slot.id == current.id) "正在播放" else "即将播放 · $count 首"
            slot.track.carSongRow("$CAR_QUEUE/${slot.id}", group)
        }.toList()
    }
}

/** Shared flights are owned by the service. Detaching one browser must not cancel another waiter. */
internal class CarCache<K, V>(
    private val scope: CoroutineScope, private val capacity: Int = 32, private val ttl: Long = 300_000,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Snapshot<V>(val value: V, val at: Long)
    private class Flight<V>(val result: Deferred<V>, var users: Int = 0)
    private val snapshots = LinkedHashMap<K, Snapshot<V>>(16, .75f, true)
    private val flights = mutableMapOf<K, Flight<V>>()

    @Synchronized fun invalidate(matches: (K) -> Boolean = { true }) {
        snapshots.keys.removeAll(matches)
        flights.keys.filter(matches).forEach { flights.remove(it)?.result?.cancel() }
    }

    suspend fun get(key: K, load: suspend () -> V): V = get(key, true, load, load)

    suspend fun get(key: K, online: Boolean, offline: suspend () -> V, load: suspend () -> V): V {
        val flight = synchronized(this) {
            val prior = snapshots[key]
            if (prior != null && (!online || clock() - prior.at < ttl)) return prior.value
            if (!online) null else flights.getOrPut(key) {
                Flight(scope.async(Dispatchers.IO + CodaLogger.context(), start = CoroutineStart.LAZY) {
                    val value = runRequest { load() }.getOrElse { error ->
                        if (prior == null || error is SecurityException || error is IllegalArgumentException) throw error
                        CodaLogger.event(LogModule.AUTO, "catalog.cached", LogLevel.WARN, error = error)
                        return@async prior.value
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(this@CarCache) {
                        if (flights[key]?.result == coroutineContext[kotlinx.coroutines.Job]) {
                            snapshots[key] = Snapshot(value, clock())
                            if (snapshots.size > capacity) snapshots.remove(snapshots.keys.first())
                        }
                    }
                    value
                })
            }.also { it.users++ }
        } ?: return offline()
        try {
            return flight.result.await()
        } finally {
            synchronized(this) {
                if (--flight.users == 0 && flights[key] === flight) {
                    flights.remove(key)
                    flight.result.cancel()
                }
            }
        }
    }
}
