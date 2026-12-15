// SPDX-License-Identifier: AGPL-3.0-or-later
// Implements the Coda 575e364 playback checkpoint and immutable queue formats.
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToLong

data class PlaybackOffer(
    val deviceID: String,
    val device: String,
    val queueRevision: String,
    val account: Long,
    val counter: Long,
    val track: Track,
    val index: Int,
    val position: Long,
    val repeat: String,
    val updatedAt: Long = System.currentTimeMillis(),
    val accountBinding: String? = handoffBinding(account),
)

internal object HandoffCodec {
    private const val appleEpoch = 978307200.0
    private const val maxTracks = 5000

    fun encodeOffer(offer: PlaybackOffer): JSONObject {
        if (offer.account <= 0 || offer.accountBinding != handoffBinding(offer.account)) throw IOException("接续账号已改变")
        val payload = JSONObject().put("accountID", offer.account).put("queueRevision", offer.queueRevision)
            .put("androidAccountBinding", offer.accountBinding)
            .put("currentIndex", offer.index).put("currentTrack", trackRecord(offer.track))
            .put("progress", offer.position.coerceAtLeast(0) / 1_000.0).put("repeatMode", offer.repeat)
        return JSONObject().put("schemaVersion", 1).put("deviceName", offer.device.take(80))
            .put("updatedAt", offer.updatedAt / 1_000.0 - appleEpoch)
            .put("revision", JSONObject().put("counter", offer.counter).put("deviceID", offer.deviceID)).put("payload", payload)
    }

    fun parseOffer(json: JSONObject, expectedDevice: String, expectedAccount: Long): PlaybackOffer? {
        if (json.optInt("schemaVersion") != 1) return null
        val revision = json.optJSONObject("revision") ?: return null
        val deviceID = revision.optString("deviceID")
        val counter = revision.integer("counter") ?: return null
        val updatedAt = json.optDouble("updatedAt")
        if (!updatedAt.isFinite() || updatedAt !in -appleEpoch..253402300799.0) return null
        if (!uuid(deviceID) || counter <= 0 || !deviceID.equals(expectedDevice, true)) return null
        val payload = json.optJSONObject("payload") ?: return null
        val account = payload.integer("accountID") ?: return null
        val binding = handoffBinding(expectedAccount)
        if (account <= 0 || account != expectedAccount || !payload.matchesBinding(binding)) return null
        val queueRevision = payload.optString("queueRevision")
        val index = payload.integer("currentIndex")?.takeIf { it in -1L until maxTracks.toLong() }?.toInt() ?: return null
        val progress = payload.optDouble("progress")
        val repeat = payload.optString("repeatMode")
        if (!uuid(queueRevision) || index !in -1 until maxTracks || !progress.isFinite() ||
            progress < 0 || progress > 172800 || repeat !in setOf("off", "all", "one")
        ) return null
        val trackJSON = payload.optJSONObject("currentTrack") ?: return null
        val track = readTrack(trackJSON) ?: return null
        return PlaybackOffer(deviceID, json.optString("deviceName").take(80), queueRevision, account,
            counter, track, index, (progress * 1000.0).roundToLong(), repeat,
            ((updatedAt + appleEpoch) * 1000.0).roundToLong(), binding)
    }

    fun encodeQueue(arrangement: QueueArrangement, account: Long): JSONObject {
        val slots = arrangement.slots
        if (slots.isEmpty() || slots.size > maxTracks) throw IOException("同步队列超出限制")
        if (account <= 0 || !arrangement.order.isQueuePermutation(slots.size)) throw IOException("同步队列无效")
        val index = linkedMapOf<Track, Int>()
        val table = JSONArray()
        val indices = slots.map { slot ->
            index.getOrPut(slot.track) {
                val reference = table.length()
                table.put(trackRecord(slot.track))
                reference
            }
        }
        val order = arrangement.order
        val extension = JSONObject().put("version", 1).put("order", JSONArray(order))
            .put("slots", JSONArray(slots.map {
                val intent = if (it.intent == PlaybackIntent.Download) PlaybackIntent.Normal else it.intent
                JSONObject().put("id", it.id).put("source", it.source).put("intent", intent.name)
            }))
        return JSONObject().put("accountID", account).put("tracks", table).put("queue", JSONArray(indices))
            .put("orderedQueue", JSONArray(order.map(indices::get))).put("playNext", JSONArray())
            .put("source", JSONObject().put("none", JSONObject()))
            .put("shuffled", arrangement.shuffled).put("automaticOrder", false).put("isFM", false)
            .put("androidSlots", extension).put("androidAccountBinding", handoffBinding(account))
    }

