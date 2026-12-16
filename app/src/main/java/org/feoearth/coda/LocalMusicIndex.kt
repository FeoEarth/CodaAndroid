// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.net.toUri
import org.json.JSONObject
import org.json.JSONTokener
import java.util.UUID

internal const val MANUAL_AUDIO = "manual"
internal const val DEVICE_AUDIO = "device"

internal data class LocalFile(
    val locator: String, val uri: String, val name: String, val folder: String, val size: Long, val modified: Long,
)
internal data class LocalProbe(val file: LocalFile, val tags: LocalTags? = null, val fingerprint: String? = null,
    val readable: Boolean = true)
internal data class ScanDelta(val added: Int, val changed: Int, val moved: Int, val missing: Int)

internal inline fun <T> SQLiteDatabase.atomic(block: SQLiteDatabase.() -> T): T {
    beginTransactionNonExclusive()
    return try { block().also { setTransactionSuccessful() } } finally { endTransaction() }
}

internal inline fun <T> SQLiteDatabase.first(sql: String, vararg args: String, read: (Cursor) -> T): T? =
    rawQuery(sql, args).use { if (it.moveToFirst()) read(it) else null }

internal fun SQLiteDatabase.value(sql: String, vararg args: String): String? = first(sql, *args) { it.getString(0) }

/** IO only. One writer (LocalMusicRepository); readers use WAL snapshots. Staging is deliberately
 * persistent: provider cursors needn't stay open in a DB transaction or be copied into the heap. */
