// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.File
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Private, unbacked journal. Listening sync exports only the local public catalogue rows. */
internal class ListeningJournal(context: Context) {
    private val database by lazy {
        object : SQLiteOpenHelper(context,
            File(context.noBackupFilesDir, "listening.db").absolutePath, null, 3) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE tracks(id TEXT PRIMARY KEY, snapshot TEXT NOT NULL)")
                db.execSQL("CREATE TABLE events(id TEXT PRIMARY KEY, song TEXT NOT NULL, started INTEGER NOT NULL, heard INTEGER NOT NULL, duration INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX events_time ON events(started)")
                ListeningReplicas.install(db)
            }
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                if (oldVersion < 2) ListeningReplicas.install(db)
                else if (oldVersion == 2) ListeningReplicas.installReportEvents(db)
            }
        }
    }
    private val writer = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(writer + SupervisorJob())
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    @Volatile var generation = 0L
        private set

    fun record(event: ListeningEvent, epoch: Long) {
        if (event.heardMs < ListeningEvent.MINIMUM_MS) return
        scope.launch {
            if (generation != epoch) return@launch
            try {
                val db = database.writableDatabase
                db.transaction {
                    val previous = rawQuery("SELECT heard FROM events WHERE id=?", arrayOf(event.id)).use {
                        if (it.moveToFirst()) it.getLong(0) else null
                    }
                    if (previous == null) {
                        db.execSQL("INSERT OR REPLACE INTO tracks VALUES(?,?)",
                            arrayOf(event.track.id, event.track.toJson().toString()))
                        db.execSQL("INSERT INTO events VALUES(?,?,?,?,?)",
                            arrayOf<Any>(event.id, event.track.id, event.startedAt, event.heardMs, event.durationMs))
                    } else if (previous < event.heardMs) {
                        execSQL("UPDATE events SET heard=? WHERE id=?", arrayOf<Any>(event.heardMs, event.id))
                    } else return@transaction
                    if (event.track.localUri == null && !event.track.privateCloud && event.track.cloudAccount == null)
                        ListeningReplicas.changed(this)
                }
                writeFailed = false
                changes.value++
            } catch (_: Exception) {
                // Disk errors must not disrupt playback. Never include listening data in a log.
                writeFailed = true
                changes.value++
            }
        }
    }

    @Volatile private var writeFailed = false

    suspend fun close() = withContext(writer) {
        scope.cancel()
        database.close()
    }

    suspend fun clear() = withContext(writer) {
        val db = database.writableDatabase
        db.transaction {
            delete("events", null, null)
            delete("tracks", null, null)
            ListeningReplicas.clear(this)
        }
        generation++
        writeFailed = false
        changes.value++
    }

    suspend fun export(identity: String, force: Boolean) = withContext(writer) {
        check(!writeFailed)
        ListeningReplicas.export(database.readableDatabase, identity, force)
    }

    suspend fun uploaded(identity: String, stamp: Long) = withContext(writer) {
        database.writableDatabase.execSQL("UPDATE listening_state SET uploaded=? WHERE updated=?",
            arrayOf<Any>("$identity/$stamp", stamp))
    }

    suspend fun hasSnapshot(device: String, fingerprint: String) = withContext(writer) {
        database.readableDatabase.rawQuery("SELECT 1 FROM devices WHERE id=? AND fingerprint=?",
            arrayOf(device.lowercase(), fingerprint)).use { it.moveToFirst() }
    }

    suspend fun importSnapshot(snapshot: ListeningSnapshot, fingerprint: String, epoch: Long) = withContext(writer) {
        if (generation == epoch && ListeningReplicas.replace(database.writableDatabase, snapshot, fingerprint))
            changes.value++
    }

    suspend fun read(
        range: ReportRange, zone: ZoneId = ZoneId.systemDefault(), device: String? = null,
    ) = withContext(Dispatchers.IO) {
        val db = database.readableDatabase
        val peers = buildList {
            db.rawQuery("SELECT id,name,kind FROM devices ORDER BY name COLLATE NOCASE,id", null).use { rows ->
                while (rows.moveToNext()) {
                    val id = rows.getString(0)
                    add(ReportDevice(id, rows.getString(1).trim().ifBlank { id }, rows.getString(2)))
                }
            }
        }
        val selected = device?.takeIf { peers.isNotEmpty() && (it == ReportDevice.LOCAL || peers.any { peer -> peer.id == it }) }
        val imported = peers.isNotEmpty()
        val source = if (imported) "report_events" else "events"
        val first = db.rawQuery("SELECT MIN(started) FROM $source", null).use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
        }
        val from = range.start?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MIN_VALUE
        val until = range.end?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: Long.MAX_VALUE
        val filter = "started>=? AND started<?" + if (selected == null) "" else " AND device=?"
        val args = listOfNotNull(from.toString(), until.toString(), selected).toTypedArray()
        val tracks = mutableMapOf<String, Track>()
        val catalogue = if (imported) "report_tracks" else "tracks"
        val priority = if (imported) " ORDER BY own,updated" else ""
        db.rawQuery("SELECT id,snapshot FROM $catalogue WHERE id IN " +
            "(SELECT song FROM $source WHERE $filter)$priority", args).use { rows ->
            while (rows.moveToNext()) tracks[rows.getString(0)] = Track.fromJson(JSONObject(rows.getString(1)))
        }
        db.rawQuery("SELECT id,song,started,heard,duration FROM $source WHERE $filter ORDER BY started,id",
            args).use { rows ->
            val events = sequence {
                while (rows.moveToNext()) {
                    val track = tracks[rows.getString(1)] ?: continue
                    yield(ListeningEvent(rows.getString(0), track, rows.getLong(2), rows.getLong(3), rows.getLong(4)))
                }
            }
            listeningReport(events, range, first, zone).copy(
                writeFailed = writeFailed, peers = peers, device = selected, hasHistory = first != null,
            )
        }
    }
}
