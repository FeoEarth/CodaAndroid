// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.util.JsonReader
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONStringer
import org.json.JSONTokener
import java.io.StringReader
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

private const val MAX_QUEUE_VERSION_RESTORE_JSON_CHARS = 1_048_576
private const val MAX_QUEUE_VERSION_RESTORE_TRACKS = 256

internal fun parseQueueVersionsForRestore(raw: String?): JSONObject? {
    val bounded = raw?.takeIf { it.length <= MAX_QUEUE_VERSION_RESTORE_JSON_CHARS } ?: return null
    return try {
        JSONObject(bounded)
    } catch (_: Exception) {
        null
    }
}

internal fun aggregateTracksForRestore(arrangement: QueueArrangement): Sequence<Track> =
    arrangement.slots.asSequence().filter { it.intent == PlaybackIntent.Aggregate }.map { it.track }
        .distinctBy(Track::id).take(MAX_QUEUE_VERSION_RESTORE_TRACKS)

/** Startup only needs to decide whether to bind. The service validates the
 * complete record on restore, including the permutation and occurrence IDs. */
internal fun SharedPreferences.hasPersistedPlaybackQueue(): Boolean {
    val arrangement = getString("queue-arrangement", null)
    val raw = arrangement ?: getString("queue", null) ?: return false
    return runCatching {
        JsonReader(StringReader(raw)).use { reader ->
            if (arrangement != null) {
                reader.beginObject()
                while (reader.hasNext()) {
                    if (reader.nextName() == "slots") break
                    reader.skipValue()
                }
            }
            reader.beginArray()
            reader.hasNext()
        }
    }.getOrDefault(false)
}

internal fun hasPersistedPlaybackQueue(context: Context): Boolean {
    val app = context.applicationContext
    val payload = app.getSharedPreferences(PlaybackQueueStore.PAYLOAD_PREFS, Context.MODE_PRIVATE)
    val cursor = app.getSharedPreferences(PlaybackQueueStore.CURSOR_PREFS, Context.MODE_PRIVATE)
    if (payload.contains("queue-arrangement") || cursor.contains("queue-generation")) {
        return payload.hasPersistedPlaybackQueue()
    }
    return app.getSharedPreferences("coda", Context.MODE_PRIVATE).hasPersistedPlaybackQueue()
}

/** Stream the existing v1 format a row at a time. A long playlist should never
 * require a second, complete tree of JSONObject/JSONArray instances in memory. */
internal object PlaybackQueueCodec {
    fun encode(arrangement: QueueArrangement): String {
        val out = JSONStringer().`object`().key("version").value(1L).key("slots").array()
        for (slot in arrangement.slots) {
            out.`object`().key("id").value(slot.id).key("track").value(slot.track.toJson())
                .key("source").value(slot.source).key("intent").value(slot.intent.name)
            slot.offlineScope?.let { out.key("offlineScope").value(it) }
            slot.radio?.let { out.key("radio").value(it.encode()) }
            slot.measuredDuration?.let { out.key("measuredDuration").value(it) }
            out.endObject()
        }
        out.endArray().key("order").array()
        for (index in arrangement.permutation) out.value(index.toLong())
        return out.endArray().key("shuffled").value(arrangement.shuffled).endObject().toString()
    }

    /** The alternate-version sidecar is only consumed by restore. Visit the
     * same distinct tracks as the reader, without retaining a second JSON tree.
     * The complete queue, including duplicates, is always encoded separately. */
    fun encodeVersions(arrangement: QueueArrangement, matches: (Track) -> List<Track>): String {
        val out = JSONStringer().`object`()
        for (track in aggregateTracksForRestore(arrangement)) {
            val candidates = matches(track)
            if (candidates.isEmpty()) continue
            out.key(track.id).array()
            for (candidate in candidates) out.value(candidate.toJson())
            out.endArray()
        }
        return out.endObject().toString()
    }

    fun decode(raw: String): QueueArrangement? = try {
        read(JSONTokener(raw))
    } catch (_: Exception) {
        null
    }

