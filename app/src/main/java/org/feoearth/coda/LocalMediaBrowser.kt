// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata

/** All methods run off the player looper. External controllers can select a known media ID
 * but cannot supply playback URLs, offline scopes or serialized Track extras. */
internal class LocalMediaBrowser(private val library: Library, private val music: LocalMusicRepository) {
    // Map opaque ids of migrated SAF tracks back to index keys only inside the service.
    private val issued = android.util.LruCache<String, String>(4096)

    private fun expose(track: Track): MediaItem {
        issued.put(track.systemId(), track.id)
        return track.libraryItem()
    }

    fun songs(query: String = ""): List<Track> = buildList {
        var offset = 0
        do {
            val page = music.index.page(LocalQuery(search = query), offset, 512, playableOnly = true)
            page.songs.forEach { add(it.track) }
            offset += page.songs.size
        } while (page.more && page.songs.isNotEmpty())
    }

    private val shelves = listOf(LocalShelf.Songs, LocalShelf.Recent, LocalShelf.Albums, LocalShelf.Artists,
        LocalShelf.Genres, LocalShelf.Folders, LocalShelf.Playlists)
    private fun key(shelf: LocalShelf) = "coda.local.${shelf.name}"
    private fun folder(id: String, title: String) = MediaItem.Builder().setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setIsBrowsable(true).setIsPlayable(false)
            .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED).build()).build()

    private fun root() = listOf(folder("coda.favorites", "本地收藏")) + shelves.map {
        folder(key(it), music.index.resources.getString(if (it == LocalShelf.Songs) R.string.nav_local_music else it.label))
    }

    fun children(parent: String, page: Int, size: Int): List<MediaItem> {
        val offset = offset(page, size)
        val limit = size.coerceAtMost(CAR_MAX_PAGE)
        if (parent == LIBRARY_ROOT) return root().drop(offset).take(limit)
        if (parent == "coda.favorites") return music.resolve(library.tracks(Library.FAVORITES).drop(offset).take(limit))
            .filter { visible(it, library.preferences.mediaAccounts().keys.toList()) }.map(::expose)
        val shelf = requireNotNull(shelves.find { key(it) == parent.substringBefore('/') })
        val group = if ('/' in parent) Uri.decode(parent.substringAfter('/')) else null
        val result = music.index.page(LocalQuery(shelf, group), offset, limit, playableOnly = true)
        return if (result.groups.isNotEmpty()) result.groups.map {
            folder(key(shelf) + "/" + Uri.encode(it.key), listOf(it.title, it.subtitle).filter(String::isNotBlank).joinToString(" · "))
        } else result.songs.map { expose(it.track) }
    }

    fun searchCount(query: String) = music.index.searchCount(query)
    fun search(query: String, page: Int, size: Int) = music.index.page(LocalQuery(search = query),
        offset(page, size), size.coerceAtMost(CAR_MAX_PAGE), playableOnly = true).songs.map { expose(it.track) }

    fun track(id: String): Track? {
        val key = issued.get(id) ?: id
        val local = music.index.find(key, visibleOnly = true)
        if (local != null) return local.track.takeIf { it.systemId() == id && !it.privateCloud }
        val providers = library.preferences.mediaAccounts().keys.toList()
        return music.resolve(library.tracks(Library.FAVORITES)).firstOrNull { it.systemId() == id && visible(it, providers) }
    }

    fun item(id: String): MediaItem? = root().find { it.mediaId == id } ?: track(id)?.let(::expose)

    private fun offset(page: Int, size: Int): Int {
        require(page >= 0 && size > 0)
        return (page.toLong() * size.coerceAtMost(CAR_MAX_PAGE)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
