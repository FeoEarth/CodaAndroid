// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.database.Cursor
import org.json.JSONObject

// ASCII-encoded overlapping pairs give FTS4 substring candidates even for unsegmented CJK.
// Only hex and a generated prefix operator reach MATCH. instr verifies order and punctuation.
private fun gram(a: Char, b: Char?) = "x" + a.code.toString(16) + "y" + (b?.code?.toString(16) ?: "")

internal fun musicGrams(text: String): String = buildString {
    for (i in text.indices) if (!text[i].isWhitespace()) {
        append(gram(text[i], text.getOrNull(i + 1))).append(' ')
    }
}

private val spaces = Regex("\\s+")
private const val songColumns = "s.payload,f.uri,f.alive"
private fun Cursor.song(): LocalSong {
    val track = Track.fromJson(JSONObject(getString(0)))
    return LocalSong(if (track.localUri == getString(1)) track else track.copy(localUri = getString(1)),
        getInt(2) != 0, if (columnCount in 4..5 && !isNull(3)) getLong(3) else null)
}

internal fun LocalMusicIndex.page(query: LocalQuery, offset: Int = 0, limit: Int = 80,
    playableOnly: Boolean = false): LocalPage {
    require(offset >= 0 && limit in 1..512)
    val db = readableDatabase
    val (shelf, group, search) = query
    val words = search.take(128).musicKey().split(spaces).filter(String::isNotEmpty).take(12)
    val args = mutableListOf<String>()
    val where = mutableListOf("s.hidden=0", "s.retired=0")
    var from = "songs s JOIN files f USING(fid)"
    var order = "s.title COLLATE NOCASE,s.seq"
    var position = "NULL"
    if (shelf == LocalShelf.Playlists && group == null) {
        val filters = words.joinToString("") {
            args.add(it)
            " AND instr(lower(p.title),?)>0"
        }
        return db.rawQuery("""SELECT p.pid,p.title,COUNT(s.id),MIN(s.artwork) FROM playlists p
            LEFT JOIN members m USING(pid) LEFT JOIN songs s ON s.id=m.song AND s.hidden=0 AND s.retired=0
            WHERE 1=1$filters GROUP BY p.pid ORDER BY p.pid DESC LIMIT ${limit + 1} OFFSET $offset""",
            args.toTypedArray()).use { rows ->
            val result = buildList {
                while (size < limit && rows.moveToNext())
                    add(LocalGroup(rows.getString(0), rows.getString(1), "", rows.getInt(2), rows.getString(3)))
            }
            LocalPage(groups = result, more = rows.moveToNext())
        }
    }
    searchFilter(words, where, args)
    if (playableOnly) where += "f.alive=1"
    if (shelf != LocalShelf.Playlists) where += if (shelf == LocalShelf.Images) "s.image=1" else "s.image=0"
    val key = when (shelf) {
        LocalShelf.Albums -> "s.albumKey"
        LocalShelf.Artists -> "s.artist COLLATE NOCASE"
        LocalShelf.Folders -> "f.folder"
        LocalShelf.Genres -> "s.genre COLLATE NOCASE"
        LocalShelf.Duplicates -> "s.recording"
        LocalShelf.Playlists -> "m.pid"
        else -> null
    }
    when (shelf) {
        LocalShelf.Missing -> where += "f.alive=0"
        LocalShelf.Recent -> order = "s.added DESC,s.seq DESC"
        LocalShelf.Albums -> order = "s.disc,s.number,s.title COLLATE NOCASE,s.seq"
        LocalShelf.Folders, LocalShelf.Artists -> order = "s.albumKey,s.disc,s.number,s.title COLLATE NOCASE,s.seq"
        LocalShelf.Playlists -> {
            from += " JOIN members m ON m.song=s.id"
            order = "m.pos"
            position = "m.pos"
        }
        else -> Unit
    }
    if (group != null && key != null) {
        where += "$key=?"
        args += group
    }
    val filter = where.joinToString(" AND ")
    val bounds = "LIMIT ${limit + 1} OFFSET $offset"
    if (query.grouped) {
        val title = when (shelf) {
            LocalShelf.Albums -> "s.album"
            LocalShelf.Duplicates -> "s.title"
            else -> requireNotNull(key)
        }
        val subtitle = when (shelf) {
            LocalShelf.Albums -> "s.albumArtist"
            LocalShelf.Duplicates -> "s.artist"
            else -> "''"
        }
        val having = if (shelf == LocalShelf.Duplicates) "HAVING COUNT(*)>1" else ""
        return db.rawQuery("""SELECT $key,$title,$subtitle,COUNT(*),MIN(s.artwork)
            FROM $from WHERE $filter GROUP BY $key $having ORDER BY 2 COLLATE NOCASE,1 $bounds""",
            args.toTypedArray()).use { rows ->
            val groups = buildList {
                while (size < limit && rows.moveToNext()) add(LocalGroup(rows.getString(0),
                    rows.getString(1).ifBlank { resources.getString(R.string.nav_unknown, resources.getString(shelf.label)) }, rows.getString(2), rows.getInt(3), rows.getString(4)))
            }
            LocalPage(groups = groups, more = rows.moveToNext())
        }
    }
    return db.rawQuery("SELECT $songColumns,$position FROM $from WHERE $filter ORDER BY $order $bounds",
        args.toTypedArray()).use { rows ->
        val songs = buildList { while (size < limit && rows.moveToNext()) add(rows.song()) }
        LocalPage(songs = songs, more = rows.moveToNext())
    }
}