    private fun read(input: JSONTokener): QueueArrangement? {
        val header = JSONObject()
        var slots: List<QueueSlot>? = null
        input.entries('{', '}') {
            val name = input.nextValue() as? String ?: return null
            if (input.nextClean() != ':') return null
            if (name == "slots") {
                if (slots != null) return null
                slots = readSlots(input) ?: return null
            } else header.put(name, input.nextValue())
        }
        val rows = slots ?: return null
        if (input.nextClean() != '\u0000' || header.optInt("version") != 1) return null
        val rawOrder = header.optJSONArray("order") ?: return null
        if (rawOrder.length() != rows.size) return null
        val order = List(rows.size) { rawOrder.optInt(it, -1) }
        if (!order.isQueuePermutation(rows.size)) return null
        return QueueArrangement(rows, order, header.optBoolean("shuffled"))
    }

    private fun readSlots(input: JSONTokener): List<QueueSlot>? {
        val ids = HashSet<String>()
        val result = ArrayList<QueueSlot>()
        input.entries('[', ']') {
            val row = input.nextValue() as? JSONObject ?: return null
            val id = row.string("id")?.lowercase(Locale.ROOT)?.takeIf(HandoffCodec::uuid) ?: return null
            if (!ids.add(id)) return null
            val track = Track.fromJson(row.getJSONObject("track"))
            result.add(QueueSlot(id, track, row.optLong("source"), playbackIntent(row.string("intent")),
                row.string("offlineScope"), RadioState.decode(row.string("radio")), row.optLong("measuredDuration").takeIf { it > 0 }))
        }
        return result
    }

    /** Only consume container delimiters here. The platform parser handles all
     * strings, escaping, numbers and nested metadata via nextValue(). */
    private inline fun JSONTokener.entries(open: Char, close: Char, entry: () -> Unit) {
        if (nextClean() != open) throw syntaxError("Expected $open")
        if (nextClean() == close) return
        back()
        while (true) {
            entry()
            when (nextClean()) {
                close -> return
                ',' -> Unit
                else -> throw syntaxError("Missing separator")
            }
        }
    }
}