    fun decodeQueue(json: JSONObject, offer: PlaybackOffer): QueueCheckpoint {
        if (offer.account <= 0 || json.integer("accountID") != offer.account ||
            offer.accountBinding != handoffBinding(offer.account) || !json.matchesBinding(offer.accountBinding))
            throw IOException("接续需要登录同一账号")
        val table = json.optJSONArray("tracks") ?: throw IOException("同步歌曲数据缺失")
        val normal = json.optJSONArray("queue") ?: throw IOException("同步队列数据缺失")
        val ordered = json.optJSONArray("orderedQueue") ?: throw IOException("同步队列数据缺失")
        val inserted = json.optJSONArray("playNext") ?: JSONArray()
        if (table.length() > maxTracks || normal.length() != ordered.length() ||
            normal.length().toLong() + inserted.length() > maxTracks || offer.index !in -1 until normal.length() ||
            json.optBoolean("shuffled") && json.optBoolean("automaticOrder")) {
            throw IOException("同步队列无效")
        }
        fun indices(items: JSONArray) = (0 until items.length()).map {
            (items.opt(it) as? Number)?.toString()?.toIntOrNull()?.takeIf { index -> index in 0 until table.length() }
                ?: throw IOException("同步队列索引无效")
        }
        val tracks = mutableMapOf<Int, Track>()
        fun track(ref: Int) = tracks.getOrPut(ref) {
            readTrack(table.optJSONObject(ref)) ?: throw IOException("此队列包含未支持的歌曲来源")
        }
        val baseRefs = indices(normal)
        val orderedRefs = indices(ordered)
        val source = json.optJSONObject("source")?.optJSONObject("playlist")?.integer("_0") ?: 0L
        val entries = baseRefs.map { QueueSlot(QueueSlot.newId(), track(it), source = source) }.toMutableList()
        val extension = decodeSlots(json.optJSONObject("androidSlots"), entries, baseRefs, orderedRefs)
        val order = (extension ?: portableOrder(entries, baseRefs, orderedRefs, ::track)).toMutableList()
        val current = order.getOrNull(offer.index)?.takeIf { entries[it].track.id == offer.track.id }
            ?: entries.size.also {
                // The Swift checkpoint can point at a play-next song outside orderedQueue.
                if (entries.size + inserted.length() >= maxTracks) throw IOException("同步队列超出限制")
                entries += QueueSlot(QueueSlot.newId(), offer.track)
                order.add((offer.index + 1).coerceIn(0, order.size), it)
            }
        val insertAt = order.indexOf(current) + 1
        order.addAll(insertAt, indices(inserted).map { ref ->
            entries.size.also { entries += QueueSlot(QueueSlot.newId(), track(ref)) }
        })
        val currentId = entries[current].id
        val shuffled = json.optBoolean("shuffled")
        val arrangement = if (shuffled) QueueArrangement(entries, order, shuffled = true) else {
            // A non-shuffled sender may have an explicit order of its own. Put that order directly in the timeline.
            val slots = order.map(entries::get)
            QueueArrangement(slots, slots.indices.toList(), shuffled = false)
        }
        return QueueCheckpoint(arrangement, currentId, offer.position, QueueRepeat.fromWire(offer.repeat))
    }

    private fun portableOrder(
        entries: MutableList<QueueSlot>, base: List<Int>, ordered: List<Int>, track: (Int) -> Track,
    ): List<Int> {
        val byReference = base.indices.groupBy(base::get).mapValues { ArrayDeque(it.value) }
        val exact = ordered.map { byReference[it]?.removeFirstOrNull() }
        // Swift validates membership by song ID. Match full references first so
        // a metadata update does not steal another occurrence of the same song.
        val unmatched = byReference.values.flatten().sorted()
            .groupBy { entries[it].track.id }.mapValues { ArrayDeque(it.value) }
        return exact.mapIndexed { rank, matched ->
            if (matched != null) matched else {
                val actual = track(ordered[rank])
                val index = unmatched[actual.id]?.removeFirstOrNull() ?: throw IOException("同步队列索引不一致")
                entries[index] = entries[index].copy(track = actual)
                index
            }
        }
    }

    private fun decodeSlots(
        extension: JSONObject?, entries: MutableList<QueueSlot>, baseRefs: List<Int>, orderedRefs: List<Int>,
    ): List<Int>? {
        if (extension?.optInt("version") != 1) return null
        val slots = extension.optJSONArray("slots") ?: return null
        val raw = extension.optJSONArray("order") ?: return null
        if (slots.length() != entries.size || raw.length() != entries.size) return null
        val order = (0 until raw.length()).map { raw.optInt(it, -1) }
        if (!order.isQueuePermutation(entries.size) || order.map(baseRefs::get) != orderedRefs) return null
        val ids = hashSetOf<String>()
        val decoded = entries.indices.map { index ->
            val row = slots.optJSONObject(index) ?: return null
            val id = row.string("id")?.lowercase(Locale.ROOT)?.takeIf { uuid(it) && ids.add(it) } ?: return null
            val intent = playbackIntent(row.string("intent")).takeUnless { it == PlaybackIntent.Download } ?: PlaybackIntent.Normal
            entries[index].copy(id = id, source = row.optLong("source"), intent = intent)
        }
        entries.indices.forEach { entries[it] = decoded[it] }
        return order
    }

    private fun JSONObject.matchesBinding(binding: String?) =
        if (binding == null) !has("androidAccountBinding") else opt("androidAccountBinding") == binding

    fun readTrack(json: JSONObject?): Track? = json?.let(HandoffTracks::read)

    fun trackRecord(track: Track): JSONObject = HandoffTracks.encode(track)

    fun uuid(value: String): Boolean = value.length == 36 &&
        runCatching { UUID.fromString(value).toString().equals(value, true) }.getOrDefault(false)
}
