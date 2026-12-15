package org.feoearth.coda

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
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

internal object PlaybackQueueCodec {
    fun encode(arrangement: QueueArrangement): JSONObject = JSONObject().put("version", 1)
        .put("slots", JSONArray(arrangement.slots.map { slot ->
            JSONObject().put("id", slot.id).put("track", slot.track.toJson())
                .put("source", slot.source).put("intent", slot.intent.name).put("offlineScope", slot.offlineScope)
                .put("radio", slot.radio?.encode()).put("measuredDuration", slot.measuredDuration)
        }))
        .put("order", JSONArray(arrangement.permutation)).put("shuffled", arrangement.shuffled)

    fun decode(record: JSONObject): QueueArrangement? {
        if (record.optInt("version") != 1) return null
        val items = record.optJSONArray("slots") ?: return null
        val slots = (0 until items.length()).map {
            val row = items.optJSONObject(it) ?: return null
            val id = row.string("id")?.lowercase(Locale.ROOT)?.takeIf(HandoffCodec::uuid) ?: return null
            val track = try {
                Track.fromJson(row.getJSONObject("track"))
            } catch (_: Exception) {
                null
            } ?: return null
            QueueSlot(id, track, row.optLong("source"), playbackIntent(row.string("intent")), row.string("offlineScope"),
                RadioState.decode(row.string("radio")), row.optLong("measuredDuration").takeIf { it > 0 })
        }
        if (slots.mapTo(hashSetOf(), QueueSlot::id).size != slots.size) return null
        val raw = record.optJSONArray("order") ?: return null
        val order = (0 until raw.length()).map { raw.optInt(it, -1) }
        if (!order.isQueuePermutation(slots.size)) return null
        return QueueArrangement(slots, order, record.optBoolean("shuffled"))
    }
}

