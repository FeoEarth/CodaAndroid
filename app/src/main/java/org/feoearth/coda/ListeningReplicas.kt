// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.database.sqlite.SQLiteDatabase
import androidx.core.database.sqlite.transaction
import org.json.JSONObject

internal data class ListeningExport(val stamp: Long, val events: List<ListeningEvent>)

/** V1 tables remain the sole source for uploads. A newer replica replaces only its
 * device, so a shorter duplicate can become visible again after the winner is cleared. */
internal object ListeningReplicas {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE listening_state(updated INTEGER NOT NULL, uploaded TEXT)")
        db.execSQL("INSERT INTO listening_state VALUES(?,NULL)", arrayOf(System.currentTimeMillis()))
        db.execSQL("CREATE TABLE devices(id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, updated REAL NOT NULL, fingerprint TEXT NOT NULL)")
        db.execSQL("CREATE TABLE remote_tracks(device TEXT NOT NULL, id TEXT NOT NULL, snapshot TEXT NOT NULL, PRIMARY KEY(device,id))")
        db.execSQL("CREATE TABLE remote_events(device TEXT NOT NULL, id TEXT NOT NULL, song TEXT NOT NULL, started INTEGER NOT NULL, heard INTEGER NOT NULL, duration INTEGER NOT NULL, PRIMARY KEY(device,id))")
        db.execSQL("CREATE INDEX remote_event_time ON remote_events(started)")
        db.execSQL("CREATE INDEX remote_event_uuid ON remote_events(id,heard)")
        db.execSQL("CREATE INDEX remote_song ON remote_tracks(id)")
        installReportEvents(db)
        db.execSQL("""
            CREATE VIEW report_tracks AS
            SELECT id,snapshot,1 AS own,0 AS updated FROM tracks
            UNION ALL
            SELECT t.id,t.snapshot,0 AS own,d.updated FROM remote_tracks t JOIN devices d ON d.id=t.device
        """.trimIndent())
    }

    // Keep the winning event's owner through de-duplication. Empty IDs cannot be sync file IDs.
    fun installReportEvents(db: SQLiteDatabase) {
        db.execSQL("DROP VIEW IF EXISTS report_events")
        db.execSQL("""
            CREATE VIEW report_events AS
            SELECT id,song,started,heard,duration,'' AS device FROM events e
            WHERE NOT EXISTS (SELECT 1 FROM remote_events r WHERE r.id=e.id AND r.heard>e.heard)
            UNION ALL
            SELECT id,song,started,heard,duration,device FROM remote_events r
            WHERE NOT EXISTS (SELECT 1 FROM events e WHERE e.id=r.id AND e.heard>=r.heard)
              AND NOT EXISTS (SELECT 1 FROM remote_events x WHERE x.id=r.id
                    AND (x.heard>r.heard OR (x.heard=r.heard AND x.device<r.device)))
        """.trimIndent())
    }

    fun changed(db: SQLiteDatabase) {
        db.execSQL("UPDATE listening_state SET updated=MAX(updated+1,?)", arrayOf(System.currentTimeMillis()))
    }

    fun clear(db: SQLiteDatabase) {
        db.delete("remote_events", null, null)
        db.delete("remote_tracks", null, null)
        db.delete("devices", null, null)
        changed(db)
    }

    fun export(db: SQLiteDatabase, identity: String, force: Boolean): ListeningExport? {
        val stamp = db.rawQuery("SELECT updated,uploaded FROM listening_state", null).use {
            check(it.moveToFirst())
            val timestamp = it.getLong(0)
            if (!force && it.getString(1) == "$identity/$timestamp") return null
            timestamp
        }
        val tracks = mutableMapOf<String, Track>()
        db.rawQuery("SELECT id,snapshot FROM tracks", null).use { rows ->
            while (rows.moveToNext()) tracks[rows.getString(0)] = Track.fromJson(JSONObject(rows.getString(1)))
        }
        val events = mutableListOf<ListeningEvent>()
        db.rawQuery("SELECT id,song,started,heard,duration FROM events ORDER BY started,id", null).use { rows ->
            while (rows.moveToNext()) {
                val track = tracks.getValue(rows.getString(1))
                events += ListeningEvent(rows.getString(0), track, rows.getLong(2), rows.getLong(3), rows.getLong(4))
            }
        }
        return ListeningExport(stamp, events)
    }

    fun replace(db: SQLiteDatabase, snapshot: ListeningSnapshot, fingerprint: String): Boolean = db.transaction {
        val key = arrayOf(snapshot.device)
        val stale = rawQuery("SELECT updated,fingerprint FROM devices WHERE id=?", key).use {
            it.moveToFirst() && (it.getDouble(0) > snapshot.updatedAt || it.getString(1) == fingerprint)
        }
        if (stale) return@transaction false
        delete("remote_events", "device=?", key)
        delete("remote_tracks", "device=?", key)
        execSQL("INSERT OR REPLACE INTO devices VALUES(?,?,?,?,?)",
            arrayOf<Any>(snapshot.device, snapshot.name, snapshot.kind, snapshot.updatedAt, fingerprint))
        val songs = hashSetOf<String>()
        compileStatement("INSERT INTO remote_events VALUES(?,?,?,?,?,?)").use { insert ->
            for (event in snapshot.events) {
                val track = event.track
                if (songs.add(track.id)) {
                    execSQL("INSERT INTO remote_tracks VALUES(?,?,?)",
                        arrayOf(snapshot.device, track.id, track.toJson().toString()))
                }
                insert.bindString(1, snapshot.device)
                insert.bindString(2, event.id)
                insert.bindString(3, track.id)
                insert.bindLong(4, event.startedAt)
                insert.bindLong(5, event.heardMs)
                insert.bindLong(6, event.durationMs)
                insert.executeInsert()
            }
        }
        true
    }
}
