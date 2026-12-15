// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.SearchManager
import android.os.Bundle
import android.provider.MediaStore

private const val MAX_QUERY = 250
private val WHITESPACE = Regex("\\s+")

private val command = Regex("^(?:播放|听一首|搜索|搜一下|search for |play |随机播放|随机听|shuffle(?: play)? )", RegexOption.IGNORE_CASE)
private val shuffleCommand = Regex("^(?:随机播放|随机听|shuffle(?: |$))", RegexOption.IGNORE_CASE)
private val resumeCommands = setOf("继续", "继续播放", "继续播放音乐", "播放音乐", "播放", "resume", "resume playback", "play music", "play")
private val shuffleCommands = setOf("随机播放", "随机听", "随机播放音乐", "shuffle", "shuffle play", "shuffle music")
private val favoriteLists = setOf("收藏", "我的收藏", "我喜欢的音乐", "favorites", "favourites")
private val artistMusic = Regex("^(.+?)的(?:歌|歌曲|音乐)$")
private val byArtist = Regex("^(.+?) by (.+)$", RegexOption.IGNORE_CASE)
private val categories = mapOf(
    "歌手" to CatalogKind.Artists, "artist " to CatalogKind.Artists,
    "专辑" to CatalogKind.Albums, "album " to CatalogKind.Albums,
    "歌单" to CatalogKind.Playlists, "playlist " to CatalogKind.Playlists,
    "歌曲" to CatalogKind.Songs, "song " to CatalogKind.Songs,
)

// Android still sends the legacy MediaStore playlist fields in structured assistant requests.
@Suppress("DEPRECATION")
internal data class MediaQuery(
    val query: String, val focus: String, val title: String, val artist: String, val album: String,
    val playlist: String, val genre: String,
) {
    val structured = title.isNotEmpty() || album.isNotEmpty() || artist.isNotEmpty() ||
        playlist.isNotEmpty() || genre.isNotEmpty()
    private val plain = query.lowercase()
    val shuffle = shuffleCommand.containsMatchIn(query) && !title.equals(query, true)
    private val words = query.replaceFirst(command, "").trim()
    private val category = categories.keys.firstOrNull { words.startsWith(it, true) && words.length > it.length }
    private val spoken = when {
        !structured && (plain in resumeCommands || plain in shuffleCommands) -> ""
        category != null -> words.drop(category.length).trim()
        else -> words
    }
    val kind = when {
        focus == MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> CatalogKind.Artists
        focus == MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> CatalogKind.Albums
        focus == MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE || playlist.isNotEmpty() -> CatalogKind.Playlists
        focus == MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE -> CatalogKind.Playlists
        title.isNotEmpty() || focus == MediaStore.Audio.Media.ENTRY_CONTENT_TYPE -> CatalogKind.Songs
        album.isNotEmpty() -> CatalogKind.Albums
        artist.isNotEmpty() -> CatalogKind.Artists
        genre.isNotEmpty() -> CatalogKind.Playlists
        spoken.lowercase() in favoriteLists -> CatalogKind.Playlists
        else -> category?.let(categories::get) ?: CatalogKind.Songs
    }
    val keyword = when (kind) {
        CatalogKind.Playlists -> playlist.ifBlank { genre }
        CatalogKind.Albums -> album
        CatalogKind.Artists -> artist
        CatalogKind.Songs -> listOf(title, artist, album, genre).filter(String::isNotBlank).joinToString(" ")
    }.ifBlank { spoken }.take(MAX_QUERY)
    // The provider search and the subsequent match must agree on the recording.
    val searchTerm = if (kind == CatalogKind.Songs) title.ifBlank { keyword } else keyword
    val resume get() = keyword.isEmpty()
    val favorites get() = kind == CatalogKind.Playlists && keyword.lowercase() in favoriteLists
    private val tokens = keyword.split(' ')

    fun bundle() = Bundle().apply {
        putString(SearchManager.QUERY, query)
        putString(MediaStore.EXTRA_MEDIA_FOCUS, focus)
        putString(MediaStore.EXTRA_MEDIA_TITLE, title)
        putString(MediaStore.EXTRA_MEDIA_ARTIST, artist)
        putString(MediaStore.EXTRA_MEDIA_ALBUM, album)
        putString(MediaStore.EXTRA_MEDIA_PLAYLIST, playlist)
        putString(MediaStore.EXTRA_MEDIA_GENRE, genre)
    }

    fun matches(track: Track): Boolean {
        fun String.has(value: String) = value.isEmpty() || contains(value, ignoreCase = true)
        return when (kind) {
            CatalogKind.Albums -> track.album.has(keyword) && track.artist.has(artist)
            CatalogKind.Artists -> track.artist.has(keyword)
            CatalogKind.Playlists -> false
            CatalogKind.Songs -> track.title.has(title) && track.artist.has(artist) && track.album.has(album) &&
                (structured || tokens.all { track.title.has(it) || track.artist.has(it) || track.album.has(it) })
        }
    }

    companion object {
        fun parse(raw: String?, extras: Bundle?): MediaQuery? = runCatching {
            fun String.clean(): String {
                require(length <= MAX_QUERY && none(Char::isISOControl))
                return trim().replace(WHITESPACE, " ")
            }
            fun field(name: String): String {
                if (extras == null || !extras.containsKey(name)) return ""
                val value = extras.get(name) ?: return ""
                require(value is CharSequence && value.length <= MAX_QUERY)
                return value.toString().clean()
            }
            val text = raw?.clean().orEmpty()
            val query = text.ifEmpty { field(SearchManager.QUERY) }
            val request = MediaQuery(query, field(MediaStore.EXTRA_MEDIA_FOCUS), field(MediaStore.EXTRA_MEDIA_TITLE),
                field(MediaStore.EXTRA_MEDIA_ARTIST), field(MediaStore.EXTRA_MEDIA_ALBUM),
                field(MediaStore.EXTRA_MEDIA_PLAYLIST), field(MediaStore.EXTRA_MEDIA_GENRE))
            if (!request.structured && request.focus.isEmpty() && request.category == null) {
                artistMusic.matchEntire(request.words)?.let { return@runCatching request.copy(artist = it.groupValues[1]) }
                byArtist.matchEntire(request.words)?.let {
                    val title = it.groupValues[1].takeUnless { word -> word.lowercase() in setOf("music", "songs") }.orEmpty()
                    return@runCatching request.copy(title = title, artist = it.groupValues[2])
                }
            }
            // Only an explicitly empty search or a recognized command can resume.
            // Whitespace, malformed fields and an anonymous MediaItem never mean "play".
            if (!request.resume) return@runCatching request
            val fallback = extras?.getCharSequence(SearchManager.QUERY)
            val empty = (raw == "" || raw == null && fallback != null) && fallback.isNullOrEmpty()
            request.takeIf { !it.structured && (empty || it.plain in resumeCommands || it.plain in shuffleCommands) }
        }.getOrNull()
    }
}