internal class LocalMusicIndex(context: Context, name: String = "local-music.db") :
    SQLiteOpenHelper(context.applicationContext, name, null, 1) {
    internal val resources = context.applicationContext.resources
    private val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
    private val authority = context.packageName + ".localart"
    @Volatile private var migrated = false

    init { setWriteAheadLoggingEnabled(true) }

    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) = with(db) {
        execSQL("CREATE TABLE state (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        execSQL("""CREATE TABLE files (fid TEXT PRIMARY KEY, locator TEXT UNIQUE NOT NULL, uri TEXT NOT NULL,
            name TEXT NOT NULL, folder TEXT NOT NULL, bytes INTEGER, modified INTEGER, fingerprint TEXT,
            revision TEXT UNIQUE NOT NULL, tags TEXT NOT NULL, alive INTEGER NOT NULL DEFAULT 1)""")
        execSQL("CREATE INDEX file_fingerprint ON files(fingerprint)")
        execSQL("CREATE INDEX file_name ON files(name COLLATE NOCASE)")
        execSQL("CREATE INDEX file_folder ON files(folder)")
        execSQL("""CREATE TABLE links (source TEXT NOT NULL, fid TEXT REFERENCES files(fid),
            uri TEXT NOT NULL, alive INTEGER NOT NULL, stamp INTEGER, PRIMARY KEY(source,fid))""")
        execSQL("CREATE INDEX file_links ON links(fid,alive)")
        execSQL("CREATE INDEX link_uri ON links(uri)")
        execSQL("""CREATE TABLE songs (seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, fid TEXT REFERENCES files(fid),
            part INTEGER NOT NULL DEFAULT 0, cue TEXT, overrides TEXT, cover TEXT, added INTEGER NOT NULL,
            hidden INTEGER NOT NULL DEFAULT 0, retired INTEGER NOT NULL DEFAULT 0, image INTEGER NOT NULL DEFAULT 0,
            title TEXT, artist TEXT, album TEXT, albumKey TEXT, albumArtist TEXT, genre TEXT, disc INTEGER,
            number INTEGER, recording TEXT, artwork TEXT, payload TEXT, search TEXT, UNIQUE(fid,part))""")
        execSQL("CREATE INDEX song_title ON songs(title COLLATE NOCASE,seq)")
        execSQL("CREATE INDEX song_album ON songs(albumKey,disc,number)")
        execSQL("CREATE INDEX song_artist ON songs(artist COLLATE NOCASE)")
        execSQL("CREATE INDEX song_genre ON songs(genre COLLATE NOCASE)")
        execSQL("CREATE INDEX song_recording ON songs(recording)")
        execSQL("CREATE INDEX song_added ON songs(added DESC,seq DESC)")
        execSQL("CREATE VIRTUAL TABLE terms USING fts4(grams, matchinfo=fts3)")
        execSQL("CREATE TABLE playlists (pid INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL)")
        execSQL("""CREATE TABLE members (pid INTEGER REFERENCES playlists(pid) ON DELETE CASCADE,
            pos INTEGER, song TEXT NOT NULL REFERENCES songs(id), PRIMARY KEY(pid,pos))""")
        execSQL("""CREATE TABLE pending (locator TEXT PRIMARY KEY, uri TEXT, name TEXT, folder TEXT, bytes INTEGER,
            modified INTEGER, tags TEXT, fingerprint TEXT, ok INTEGER)""")
        execSQL("CREATE INDEX pending_fingerprint ON pending(fingerprint)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("No migration from $oldVersion to $newVersion")
    }

    /** Keep the exact old blob as a recovery copy. A crash rolls back both rows and marker.
     * Decode one entry at a time, including unknown fields in the original backup. */
    @Synchronized fun open(): LocalMusicIndex {
        if (migrated) return this
        val db = writableDatabase
        if (db.value("SELECT value FROM state WHERE key='legacy'") == null) {
            val raw = prefs.getString(Library.LOCAL, null)
            db.atomic {
                val skipped = migrate(raw)
                execSQL("INSERT INTO state VALUES('legacy', ?)", arrayOf(skipped.toString()))
            }
        }
        migrated = true
        return this
    }

    private fun SQLiteDatabase.migrate(raw: String?): Int {
        if (raw.isNullOrBlank()) return 0
        val input = JSONTokener(raw)
        if (input.nextClean() != '[') return 1
        var skipped = 0
        while (true) {
            if (input.nextClean() == ']') return skipped
            input.back()
            val json = runCatching { input.nextValue() as? JSONObject }.getOrNull()
            val old = json?.let { runCatching { Track.fromJson(it) }.getOrNull() }
            val uri = old?.localUri
            if (old == null || old.id.isBlank() || uri == null || uri.toUri().scheme !in listOf("content", "file")) {
                skipped++
            } else if (value("SELECT id FROM songs WHERE id=?", old.id) == null) {
                importLegacy(old, uri)
            }
            when (input.nextClean()) {
                ']' -> return skipped
                ',' -> continue
                else -> return skipped + 1
            }
        }
    }

    private fun SQLiteDatabase.importLegacy(old: Track, uri: String) {
        val fid = UUID.randomUUID().toString()
        val key = documentLocator(uri.toUri())
        val locator = if (value("SELECT fid FROM files WHERE locator=?", key) == null) key else "legacy:$fid"
        val file = LocalFile(locator, uri, old.localFilename ?: old.title, "手动导入", -1, -1)
        val tags = LocalTags(mapOf(LocalField.Title to old.title, LocalField.Artist to old.artist,
            LocalField.Album to old.album, LocalField.Isrc to old.isrc.orEmpty()), old.duration)
        storeFile(fid, LocalProbe(file, tags), true)
        link(MANUAL_AUDIO, fid, uri)
        createSong(fid, old.id, 0, null)
        project(fid, old)
    }

    fun skippedLegacy() = readableDatabase.value("SELECT value FROM state WHERE key='legacy'")?.toIntOrNull() ?: 0

    fun current(file: LocalFile, source: String = ""): Boolean = file.modified > 0 && file.size > 0 &&
        readableDatabase.value("""SELECT fid FROM files WHERE locator=? AND name=? AND bytes=? AND alive=1
            AND (modified=? OR EXISTS(SELECT 1 FROM links l WHERE l.fid=files.fid AND l.source=? AND l.alive=1 AND l.stamp=?))""",
            file.locator, file.name, file.size.toString(), file.modified.toString(), source, file.modified.toString()) != null

    fun beginScan() { writableDatabase.delete("pending", null, null) }

    fun stage(probes: List<LocalProbe>) = writableDatabase.atomic {
        compileStatement("INSERT OR REPLACE INTO pending VALUES(?,?,?,?,?,?,?,?,?)").use { insert ->
            for ((file, tags, fingerprint, readable) in probes) {
                insert.clearBindings()
                insert.bindString(1, file.locator)
                insert.bindString(2, file.uri)
                insert.bindString(3, file.name)
                insert.bindString(4, file.folder)
                insert.bindLong(5, file.size)
                insert.bindLong(6, file.modified)
                if (tags != null) insert.bindString(7, tags.json().toString())
                if (fingerprint != null) insert.bindString(8, fingerprint)
                insert.bindLong(9, if (readable) 1 else 0)
                insert.executeInsert()
            }
        }
    }

    private fun SQLiteDatabase.link(source: String, fid: String, uri: String, stamp: Long = -1) {
        execSQL("INSERT OR REPLACE INTO links VALUES(?,?,?,1,?)", arrayOf<Any>(source, fid, uri, stamp))
    }

    private fun SQLiteDatabase.storeFile(fid: String, probe: LocalProbe, new: Boolean) {
        val (file, tags, fingerprint) = probe
        val values = ContentValues().apply {
            put("fid", fid)
            put("locator", file.locator)
            put("uri", file.uri)
            put("name", file.name)
            put("folder", file.folder)
            put("bytes", file.size)
            put("modified", file.modified)
            put("fingerprint", fingerprint)
            put("revision", UUID.randomUUID().toString())
            put("tags", requireNotNull(tags).json().toString())
            put("alive", 1)
        }
        if (new) insertOrThrow("files", null, values) else update("files", values, "fid=?", arrayOf(fid))
    }

    private fun SQLiteDatabase.createSong(fid: String, id: String, part: Int, cue: String?) {
        execSQL("INSERT INTO songs(fid,id,part,cue,added) VALUES(?,?,?,?,?)",
            arrayOf<Any?>(fid, id, part, cue, System.currentTimeMillis()))
    }

    private fun SQLiteDatabase.refreshAccess(source: String) {
        // A denied grant must not shadow another, still usable grant to this file.
        execSQL("""UPDATE files SET alive=EXISTS(SELECT 1 FROM links l WHERE l.fid=files.fid AND l.alive=1),
            uri=COALESCE((SELECT uri FROM links l WHERE l.fid=files.fid AND l.alive=1
                ORDER BY CASE source WHEN 'device' THEN 2 WHEN 'manual' THEN 1 ELSE 0 END LIMIT 1),uri)
            WHERE fid IN (SELECT fid FROM links WHERE source=?) AND NOT EXISTS
                (SELECT 1 FROM links l WHERE l.fid=files.fid AND l.uri=files.uri AND l.alive=1 AND files.alive=1)""",
            arrayOf(source))
    }

    fun revoke(source: String) = writableDatabase.atomic {
        execSQL("UPDATE links SET alive=0 WHERE source=?", arrayOf(source))
        refreshAccess(source)
    }

    fun manualDocuments(): List<String> = readableDatabase.rawQuery(
        "SELECT uri FROM links WHERE source='manual'", null).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0)) }
    }

    /** Commit only a fully enumerated source. A null cursor, cancellation or provider failure
     * never implies deletion. Missing rows remain available for repair, playlists and history. */
    fun finishScan(source: String, reconcile: Boolean, repair: String? = null): ScanDelta = writableDatabase.atomic {
        var added = 0
        var changed = 0
        var moved = 0
        val missing = compileStatement("""UPDATE links SET alive=0 WHERE source=? AND alive=1 AND fid IN
            (SELECT f.fid FROM files f LEFT JOIN pending p ON f.locator=p.locator WHERE p.ok=0
                ${if (reconcile) "OR p.locator IS NULL" else ""})""").use {
            it.bindString(1, source)
            it.executeUpdateDelete()
        }
        if (missing > 0) refreshAccess(source)
        val selected = repair?.let {
            requireNotNull(value("SELECT fid FROM songs JOIN files USING(fid) WHERE id=? AND alive=0", it))
        }
        // Freeze the work set before changing links. A CursorWindow refill must not skip
        // rows because an earlier binding has changed and no longer satisfies a join.
        if (source != MANUAL_AUDIO || reconcile) {
            execSQL("""DELETE FROM pending WHERE tags IS NULL AND ok=1 AND EXISTS (
                SELECT 1 FROM files f JOIN links l ON l.fid=f.fid
                WHERE l.source=? AND l.alive=1 AND l.uri=pending.uri AND f.locator=pending.locator
                AND (l.source='manual' OR f.folder=pending.folder) AND l.stamp=pending.modified)""", arrayOf(source))
        }
        rawQuery("""SELECT p.*,f.fid FROM pending p LEFT JOIN files f ON f.locator=p.locator
            WHERE p.ok=1 ORDER BY p.rowid""", null).use { rows ->
            while (rows.moveToNext()) {
                val file = LocalFile(rows.getString(0), rows.getString(1), rows.getString(2), rows.getString(3),
                    rows.getLong(4), rows.getLong(5))
                val tags = rows.getString(6)?.let { LocalTags.read(JSONObject(it)) }
                val hash = rows.getString(7)
                val existing = rows.getString(9)
                require(selected == null || existing == null || existing == selected) { "该文件已在曲库中" }
                // Never merge two live copies. Ambiguous samples need an explicit user choice.
                val movedId = if (existing == null && hash != null) value("""
                    SELECT MIN(fid) FROM files WHERE fingerprint=? AND alive=0
                    AND (SELECT COUNT(*) FROM pending WHERE fingerprint=?)=1
                    AND NOT EXISTS(SELECT 1 FROM files other WHERE other.fingerprint=files.fingerprint AND other.alive=1)
                    AND NOT EXISTS(SELECT 1 FROM pending WHERE locator=files.locator)
                    GROUP BY fingerprint HAVING COUNT(*)=1""", hash, hash) else null
                val previous = existing ?: selected ?: movedId
                val fid = previous ?: UUID.randomUUID().toString()
                if (tags != null) {
                    val target = if (source == MANUAL_AUDIO && existing != null) {
                        // An overlapping single-document grant does not describe the parent directory.
                        file.copy(folder = value("SELECT folder FROM files WHERE fid=?", fid) ?: file.folder)
                    } else file
                    storeFile(fid, LocalProbe(target, tags, hash), previous == null)
                    when {
                        previous == null -> { createSong(fid, "local:$fid", 0, null); added++ }
                        existing == null -> moved++
                        else -> changed++
                    }
                    project(fid)
                } else if (source != MANUAL_AUDIO) {
                    execSQL("UPDATE files SET folder=? WHERE fid=? AND folder!=?", arrayOf(file.folder, fid, file.folder))
                }
                link(source, fid, file.uri, file.modified)
                if (source == MANUAL_AUDIO && !reconcile) execSQL("UPDATE songs SET hidden=0 WHERE fid=?", arrayOf(fid))
            }
        }
        refreshAccess(source)
        delete("pending", null, null)
        ScanDelta(added, changed, moved, (missing - moved).coerceAtLeast(0))
    }

    fun edit(id: String, edits: Map<LocalField, String>?) = writableDatabase.atomic {
        val fid = requireNotNull(value("SELECT fid FROM songs WHERE id=?", id))
        val original = requireNotNull(details(id)).tags.values
        val delta = edits?.filter { (k, v) -> original[k].orEmpty() != v }.orEmpty()
        require(delta.all { (key, value) -> key.valid(value) })
        execSQL("UPDATE songs SET overrides=? WHERE id=?", arrayOf(
            delta.takeIf { it.isNotEmpty() }?.let { LocalTags.fieldsJson(it).toString() }, id))
        project(fid)
    }

    fun setCover(id: String, key: String?): String? = writableDatabase.atomic {
        val fid = requireNotNull(value("SELECT fid FROM songs WHERE id=?", id))
        val previous = value("SELECT cover FROM songs WHERE id=?", id)
        execSQL("UPDATE songs SET cover=? WHERE id=?", arrayOf(key, id))
        project(fid)
        previous
    }

    fun hide(id: String) {
        writableDatabase.execSQL("UPDATE songs SET hidden=1 WHERE id=?", arrayOf(id))
    }

    fun artworkSource(revision: String) = readableDatabase.value(
        "SELECT uri FROM files WHERE revision=? AND alive=1", revision)

    fun applyCue(fid: String, parts: List<CuePart>) = writableDatabase.atomic {
        require(parts.isNotEmpty() && parts.distinctBy { it.number }.size == parts.size)
        val duration = LocalTags.read(JSONObject(requireNotNull(value("SELECT tags FROM files WHERE fid=?", fid)))).duration
        require(parts.all { duration == 0L || it.start < duration })
        val old = rawQuery("SELECT part,cue FROM songs WHERE fid=? AND part>0 AND retired=0", arrayOf(fid)).use { rows ->
            buildMap { while (rows.moveToNext()) put(rows.getInt(0), rows.getString(1)) }
        }
        if (old.size == parts.size && parts.all { old[it.number] == it.json().toString() }) return@atomic
        execSQL("UPDATE songs SET image=1 WHERE fid=? AND part=0", arrayOf(fid))
        execSQL("UPDATE songs SET retired=1 WHERE fid=? AND part>0", arrayOf(fid))
        for (part in parts) {
            val json = part.json().toString()
            val key = part.number.toString()
            if (value("SELECT id FROM songs WHERE fid=? AND part=?", fid, key) == null) {
                createSong(fid, "local:" + UUID.randomUUID(), part.number, json)
            } else execSQL("UPDATE songs SET retired=0,cue=? WHERE fid=? AND part=?", arrayOf(json, fid, key))
        }
        project(fid)
    }

    /** Materialize only the affected file's search and playback projections; user edits and
     * segment IDs live separately from provider metadata and survive a rescan. */
    private fun SQLiteDatabase.project(fid: String, legacy: Track? = null) {
        rawQuery("""SELECT seq,id,uri,name,tags,revision,cue,overrides,cover FROM files JOIN songs USING(fid)
            WHERE fid=?""", arrayOf(fid)).use { rows ->
            while (rows.moveToNext()) {
                val seq = rows.getLong(0)
                val id = rows.getString(1)
                val name = rows.getString(3)
                val revision = rows.getString(5)
                val cue = rows.getString(6)?.let(::JSONObject)
                val raw = LocalTags.read(JSONObject(rows.getString(4)))
                val tags = raw.copy(values = raw.values + (cue?.let(LocalTags::readFields).orEmpty()) +
                    rows.getString(7)?.let { LocalTags.readFields(JSONObject(it)) }.orEmpty())
                val start = cue?.optLong("start") ?: 0L
                val end = cue?.optLong("end")?.takeIf { it > start } ?: raw.duration.takeIf { cue != null && it > start }
                val duration = if (cue == null) raw.duration else end?.minus(start) ?: 0L
                val title = tags[LocalField.Title].ifBlank { name.substringBeforeLast('.') }
                val artist = tags[LocalField.Artist]
                val album = tags[LocalField.Album]
                val albumArtist = tags[LocalField.AlbumArtist].ifBlank { artist }
                val isrc = normalizedIsrc(tags[LocalField.Isrc])
                val recording = localRecordingKey(title, artist, isrc, duration, id)
                val info = LocalPlaybackInfo(fid, recording, revision, start, end, albumArtist,
                    tags.number(LocalField.Disc), tags.number(LocalField.Number), tags[LocalField.Genre],
                    tags.number(LocalField.Year), parseGain(tags[LocalField.Gain]), parsePeak(tags[LocalField.Peak]),
                    parseGain(tags[LocalField.AlbumGain]), parsePeak(tags[LocalField.AlbumPeak]),
                    tags[LocalField.Bpm].toDoubleOrNull()?.takeIf { it in 1.0..999.0 })
                val cover = rows.getString(8) ?: revision
                val track = (legacy ?: Track(id, title, artist, album, "content://$authority/$cover",
                    duration, rows.getString(2), isrc = isrc, localFilename = name)).copy(localInfo = info)
                val text = (listOf(name, isrc.orEmpty()) + tags.values.values).joinToString(" ").musicKey()
                val values = ContentValues().apply {
                    put("title", title)
                    put("artist", artist)
                    put("album", album)
                    put("albumArtist", albumArtist)
                    put("albumKey", JSONObject.quote(album.musicKey()) + albumArtist.musicKey())
                    put("genre", info.genre)
                    put("disc", info.disc ?: 1)
                    put("number", info.number ?: 0)
                    put("recording", recording)
                    put("artwork", track.artwork)
                    put("payload", track.toJson().toString())
                    put("search", text)
                }
                update("songs", values, "seq=?", arrayOf(seq.toString()))
                execSQL("DELETE FROM terms WHERE docid=?", arrayOf(seq))
                execSQL("INSERT INTO terms(docid,grams) VALUES(?,?)", arrayOf<Any>(seq, musicGrams(text)))
            }
        }
    }
}
