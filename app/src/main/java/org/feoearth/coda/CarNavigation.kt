// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException

internal sealed interface CarSelection {
    data class ListStart(val songs: List<CarSong>, val index: Int, val radio: RadioState? = null) : CarSelection
    data class Advance(val current: String) : CarSelection
    data class Slot(val id: String, val resume: Boolean) : CarSelection
}

// No account, player or catalog read is needed to validate a root or a tab subscription.
internal const val AUTO_OFFLINE = "auto/offline"
internal const val AUTO_RECENT = "auto/recent"
private const val AUTO_OFFLINE_LIBRARY = "auto/offline-library"

internal fun carLandingItem(id: String): CarRow? = when (id) {
    CAR_ROOT -> CarRow(id, "Coda 音乐")
    AUTO_OFFLINE, AUTO_OFFLINE_LIBRARY -> CarRow(id, "离线音乐")
    AUTO_RECENT -> CarRow(id, "最近播放")
    "auto/more1", "auto/more2", "auto/more3" -> carTabs(id.last().digitToInt()).last()
    else -> carTabs.firstOrNull { it.id == id }
}

internal inline fun carLandingPage(
    id: String, limit: Int, tabs: List<CarRow> = carTabs, menu: (String) -> List<CarRow>,
): CarPage? = when (id) {
    CAR_ROOT -> CarPage(carTabs(limit, tabs))
    "auto/more1", "auto/more2", "auto/more3" -> CarPage(tabs.drop(id.last().digitToInt() - 1))
    AUTO_OFFLINE, AUTO_OFFLINE_LIBRARY -> if (limit == 1 && id == AUTO_OFFLINE) {
        CarPage(listOf(CarRow(AUTO_OFFLINE_LIBRARY, "离线音乐")))
    } else CarPage(listOf(CarRow(CAR_LOCAL, "本地音乐"), CarRow(CAR_DOWNLOADS, "离线下载")))
    CAR_HOME, CAR_EXPLORE, CAR_RADIO, CAR_MINE -> CarPage(menu(id))
    else -> null
}