internal class PlaybackQueueStore(
    private val preferences: SharedPreferences,
    private val restoreRandom: Random = Random.Default,
) {
    private data class PendingPayloadWrite(
        val generation: Long,
        val arrangement: QueueArrangement,
        val cursor: Triple<String?, Long, QueueRepeat>,
        val writeArrangement: Boolean,
        val writeVersions: Boolean,
    )

    private data class LatestRequest(
        val preferences: SharedPreferences,
        var generation: Long,
        var checkpoint: QueueCheckpoint,
        var pending: Boolean,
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
        latestPendingCheckpoint()?.let { pending ->
            if (updateWriterBaseline) synchronized(writeLock) {
                requestedArrangement = pending.arrangement
                requestedCursor = pending.cursor()
            }
            return applyRestoreControls(pending)
        }
        val arrangement = try {
            preferences.getString("queue-arrangement", null)?.let { PlaybackQueueCodec.decode(JSONObject(it)) }
        } catch (_: Exception) {
            null
        }
        if (arrangement == null) {
            val legacy = loadLegacy()
            latestPendingCheckpoint()?.let { pending ->
                if (updateWriterBaseline) synchronized(writeLock) {
                    requestedArrangement = pending.arrangement
                    requestedCursor = pending.cursor()
                }
                return applyRestoreControls(pending)
            }
            if (updateWriterBaseline) synchronized(writeLock) {
                // A legacy checkpoint has no slot identity in preferences; the next save must migrate it.
                requestedArrangement = null
                requestedCursor = null
            }
            return applyRestoreControls(legacy)
        }
        val selected = preferences.getString("queue-slot", null)?.lowercase(Locale.ROOT)
        val current = selected.takeIf { requested -> arrangement.slots.any { it.id == requested } }
        val position = if (current != null) preferences.getLong("queue-position", 0L).coerceAtLeast(0) else 0L
        val checkpoint = QueueCheckpoint(arrangement,
            current ?: arrangement.order.firstOrNull()?.let { arrangement.slots[it].id }, position,
            QueueRepeat.fromWire(preferences.getString("queue-repeat", null)))
        latestPendingCheckpoint()?.let { pending ->
            if (updateWriterBaseline) synchronized(writeLock) {
                requestedArrangement = pending.arrangement
                requestedCursor = pending.cursor()
            }
            return applyRestoreControls(pending)
        }
        generationSequence.accumulateAndGet(preferences.getLong("queue-generation", 0L)) { current, stored ->
            maxOf(current, stored)
        }
        if (updateWriterBaseline) synchronized(writeLock) {
            requestedArrangement = checkpoint.arrangement
            // Preserve the existing first save after restore, which repairs absent or stale cursor metadata.
            requestedCursor = null
        }
        return applyRestoreControls(checkpoint)
    }

    private fun applyRestoreControls(checkpoint: QueueCheckpoint): QueueCheckpoint {
        val shuffleOverride = preferences.getString("queue-shuffled-override", null)?.toBooleanStrictOrNull()
        val repeatOverride = preferences.getString("queue-repeat-override", null)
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

    private fun loadLegacy(): QueueCheckpoint {
        val list = try {
            JSONArray(preferences.getString("queue", "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val sources = preferences.getString("queue-sources", "").orEmpty().split(',')
        val intents = preferences.getString("queue-intents", "").orEmpty().split(',')
        val oldIndex = preferences.getInt("queue-index", 0)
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
            if (current != null) preferences.getLong("queue-position", 0L).coerceAtLeast(0) else 0L,
            QueueRepeat.Off)
    }

    /**
     * Every checkpoint write, including cursor-only progress, is coalesced on one background worker.
     * Arrangement JSON and its matching cursor are committed by the same SharedPreferences editor;
     * newer pending snapshots replace obsolete work rather than building an unbounded queue.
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
            if (!arrangementChanged && !cursorChanged && !refreshVersions && !retryFailedWrite && !forceArrangement && !rewriteRestoreControls) return

            val persistedGeneration = preferences.getLong("queue-generation", 0L)
            val generation = generationSequence.updateAndGet { maxOf(it, persistedGeneration) + 1L }
            rememberLatestRequest(generation, checkpoint)
            lastScheduledGeneration = generation

            val previous = pendingPayloadWrite
            pendingPayloadWrite = PendingPayloadWrite(
                generation = generation,
                arrangement = arrangement,
                cursor = cursor,
                writeArrangement = forceArrangement || arrangementChanged || retryFailedWrite || rewriteRestoreControls || previous?.writeArrangement == true,
                writeVersions = arrangementChanged || refreshVersions || retryFailedWrite || previous?.writeVersions == true,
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
                val write = synchronized(writeLock) {
                    val next = pendingPayloadWrite
                    if (next == null) {
                        writerScheduled = false
                        writerFinished?.countDown()
                        writerFinished = null
                        null
                    } else {
                        pendingPayloadWrite = null
                        if (lastWriteFailure != null) next.copy(writeArrangement = true, writeVersions = true) else next
                    }
                } ?: run {
                    drainedNormally = true
                    return
                }

                try {
                    persistPayload(write)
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
        if (isSuperseded(write.generation)) return
        val arrangementJson = if (write.writeArrangement) PlaybackQueueCodec.encode(write.arrangement).toString() else null
        val versionsJson = if (write.writeVersions) {
            val versions = JSONObject()
            write.arrangement.slots.asSequence().filter { it.intent == PlaybackIntent.Aggregate }.map { it.track }
                .distinctBy(Track::id).forEach { track ->
                    val matches = playbackVersions.aggregateTracks(track)
                    if (matches.isNotEmpty()) versions.put(track.id, JSONArray(matches.map(Track::toJson)))
                }
            versions.toString()
        } else null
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
        if (write.writeArrangement) synchronized(writeLock) { restoreControlsNeedRewrite = false }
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
        latestRequests.lastOrNull { it.preferences === preferences && it.pending }?.checkpoint
    }

    private fun rememberLatestRequest(generation: Long, checkpoint: QueueCheckpoint) = synchronized(requestLock) {
        val existing = latestRequests.lastOrNull { it.preferences === preferences }
        if (existing == null) latestRequests += LatestRequest(preferences, generation, checkpoint, pending = true)
        else if (generation >= existing.generation) {
            existing.generation = generation
            existing.checkpoint = checkpoint
            existing.pending = true
        }
    }

    private fun isSuperseded(generation: Long): Boolean = synchronized(requestLock) {
        latestRequests.lastOrNull { it.preferences === preferences }?.generation?.let { it > generation } == true
    }

    private fun markRequestCommitted(generation: Long) = synchronized(requestLock) {
        latestRequests.lastOrNull { it.preferences === preferences }?.let { latest ->
            if (latest.generation == generation) latest.pending = false
        }
    }

    fun restoreVersions(arrangement: QueueArrangement) {
        val versions = parseQueueVersionsForRestore(preferences.getString("queue-versions", "{}"))
        aggregateTracksForRestore(arrangement).forEach { track ->
            val matches = versions?.optJSONArray(track.id).objects().mapNotNull {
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
        private val requestLock = Any()
        private val latestRequests = mutableListOf<LatestRequest>()
        private val generationSequence = AtomicLong()
        private val payloadWriter = Executors.newSingleThreadExecutor { task ->
            Thread(task, "coda-playback-queue-writer").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}
