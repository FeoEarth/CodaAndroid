// SPDX-License-Identifier: AGPL-3.0-or-later
// Interoperates with Coda ListeningLogSnapshot, Core/Storage/ListeningLog.swift (575e364).
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

internal data class ListeningSnapshot(
    val device: String,
    val name: String,
    val kind: String,
    val updatedAt: Double,
    val events: Collection<ListeningEvent>,
)

internal object ListeningSnapshotCodec {
    private const val appleEpochMs = 978_307_200_000L
    private val filePattern = Regex("""listening-([A-Za-z0-9_-]{1,128})\.json""")

    fun fileName(device: String) = "listening-$device.json"
    fun fileDevice(name: String) = filePattern.matchEntire(name)?.groupValues?.get(1)

    private fun invalid(): Nothing = throw IOException("听歌记录格式无效")
    private fun JSONObject.number(key: String) = (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() } ?: invalid()
    private fun JSONObject.requiredInt(key: String) = integer(key) ?: invalid()
    private fun JSONObject.interval(key: String): Long {
        val seconds = number(key)
        if (seconds !in 0.0..Int.MAX_VALUE.toDouble()) invalid()
        return (seconds * 1000).roundToLong()
    }

    fun encode(device: String, name: String, updatedMs: Long, rows: Sequence<ListeningEvent>): JSONObject {
        val tracks = JSONArray()
        val events = JSONArray()
        val ids = mutableMapOf<String, Long?>()
        val owners = mutableMapOf<Long, String>()
        for (row in rows) {
            if (row.heardMs < ListeningEvent.MINIMUM_MS) continue
            val song = row.track.id
            if (song !in ids) {
                val record = try {
                    HandoffCodec.trackRecord(row.track)
                } catch (_: IOException) {
                    null // Unsupported catalogue references remain in the private journal.
                }
                val id = record?.requiredInt("id")
                ids[song] = id
                if (id != null) {
                    if (owners.put(id, song) != null) throw IOException("听歌记录中的歌曲编号冲突")
                    tracks.put(record)
                }
            }
            val reference = ids[song] ?: continue
            val eventId = if (HandoffCodec.uuid(row.id)) UUID.fromString(row.id)
                else UUID.nameUUIDFromBytes("$device/${row.id}".toByteArray())
            events.put(JSONObject().put("id", eventId.toString().uppercase(Locale.ROOT)).put("t", reference)
                .put("at", (row.startedAt - appleEpochMs) / 1000.0).put("s", row.heardMs / 1000.0)
                .put("d", row.durationMs.coerceAtLeast(0L) / 1000.0))
        }
        return JSONObject().put("format", 1)
            .put("device", JSONObject().put("id", device).put("name", name.take(80)).put("kind", "other"))
            .put("updatedAt", (updatedMs - appleEpochMs) / 1000.0).put("tracks", tracks).put("events", events)
    }

    fun decode(json: JSONObject, expectedDevice: String, ownDevice: String): ListeningSnapshot {
        val format = json.requiredInt("format")
        if (format > 1) throw IOException("听歌记录来自更新版本的 Coda，请先更新应用")
        if (format < 0) invalid()
        val device = json.optJSONObject("device") ?: invalid()
        val id = device.opt("id") as? String ?: invalid()
        if (!id.equals(expectedDevice, true) || id.equals(ownDevice, true)) invalid()
        val name = (device.opt("name") as? String)?.take(80) ?: invalid()
        val kind = (device.opt("kind") as? String)?.takeIf { it in setOf("mac", "iPhone", "iPad", "other") } ?: invalid()
        val updated = json.number("updatedAt")
        val tracks = json.optJSONArray("tracks") ?: invalid()
        val byId = mutableMapOf<Long, Track?>()
        for (index in 0 until tracks.length()) {
            val record = tracks.optJSONObject(index) ?: invalid()
            val key = record.requiredInt("id")
            byId[key] = HandoffCodec.readTrack(record)
        }
        val events = json.optJSONArray("events") ?: invalid()
        val unique = linkedMapOf<String, ListeningEvent>()
        for (index in 0 until events.length()) {
            val item = events.optJSONObject(index) ?: invalid()
            val uuid = item.optString("id").takeIf(HandoffCodec::uuid)?.lowercase(Locale.ROOT) ?: invalid()
            val key = item.requiredInt("t")
            if (key !in byId) invalid()
            val track = byId[key] ?: continue
            val heard = item.interval("s")
            if (heard < ListeningEvent.MINIMUM_MS || (unique[uuid]?.heardMs ?: 0L) >= heard) continue
            val started = (item.number("at") * 1000 + appleEpochMs).roundToLong()
            if (started !in -62_135_596_800_000L..253_402_300_799_999L) invalid()
            unique[uuid] = ListeningEvent(uuid, track, started, heard, item.interval("d"))
        }
        return ListeningSnapshot(id.lowercase(Locale.ROOT), name, kind, updated, unique.values)
    }
}