internal fun LocalMusicIndex.details(id: String): LocalDetails? = readableDatabase.first(
    """SELECT $songColumns,tags,overrides,cue,folder,bytes FROM songs s JOIN files f USING(fid) WHERE s.id=?""", id) {
    val raw = LocalTags.read(JSONObject(it.getString(3)))
    val cue = it.getString(5)?.let { json -> LocalTags.readFields(JSONObject(json)) }.orEmpty()
    val tags = raw.copy(values = raw.values + cue)
    val edits = it.getString(4)?.let { json -> LocalTags.readFields(JSONObject(json)) }.orEmpty()
    LocalDetails(it.song().track, tags, tags.values + edits, edits.isNotEmpty(), it.getString(6), it.getLong(7), it.getInt(2) != 0)
}

internal fun LocalMusicIndex.find(id: String, visibleOnly: Boolean = false): LocalSong? {
    val filter = if (visibleOnly) " AND s.hidden=0 AND s.retired=0 AND f.alive=1" else ""
    return readableDatabase.first("SELECT $songColumns FROM songs s JOIN files f USING(fid) WHERE id=?$filter", id) { it.song() }
}

internal fun LocalMusicIndex.resolve(tracks: List<Track>): List<Track> {
    val ids = tracks.asSequence().filter { it.localUri != null }.map { it.id }.distinct().toList()
    if (ids.isEmpty()) return tracks
    val lookup = mutableMapOf<String, Track>()
    for (batch in ids.chunked(300)) {
        val keys = batch.joinToString(",") { "?" }
        readableDatabase.rawQuery("SELECT $songColumns FROM songs s JOIN files f USING(fid) WHERE id IN ($keys)",
            batch.toTypedArray()).use { cursor ->
            while (cursor.moveToNext()) {
                val track = cursor.song().track
                lookup[track.id] = track
            }
        }
    }
    return tracks.map { lookup[it.id] ?: it }
}

internal fun LocalMusicIndex.createPlaylist(title: String, songs: List<String> = emptyList()): String =
    writableDatabase.atomic {
        require(title.trim().length in 1..120)
        val id = compileStatement("INSERT INTO playlists(title) VALUES(?)").use {
            it.bindString(1, title.trim())
            it.executeInsert().toString()
        }
        compileStatement("INSERT INTO members VALUES(?,?,?)").use { stmt ->
            stmt.bindString(1, id)
            songs.forEachIndexed { index, song ->
                stmt.bindLong(2, index.toLong())
                stmt.bindString(3, song)
                stmt.executeInsert()
            }
        }
        id
    }