/** Per-request player snapshot. Never touch a Player or an Activity from a catalog worker. */
internal class CarNavigation(
    val access: CarAccess, private val queue: PlaybackQueue, private val repeat: QueueRepeat,
    private val playing: Boolean, private val catalog: CarCatalog,
) {
    private val current = queue.slots.getOrNull(queue.currentIndex)?.takeIf(access::permits)
    private val mode = current?.radio?.takeIf { it.allowed(access) }?.mode
    private fun menu(id: String) = carMenu(id, access, current?.track, mode, playing)

    suspend fun rows(parent: String, limit: Int, page: Int, size: Int): List<CarRow> =
        when (parent.substringBefore('~')) {
            CAR_LOCAL -> catalog.localRows(parent, page, size, access)
            CAR_QUEUE -> queueRows(queue, repeat, access, parent, page, size)
            else -> children(parent, limit).slice(parent, page, size)
        }

    suspend fun children(parent: String, limit: Int = 4): CarPage {
        require(parent.length <= 1300)
        val id = parent.substringBefore('~')
        carLandingPage(id, limit, menu = ::menu)?.let { return it }
        return when (id) {
            CAR_QUEUE -> CarPage(queueRows(queue, repeat, access, CAR_QUEUE, 0, CAR_MAX_PAGE))
            else -> {
                val container = id.substringBeforeLast('/')
                if (container != "auto") {
                    require(container.count { it == '/' } == 1 && id.substringAfterLast('/').matches(ENTRY))
                    val entry = requireNotNull(children(container).find(id).entry)
                    catalog.page(id, access, entry)
                } else catalog.page(id, access)
            }
        }
    }

    /** Older releases exposed bare track IDs from these two lists. Never interpret one as a URI. */
    private suspend fun legacy(id: String): CarSong {
        require(id.isNotBlank() && '/' !in id)
        for (parent in listOf(CAR_FAVORITES, CAR_LOCAL)) {
            children(parent).songs.firstOrNull { it.track.id == id }?.let { return it }
        }
        throw IllegalArgumentException("已失效的媒体 ID")
    }

    suspend fun item(id: String): CarRow {
        require(id.length <= 1300)
        carLandingItem(id)?.let { return it }
        if (!id.startsWith("auto/")) {
            val track = legacy(id).track
            return track.carSongRow(id)
        }
        if ('~' in id) {
            val base = id.substringBefore('~')
            val offset = requireNotNull(id.substringAfter('~').toIntOrNull())
            val total = when (base) {
                CAR_LOCAL -> catalog.localCount() + 1
                CAR_QUEUE -> queue.upcoming(repeat == QueueRepeat.All).count(access::permits) + if (current != null) 1 else 0
                else -> children(base).rows.size
            }
            require(offset in 1 until total)
            return CarRow(id, "更多", "还有 ${total - offset} 项")
        }
        if (id.startsWith("$CAR_QUEUE/")) {
            val requested = id.removePrefix("$CAR_QUEUE/")
            val slot = queue.slots.firstOrNull { it.id == requested } ?: throw IllegalArgumentException()
            require(access.permits(slot))
            return slot.track.carSongRow(id)
        }
        if (id.count { it == '/' } > 1) return children(id.substringBeforeLast('/')).find(id)
        if ('!' in id) {
            carCursors(id, access)
            return CarRow(id, "更多")
        }
        parseCarSearch(id)?.let { (query, kind) -> return CarRow(id, "搜索${kind.label}", query) }
        return (menu(CAR_HOME) + menu(CAR_MINE) +
            menu(CAR_EXPLORE) + menu(CAR_RADIO)).firstOrNull { it.id == id } ?: throw IllegalArgumentException()
    }

    suspend fun select(id: String): CarSelection {
        require(id.length <= 1300 && '~' !in id)
        if (!id.startsWith("auto/")) return CarSelection.ListStart(listOf(legacy(id)), 0)
        if (id.startsWith("$CAR_QUEUE/")) {
            item(id)
            val slot = id.substringAfterLast('/')
            return CarSelection.Slot(slot, slot == queue.currentId)
        }
        if (id.startsWith("auto/heartbeat-")) {
            item(id)
            return CarSelection.ListStart(catalog.heartbeat(access, MusicProvider.of(id.substringAfter("auto/heartbeat-"))), 0)
        }
        if (id.startsWith("auto/fm-")) {
            item(id)
            val requested = RadioMode.entries.first { it.id(access) == id }
            if (mode == requested && current != null) {
                if (!playing) return CarSelection.Slot(current.id, true)
                return CarSelection.Advance(current.id)
            }
            val radio = RadioState(requested, carDigest(requireNotNull(access.uid(requested.provider))))
            val (tracks, next) = radio.fetch()
            return CarSelection.ListStart(tracks.map { CarSong(it) }, 0, next)
        }
        val page = children(id.substringBeforeLast('/'))
        val row = page.find(id)
        return CarSelection.ListStart(page.songs, requireNotNull(row.index))
    }

    suspend fun voice(request: MediaQuery): CarSelection {
        val query = request.searchTerm
        if (query.isBlank()) {
            if (request.shuffle) {
                val slots = queue.slots.filter { access.permits(it) && it.radio == null }
                if (slots.isNotEmpty()) return CarSelection.Slot(slots.random().id, false)
            } else if (current != null) return CarSelection.Slot(current.id, true)
            for (key in listOf(CAR_RECENT, CAR_FAVORITES, CAR_DOWNLOADS, CAR_LOCAL)) {
                val songs = runRequest { children(key).songs }.getOrNull().orEmpty()
                if (songs.isNotEmpty()) return CarSelection.ListStart(songs, 0)
            }
            menu(CAR_RADIO).firstOrNull()?.let { return select(it.id) }
            throw IOException("暂无可播放的音乐")
        }
        if (request.favorites) {
            return CarSelection.ListStart(children(CAR_FAVORITES).songs, 0)
        }
        if (!request.structured && request.kind == CatalogKind.Songs) {
            val action = (menu(CAR_RADIO) + menu(CAR_HOME)).firstOrNull {
                it.playable && (it.title == query || it.subtitle + it.title == query)
            }
            if (action != null) return select(action.id)
            if (query in listOf("私人FM", "私人 FM", "私人漫游", "漫游")) {
                val target = menu(CAR_RADIO).firstOrNull { it.group != null } ?: menu(CAR_RADIO).firstOrNull()
                if (target != null) return select(target.id)
            }
            val named = (menu(CAR_MINE) + menu(CAR_HOME)).firstOrNull { it.title == query }
            if (named != null && named.id !in setOf(CAR_QUEUE, CAR_RADIO)) {
                val data = children(named.id)
                if (data.songs.isNotEmpty()) return CarSelection.ListStart(data.songs, 0)
                data.rows.firstOrNull { it.entry != null }?.let { return CarSelection.ListStart(children(it.id).songs, 0) }
            }
        }
        if (request.kind == CatalogKind.Playlists && access.accounts.isNotEmpty()) {
            for (key in listOf("auto/created", "auto/saved")) {
                val match = runRequest { children(key) }.getOrNull()?.rows?.firstOrNull { it.title.equals(query, true) }
                if (match != null) return CarSelection.ListStart(children(match.id).songs, 0)
            }
        }
        catalog.localRecording(request, access)?.let { return CarSelection.ListStart(listOf(it), 0) }
        val page = children(carSearchId(query, request.kind))
        if (page.songs.isNotEmpty()) {
            val matching = page.songs.filter { request.matches(it.track) }
            if (matching.isEmpty()) throw IOException("没有匹配的曲目")
            return CarSelection.ListStart(matching, 0)
        }
        val first = page.rows.filter { it.entry != null && it.title.contains(query, true) }.maxByOrNull {
            (if (it.title.equals(query, true)) 2 else 0) +
                if (request.artist.isNotEmpty() && it.subtitle.contains(request.artist, true)) 1 else 0
        } ?: throw IOException("没有匹配的音乐")
        val tracks = children(first.id).songs
        if (request.artist.isNotEmpty() && tracks.none { it.track.artist.contains(request.artist, true) }) {
            throw IOException("没有匹配的歌手")
        }
        return CarSelection.ListStart(tracks, 0)
    }

    companion object {
        private val ENTRY = Regex("e[0-9a-f]{32}")
    }
}