internal class PlaybackQueueStore(
    private val preferences: SharedPreferences,
    private val restoreRandom: Random = Random.Default,
    private val payloadPreferences: SharedPreferences = preferences,
    private val legacyPreferences: SharedPreferences? = null,
) {
    private data class PendingPayloadWrite(
        val generation: Long,
        val arrangement: QueueArrangement,
        val cursor: Triple<String?, Long, QueueRepeat>,
        val writeArrangement: Boolean,
        val writeVersions: Boolean,
    )

    private data class LatestRequest(
        val preferences: WeakReference<SharedPreferences>,
        var generation: Long,
        var checkpoint: QueueCheckpoint?,
    )

    private val writeLock = Any()
    private var requestedArrangement: QueueArrangement? = null
    private var requestedCursor: Triple<String?, Long, QueueRepeat>? = null
    private var pendingPayloadWrite: PendingPayloadWrite? = null
    private var writerScheduled = false
    private var writerFinished: CountDownLatch? = null
    private val pendingControlWrites = mutableListOf<CountDownLatch>()
    private var lastWriteFailure: Throwable? = null
    private var lastControlWriteFailure: Throwable? = null
    private var lastScheduledGeneration = 0L
    private var lastCompletedGeneration = 0L
    private var restoreControlsNeedRewrite = false
    private var migratingFromLegacy = false

    private fun usesLegacySource(): Boolean {
        val legacy = legacyPreferences ?: return false
        if (payloadPreferences.contains("queue-arrangement") || preferences.contains("queue-generation")) return false
        return hasLegacyQueueKeys(legacy)
    }

    fun load(): QueueCheckpoint = load(updateWriterBaseline = true)

    /** Reads and parses the saved checkpoint without touching the player or the writer baseline. */
    fun prepareRestore(): QueueCheckpoint = load(updateWriterBaseline = false).also {
        restoreVersions(it.arrangement)
    }

    /** Marks a prepared checkpoint as the active baseline after it is accepted on the player looper. */
    fun acceptPreparedRestore(checkpoint: QueueCheckpoint) {
        synchronized(writeLock) {
            requestedArrangement = checkpoint.arrangement
            // The first save after restore repairs absent or stale cursor metadata.
            requestedCursor = null
        }
    }

    /** Preserves control changes made while the saved queue is still being prepared. */
    fun saveRestoreControls(repeat: QueueRepeat? = null, shuffled: Boolean? = null) {
        if (repeat == null && shuffled == null) return
        val immediate = preferences.edit()
        repeat?.let { immediate.putString("queue-repeat-override", it.wire) }
        shuffled?.let { immediate.putString("queue-shuffled-override", it.toString()) }
        immediate.apply()
        val finished = CountDownLatch(1)
        synchronized(writeLock) {
            restoreControlsNeedRewrite = true
            pendingControlWrites += finished
        }
        payloadWriter.execute {
            try {
                val editor = preferences.edit()
                repeat?.let { editor.putString("queue-repeat-override", it.wire) }
                shuffled?.let { editor.putString("queue-shuffled-override", it.toString()) }
                if (!editor.commit()) throw IllegalStateException("Playback queue control checkpoint commit failed")
                synchronized(writeLock) { lastControlWriteFailure = null }
            } catch (failure: Exception) {
                synchronized(writeLock) { lastControlWriteFailure = failure }
                try {
                    LxLog.failure("playback", null, failure)
                } catch (loggingError: Exception) {
                    failure.addSuppressed(loggingError)
                }
            } finally {
                synchronized(writeLock) { pendingControlWrites.remove(finished) }
                finished.countDown()
            }
        }
    }

    private fun load(updateWriterBaseline: Boolean): QueueCheckpoint {
        while (true) {
            latestPendingCheckpoint()?.let { pending ->
                if (updateWriterBaseline) synchronized(writeLock) {
                    requestedArrangement = pending.arrangement
                    requestedCursor = pending.cursor()
                }
                return applyRestoreControls(pending, preferences)
            }
            val fromLegacy = usesLegacySource()
            val cursorSource = if (fromLegacy) requireNotNull(legacyPreferences) else preferences
            val payloadSource = if (fromLegacy) requireNotNull(legacyPreferences) else payloadPreferences
            val generation = cursorSource.getLong("queue-generation", 0L)
            val arrangement = try {
                payloadSource.getString("queue-arrangement", null)?.let(PlaybackQueueCodec::decode)
            } catch (_: Exception) {
                null
            }
            val checkpoint = if (arrangement == null) loadLegacy(payloadSource, cursorSource) else readCursor(arrangement, cursorSource)
            // Parsing a large queue can span an entire save by the previous service.
            // Never pair those rows with the cursor from a different generation.
            if (latestPendingCheckpoint() != null || cursorSource.getLong("queue-generation", 0L) != generation) continue

            generationSequence.accumulateAndGet(generation) { current, stored -> maxOf(current, stored) }
            if (fromLegacy) synchronized(writeLock) { migratingFromLegacy = true }
            if (updateWriterBaseline) synchronized(writeLock) {
                // Legacy checkpoints have no slot identity and must migrate on the
                // next save. For all restores, repair stale or absent cursor metadata.
                requestedArrangement = arrangement
                requestedCursor = null
            }
            return applyRestoreControls(checkpoint, cursorSource)
        }
    }

    private fun readCursor(arrangement: QueueArrangement, source: SharedPreferences): QueueCheckpoint {
        val selected = source.getString("queue-slot", null)?.lowercase(Locale.ROOT)
        val current = selected?.takeIf { requested -> arrangement.slots.any { it.id == requested } }
        val position = if (current != null) source.getLong("queue-position", 0L).coerceAtLeast(0) else 0L
        val first = if (arrangement.shuffled) arrangement.permutation.firstOrNull() ?: 0 else 0
        return QueueCheckpoint(arrangement,
            current ?: arrangement.slots.getOrNull(first)?.id, position,
            QueueRepeat.fromWire(source.getString("queue-repeat", null)))
    }

    private fun applyRestoreControls(checkpoint: QueueCheckpoint, source: SharedPreferences): QueueCheckpoint {
        val shuffleOverride = (preferences.getString("queue-shuffled-override", null)
            ?: source.getString("queue-shuffled-override", null))?.toBooleanStrictOrNull()
        val repeatOverride = preferences.getString("queue-repeat-override", null)
            ?: source.getString("queue-repeat-override", null)
        if (shuffleOverride == null && repeatOverride == null) return checkpoint
        synchronized(writeLock) { restoreControlsNeedRewrite = true }
        val arrangement = when {
            shuffleOverride == true && !checkpoint.arrangement.shuffled -> {
                val currentIndex = checkpoint.arrangement.slots.indexOfFirst { it.id == checkpoint.currentId }
                checkpoint.arrangement.copy(
                    shuffled = true,
                    permutation = shuffledPlaybackOrder(checkpoint.arrangement.slots.size, currentIndex, restoreRandom),
                )
            }
            shuffleOverride != null -> checkpoint.arrangement.copy(shuffled = shuffleOverride)
            else -> checkpoint.arrangement
        }
        val repeat = repeatOverride?.let(QueueRepeat::fromWire) ?: checkpoint.repeat
        return checkpoint.copy(arrangement = arrangement, repeat = repeat)
    }

    private fun loadLegacy(payloadSource: SharedPreferences, cursorSource: SharedPreferences): QueueCheckpoint {
        val list = try {
            JSONArray(payloadSource.getString("queue", "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val sources = payloadSource.getString("queue-sources", "").orEmpty().split(',')
        val intents = payloadSource.getString("queue-intents", "").orEmpty().split(',')
        val oldIndex = payloadSource.getInt("queue-index", 0)
        var current: String? = null
        val slots = (0 until list.length()).mapNotNull { index ->
            val track = try {
                Track.fromJson(list.getJSONObject(index))
            } catch (_: Exception) {
                null
            } ?: return@mapNotNull null
            QueueSlot(QueueSlot.newId(), track, sources.getOrNull(index)?.toLongOrNull() ?: 0,
                playbackIntent(intents.getOrNull(index))).also { if (index == oldIndex) current = it.id }
        }
        return QueueCheckpoint(QueueArrangement(slots, slots.indices.toList(), shuffled = false),
            current ?: slots.firstOrNull()?.id,
            if (current != null) cursorSource.getLong("queue-position", 0L).coerceAtLeast(0) else 0L,
            QueueRepeat.Off)
    }

    /**
     * Every checkpoint write, including cursor-only progress, is coalesced on one background worker.
     * In production, arrangement/versions live in a dedicated payload file while high-frequency cursor
     * checkpoints commit only a tiny cursor file; newer pending snapshots replace obsolete work.
     */
    fun save(checkpoint: QueueCheckpoint, refreshVersions: Boolean = false) {
        enqueue(checkpoint, refreshVersions, forceArrangement = false)
    }

    /** Enqueues a complete final snapshot; the background writer commits it before its barrier completes. */
    fun saveFinal(checkpoint: QueueCheckpoint) {
        enqueue(checkpoint, refreshVersions = true, forceArrangement = true)
    }

    private fun enqueue(checkpoint: QueueCheckpoint, refreshVersions: Boolean, forceArrangement: Boolean) {
        val arrangement = checkpoint.arrangement
        val cursor = checkpoint.cursor()
        synchronized(writeLock) {
            val arrangementChanged = requestedArrangement != arrangement
            val cursorChanged = cursor != requestedCursor
            val retryFailedWrite = lastWriteFailure != null
            val rewriteRestoreControls = restoreControlsNeedRewrite
            val needsLegacyMigration = migratingFromLegacy
            if (!arrangementChanged && !cursorChanged && !refreshVersions && !retryFailedWrite &&
                !forceArrangement && !rewriteRestoreControls && !needsLegacyMigration) return

            val persistedGeneration = maxOf(
                preferences.getLong("queue-generation", 0L),
                legacyPreferences?.getLong("queue-generation", 0L) ?: 0L,
            )
            val generation = generationSequence.updateAndGet { maxOf(it, persistedGeneration) + 1L }
            val takingOverWrite = rememberLatestRequest(generation, checkpoint)
            lastScheduledGeneration = generation

            val previous = pendingPayloadWrite
            pendingPayloadWrite = PendingPayloadWrite(
                generation = generation,
                arrangement = arrangement,
                cursor = cursor,
                writeArrangement = takingOverWrite || forceArrangement || arrangementChanged || retryFailedWrite ||
                    rewriteRestoreControls || needsLegacyMigration || previous?.writeArrangement == true,
                writeVersions = takingOverWrite || arrangementChanged || refreshVersions || retryFailedWrite ||
                    needsLegacyMigration || previous?.writeVersions == true,
            )
            requestedArrangement = arrangement
            requestedCursor = cursor
            if (!writerScheduled) {
                writerScheduled = true
                writerFinished = CountDownLatch(1)
                payloadWriter.execute(::drainPayloadWrites)
            }
        }
    }

    private fun drainPayloadWrites() {
        var drainedNormally = false
        try {
            while (true) {
                var superseded = false
                val write = synchronized(writeLock) {
                    val next = pendingPayloadWrite
                    if (next == null) {
                        writerScheduled = false
                        writerFinished?.countDown()
                        writerFinished = null
                        null
                    } else {
                        // Decide before releasing the same lock that merges cursor saves.
                        // Once detached, this write owns the arrangement: a later cursor-only
                        // request depends on it reaching disk first.
                        superseded = isSuperseded(next.generation)
                        pendingPayloadWrite = null
                        if (lastWriteFailure != null) next.copy(writeArrangement = true, writeVersions = true) else next
                    }
                } ?: run {
                    drainedNormally = true
                    return
                }

                try {
                    if (!superseded) persistPayload(write)
                    synchronized(writeLock) {
                        lastWriteFailure = null
                        lastCompletedGeneration = maxOf(lastCompletedGeneration, write.generation)
                    }
                } catch (error: Exception) {
                    synchronized(writeLock) { lastWriteFailure = error }
                    try {
                        LxLog.failure("playback", null, error)
                    } catch (loggingError: Exception) {
                        error.addSuppressed(loggingError)
                    }
                }
            }
        } finally {
            if (!drainedNormally) synchronized(writeLock) {
                if (writerScheduled) {
                    writerScheduled = false
                    if (lastWriteFailure == null) {
                        lastWriteFailure = IllegalStateException("Playback queue writer stopped unexpectedly")
                    }
                    writerFinished?.countDown()
                    writerFinished = null
                }
            }
        }
    }

    private fun persistPayload(write: PendingPayloadWrite) {
        val arrangementJson = if (write.writeArrangement) PlaybackQueueCodec.encode(write.arrangement) else null
        val versionsJson = if (write.writeVersions) {
            PlaybackQueueCodec.encodeVersions(write.arrangement, playbackVersions::aggregateTracks)
        } else null
        if (payloadPreferences === preferences) {
            val editor = preferences.edit()
            arrangementJson?.let {
                editor.putString("queue-arrangement", it)
                editor.remove("queue").remove("queue-index").remove("queue-sources").remove("queue-intents")
                    .remove("queue-repeat-override").remove("queue-shuffled-override")
            }
            versionsJson?.let { editor.putString("queue-versions", it) }
            editor.putString("queue-slot", write.cursor.first).putLong("queue-position", write.cursor.second)
                .putString("queue-repeat", write.cursor.third.wire).putLong("queue-generation", write.generation)
            if (!editor.commit()) throw IllegalStateException("Playback queue checkpoint commit failed")
        } else {
            // Write large queue arrangement/versions only when changed, before advancing the tiny cursor file.
            if (arrangementJson != null || versionsJson != null) {
                val payloadEditor = payloadPreferences.edit()
                arrangementJson?.let {
                    payloadEditor.putString("queue-arrangement", it)
                        .remove("queue").remove("queue-index").remove("queue-sources").remove("queue-intents")
                }
                versionsJson?.let { payloadEditor.putString("queue-versions", it) }
                if (!payloadEditor.commit()) throw IllegalStateException("Playback queue payload commit failed")
            }
            val cursorEditor = preferences.edit()
            if (arrangementJson != null) {
                cursorEditor.remove("queue-repeat-override").remove("queue-shuffled-override")
            }
            cursorEditor.putString("queue-slot", write.cursor.first).putLong("queue-position", write.cursor.second)
                .putString("queue-repeat", write.cursor.third.wire).putLong("queue-generation", write.generation)
            if (!cursorEditor.commit()) throw IllegalStateException("Playback queue cursor commit failed")
            if (arrangementJson != null && legacyPreferences != null && hasLegacyQueueKeys(legacyPreferences)) {
                legacyPreferences.edit().apply {
                    for (key in LEGACY_QUEUE_KEYS) remove(key)
                }.apply()
            }
        }
        if (write.writeArrangement) synchronized(writeLock) {
            restoreControlsNeedRewrite = false
            migratingFromLegacy = false
        }
        markRequestCommitted(write.generation)
    }

    /** Test seam: waits for this store's coalesced payload writes and rethrows a persistence failure. */
    internal fun awaitPendingWrites() {
        val target = synchronized(writeLock) { lastScheduledGeneration }
        while (true) {
            val latch = synchronized(writeLock) {
                if (lastCompletedGeneration >= target && pendingPayloadWrite == null && !writerScheduled) null
                else writerFinished
            } ?: break
            latch.await()
        }
        while (true) {
            val controls = synchronized(writeLock) { pendingControlWrites.toList() }
            if (controls.isEmpty()) break
            controls.forEach(CountDownLatch::await)
        }
        val failure = synchronized(writeLock) { lastWriteFailure ?: lastControlWriteFailure }
        if (failure != null) throw IllegalStateException("Playback queue payload persistence failed", failure)
    }

    private fun latestPendingCheckpoint(): QueueCheckpoint? = synchronized(requestLock) {
        latestRequests.lastOrNull { it.preferences.get() === preferences }?.checkpoint
    }

    /** Returns true if this writer is superseding another service's pending
     * snapshot. A progress update then has to take responsibility for the rows
     * and versions too, since the old writer may skip its obsolete work. */
    private fun rememberLatestRequest(generation: Long, checkpoint: QueueCheckpoint): Boolean = synchronized(requestLock) {
        latestRequests.removeAll { it.preferences.get() == null }
        val existing = latestRequests.lastOrNull { it.preferences.get() === preferences }
        val takingOver = existing?.checkpoint != null && existing.generation != lastScheduledGeneration
        if (existing == null) latestRequests += LatestRequest(WeakReference(preferences), generation, checkpoint)
        else if (generation >= existing.generation) {
            existing.generation = generation
            existing.checkpoint = checkpoint
        }
        takingOver
    }

    private fun isSuperseded(generation: Long): Boolean = synchronized(requestLock) {
        latestRequests.lastOrNull { it.preferences.get() === preferences }?.generation?.let { it > generation } == true
    }

    private fun markRequestCommitted(generation: Long) = synchronized(requestLock) {
        latestRequests.lastOrNull { it.preferences.get() === preferences }?.let { latest ->
            // Keep the generation fence for older writers, but do not pin an
            // entire playlist in process-wide state after the service stops.
            if (latest.generation == generation) latest.checkpoint = null
        }
    }

    fun restoreVersions(arrangement: QueueArrangement) {
        val source = if (usesLegacySource()) requireNotNull(legacyPreferences) else payloadPreferences
        val versions = parseQueueVersionsForRestore(source.getString("queue-versions", "{}")) ?: return
        if (versions.length() == 0) return
        for (track in aggregateTracksForRestore(arrangement)) {
            val rows = versions.optJSONArray(track.id) ?: continue
            val matches = rows.objects().mapNotNull {
                try {
                    Track.fromJson(it)
                } catch (_: Exception) {
                    null
                }
            }
            if (matches.isNotEmpty()) playbackVersions.remember(track, matches, aggregate = true)
        }
    }

    private fun QueueCheckpoint.cursor() = Triple(currentId, position, repeat)

    companion object {
        internal const val CURSOR_PREFS = "coda-queue-cursor"
        internal const val PAYLOAD_PREFS = "coda-queue-payload"
        private val LEGACY_QUEUE_KEYS = listOf(
            "queue-arrangement", "queue-versions", "queue-slot", "queue-position",
            "queue-repeat", "queue-generation", "queue-repeat-override", "queue-shuffled-override",
            "queue", "queue-index", "queue-sources", "queue-intents",
        )
        private val requestLock = Any()
        private val latestRequests = mutableListOf<LatestRequest>()
        private val generationSequence = AtomicLong()
        private val payloadWriter = Executors.newSingleThreadExecutor { task ->
            Thread(task, "coda-playback-queue-writer").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

        private fun hasLegacyQueueKeys(prefs: SharedPreferences): Boolean =
            LEGACY_QUEUE_KEYS.any(prefs::contains)

        fun obtain(context: Context, restoreRandom: Random = Random.Default): PlaybackQueueStore {
            val app = context.applicationContext
            return PlaybackQueueStore(
                preferences = app.getSharedPreferences(CURSOR_PREFS, Context.MODE_PRIVATE),
                restoreRandom = restoreRandom,
                payloadPreferences = app.getSharedPreferences(PAYLOAD_PREFS, Context.MODE_PRIVATE),
                legacyPreferences = app.getSharedPreferences("coda", Context.MODE_PRIVATE),
            )
        }
    }
}