internal fun LocalMusicIndex.addMember(pid: String, id: String) {
    writableDatabase.execSQL("""INSERT INTO members(pid,pos,song)
        SELECT ?,COALESCE(MAX(pos)+1,0),? FROM members WHERE pid=?""", arrayOf(pid, id, pid))
}

internal fun LocalMusicIndex.removeMember(pid: String, pos: Long) {
    writableDatabase.delete("members", "pid=? AND pos=?", arrayOf(pid, pos.toString()))
}

internal fun LocalMusicIndex.deletePlaylist(pid: String) {
    writableDatabase.delete("playlists", "pid=?", arrayOf(pid))
}

/** A playlist is data, never authority to open arbitrary file paths, URIs or network streams. */
internal fun LocalMusicIndex.matchExisting(path: String, folder: String? = null, part: Int = 0): LocalSong? {
    val normalized = path.replace('\\', '/').removePrefix("./")
    val name = normalized.substringAfterLast('/')
    if (name.isBlank() || normalized.contains('\u0000')) return null
    val args = mutableListOf(part.toString())
    val byUri = normalized.startsWith("content://")
    val filter = if (byUri) {
        args += normalized
        "f.fid IN (SELECT fid FROM links WHERE uri=?)"
    } else {
        if (normalized.contains("://")) return null
        args += name
        "f.name=? COLLATE NOCASE"
    }
    val targetFolder = normalized.substringBeforeLast('/', "").ifEmpty { folder.orEmpty() }
    var any: LocalSong? = null
    var exact: LocalSong? = null
    var count = 0
    var matched = 0
    readableDatabase.rawQuery("""SELECT $songColumns,NULL,f.folder FROM songs s JOIN files f USING(fid)
        WHERE s.part=? AND s.hidden=0 AND s.retired=0 AND $filter""", args.toTypedArray()).use { rows ->
        while (rows.moveToNext()) {
            count++
            if (count == 1) { any = rows.song() }
            val parent = rows.getString(4)
            if (targetFolder.isNotBlank() && (targetFolder.equals(parent, true) ||
                    targetFolder.endsWith("/$parent", true) || parent.endsWith("/$targetFolder", true))) {
                if (++matched > 1) return null
                exact = rows.song()
            }
        }
    }
    return exact ?: any?.takeIf { count == 1 && folder == null }
}

private fun searchFilter(words: List<String>, where: MutableList<String>, args: MutableList<String>) {
    if (words.isNotEmpty()) {
        val match = words.flatMap { word ->
            if (word.length == 1) listOf(gram(word[0], null) + "*")
            else (0 until word.lastIndex).let { pairs ->
                val selected = if (pairs.count() <= 5) pairs.toList()
                else listOf(0, 1, pairs.last / 2, pairs.last - 1, pairs.last)
                selected.map { gram(word[it], word[it + 1]) }
            }
        }.distinct().take(20)
        where += "s.seq IN (SELECT docid FROM terms WHERE terms MATCH ?)"
        args += match.joinToString(" ")
        for (word in words) {
            where += "instr(s.search,?)>0"
            args += word
        }
    }
}

internal fun LocalMusicIndex.searchCount(search: String): Int {
    val where = mutableListOf("s.hidden=0", "s.retired=0", "s.image=0", "f.alive=1")
    val args = mutableListOf<String>()
    searchFilter(search.take(128).musicKey().split(spaces).filter(String::isNotEmpty).take(12), where, args)
    return readableDatabase.first("SELECT COUNT(*) FROM songs s JOIN files f USING(fid) WHERE ${where.joinToString(" AND ")}",
        *args.toTypedArray()) { it.getInt(0) } ?: 0
}
