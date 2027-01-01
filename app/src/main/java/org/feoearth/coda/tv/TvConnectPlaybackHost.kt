// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal data class TvPlaybackRuntimeSnapshot(
    val checkpoint: QueueCheckpoint = QueueCheckpoint(QueueArrangement(emptyList(), emptyList(), false), null, 0L, QueueRepeat.Off),
    val queueGeneration: Long = 0L,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val playbackState: Int = Player.STATE_IDLE,
    val durationMs: Long = 0L,
    val qualityLabel: String = "",
)

internal data class TvTrackVerificationFailure(
    val reason: ConnectErrorReason,
    val message: String,
)

internal sealed interface TvTrackVerification {
    data class Ready(val prepareResource: ((String) -> Unit)? = null) : TvTrackVerification
    data class Failed(val failure: TvTrackVerificationFailure) : TvTrackVerification
}

internal data class TvVolumeSnapshot(
    val fraction: Float = 0.5f,
    val fixed: Boolean = false,
)

internal interface TvConnectPlaybackBackend {
    fun captureSnapshot(): TvPlaybackRuntimeSnapshot
    suspend fun verifyAndResolveTrack(slot: ConnectSlotWire): TvTrackVerification
    fun applyHandoffCheckpoint(
        checkpoint: QueueCheckpoint,
        startPlayback: Boolean,
        prepareTargetResource: ((String) -> Unit)?,
    ): TvPlaybackRuntimeSnapshot
    fun executePlaybackCommand(action: String, params: JSONObject): Boolean
}

/**
 * TV-side Coda Connect playback host:
 * - Owns monotonic [stateVersion] and idempotent [opId] handling.
 * - Stages handoff prepares off the active player so failures never interrupt TV playback.
 * - Verifies source compatibility before committing handoffs or remote queue edits.
 * - Emits versioned [ConnectPlaybackSnapshot] updates for all connected controllers.
 */
internal class TvConnectPlaybackHost(
    private val readVolume: () -> TvVolumeSnapshot = { TvVolumeSnapshot() },
    private val applyVolume: (JSONObject) -> Boolean = { false },
    private val ensureBackend: suspend () -> TvConnectPlaybackBackend? = { null },
    private val onStateBroadcast: (ConnectPlaybackSnapshot, Boolean) -> Unit = { _, _ -> },
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private data class StagedHandoff(
        val token: String,
        val opId: String,
        val deviceId: String,
        val checkpoint: QueueCheckpoint,
        val skippedCount: Int,
        val prepareResource: ((String) -> Unit)?,
        val expiresAtMs: Long,
    )

    private data class CachedOp(
        val result: JSONObject,
        val expiresAtMs: Long,
    )

    private val instanceId = java.util.UUID.randomUUID().toString()
    private val stateVersionCounter = AtomicLong(1L)
    @Volatile private var lastOpId: String? = null
    @Volatile private var backendRef: TvConnectPlaybackBackend? = null
    private val stagedLock = Any()
    private val stagedByToken = LinkedHashMap<String, StagedHandoff>()
    private val opCacheLock = Any()
    private val recentOps = LinkedHashMap<String, CachedOp>()
    @Volatile private var lastBroadcastQueueGeneration = -1L

    fun attachBackend(backend: TvConnectPlaybackBackend) {
        backendRef = backend
        onLocalPlaybackChanged(forceFullQueue = true)
    }

    fun detachBackend(backend: TvConnectPlaybackBackend) {
        if (backendRef === backend) {
            backendRef = null
        }
    }

    fun currentStateVersion(): Long = stateVersionCounter.get()

    /** Called by TV PlaybackService / Coordinator whenever TV-side playback or queue changes. */
    fun onLocalPlaybackChanged(forceFullQueue: Boolean = false, opId: String? = null) {
        if (opId != null) lastOpId = opId
        val version = stateVersionCounter.incrementAndGet()
        val snapshot = buildSnapshot(version = version)
        val fullQueue = forceFullQueue || snapshot.queueGeneration != lastBroadcastQueueGeneration
        lastBroadcastQueueGeneration = snapshot.queueGeneration
        onStateBroadcast(snapshot, fullQueue)
    }

    fun buildSnapshot(version: Long = stateVersionCounter.get()): ConnectPlaybackSnapshot {
        val runtime = backendRef?.captureSnapshot() ?: TvPlaybackRuntimeSnapshot()
        val volume = readVolume()
        val (wireSlots, wirePerm) = encodeCheckpointForConnect(runtime.checkpoint)
        val repeatMode = runtime.checkpoint.repeat.playerMode()
        return ConnectPlaybackSnapshot(
            protocolVersion = CONNECT_PROTOCOL_VERSION,
            stateVersion = version,
            instanceId = instanceId,
            lastOpId = lastOpId,
            updatedAtMs = nowMs(),
            queueGeneration = runtime.queueGeneration,
            hasFullQueue = true,
            slots = wireSlots,
            permutation = wirePerm,
            shuffled = runtime.checkpoint.arrangement.shuffled,
            currentSlotId = runtime.checkpoint.currentId,
            positionMs = runtime.checkpoint.position.coerceAtLeast(0L),
            durationMs = runtime.durationMs.coerceAtLeast(0L),
            playing = runtime.playing,
            buffering = runtime.buffering,
            playbackState = runtime.playbackState,
            repeatMode = repeatMode,
            volume = volume.fraction.coerceIn(0f, 1f),
            volumeFixed = volume.fixed,
            qualityLabel = runtime.qualityLabel,
        )
    }

    fun handlePrepareHandoff(device: TvPairedDevice, body: JSONObject): JSONObject {
        val request = ConnectHandoffPrepareRequest.fromJson(body)
            ?: return ConnectHandoffPrepareResponse(
                ok = false,
                stateVersion = currentStateVersion(),
                reason = ConnectErrorReason.INVALID_QUEUE,
                error = ConnectErrorReason.INVALID_QUEUE.defaultMessage,
            ).toJson()

        val targetSlot = request.slots.firstOrNull { it.id == request.currentSlotId }
            ?: return ConnectHandoffPrepareResponse(
                ok = false,
                stateVersion = currentStateVersion(),
                reason = ConnectErrorReason.INVALID_QUEUE,
                error = ConnectErrorReason.INVALID_QUEUE.defaultMessage,
            ).toJson()

        staticCompatibilityFailure(targetSlot)?.let { failure ->
            return ConnectHandoffPrepareResponse(
                ok = false,
                stateVersion = currentStateVersion(),
                reason = failure.reason,
                error = failure.message,
            ).toJson()
        }

        val backend = resolveBackendBlocking()
            ?: return ConnectHandoffPrepareResponse(
                ok = false,
                stateVersion = currentStateVersion(),
                reason = ConnectErrorReason.TV_NOT_READY,
                error = ConnectErrorReason.TV_NOT_READY.defaultMessage,
            ).toJson()

        val verification = runBlocking {
            withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                backend.verifyAndResolveTrack(targetSlot)
            }
        } ?: TvTrackVerification.Failed(
            TvTrackVerificationFailure(
                ConnectErrorReason.SOURCE_UNRESOLVABLE,
                "电视端解析音源超时，已保持当前播放",
            ),
        )

        if (verification is TvTrackVerification.Failed) {
            return ConnectHandoffPrepareResponse(
                ok = false,
                stateVersion = currentStateVersion(),
                reason = verification.failure.reason,
                error = verification.failure.message,
            ).toJson()
        }

        val ready = verification as TvTrackVerification.Ready
        val (filteredCheckpoint, skippedCount) = filterPlayableConnectSlots(
            slots = request.slots,
            permutation = request.permutation,
            shuffled = request.shuffled,
            currentSlotId = request.currentSlotId,
            positionMs = request.positionMs,
            repeatMode = request.repeatMode,
        )

        val token = "hf-${UUID.randomUUID()}"
        val now = nowMs()
        synchronized(stagedLock) {
            purgeExpiredStagedLocked(now)
            // Keep at most one active pending handoff per device to avoid leaks.
            stagedByToken.entries.removeAll { it.value.deviceId == device.id }
            if (stagedByToken.size >= MAX_STAGED_HANDOFFS) {
                stagedByToken.remove(stagedByToken.keys.first())
            }
            stagedByToken[token] = StagedHandoff(
                token = token,
                opId = request.opId,
                deviceId = device.id,
                checkpoint = filteredCheckpoint,
                skippedCount = skippedCount,
                prepareResource = ready.prepareResource,
                expiresAtMs = now + HANDOFF_TTL_MS,
            )
        }
        return ConnectHandoffPrepareResponse(
            ok = true,
            handoffToken = token,
            skippedCount = skippedCount,
            stateVersion = currentStateVersion(),
        ).toJson()
    }

    @Synchronized
    fun handleCommitHandoff(device: TvPairedDevice, body: JSONObject): JSONObject {
        val request = ConnectHandoffCommitRequest.fromJson(body)
            ?: return ConnectCommandResult(
                ok = false,
                reason = ConnectErrorReason.INVALID_QUEUE,
                error = "缺少有效的交接令牌",
            ).toJson()

        lookupCachedOp(device.id, request.opId)?.let { return it }

        val staged = synchronized(stagedLock) {
            purgeExpiredStagedLocked(nowMs())
            val found = stagedByToken[request.handoffToken]
            if (found != null && found.deviceId == device.id) {
                stagedByToken.remove(request.handoffToken)
                found
            } else null
        } ?: return ConnectCommandResult(
            ok = false,
            reason = ConnectErrorReason.HANDOFF_EXPIRED,
            error = ConnectErrorReason.HANDOFF_EXPIRED.defaultMessage,
        ).toJson()

        val backend = resolveBackendBlocking()
            ?: return ConnectCommandResult(
                ok = false,
                reason = ConnectErrorReason.TV_NOT_READY,
                error = ConnectErrorReason.TV_NOT_READY.defaultMessage,
            ).toJson()

        val finalCheckpoint = staged.checkpoint.copy(position = request.positionMs.coerceAtLeast(0L))
        backend.applyHandoffCheckpoint(
            checkpoint = finalCheckpoint,
            startPlayback = request.playing,
            prepareTargetResource = staged.prepareResource,
        )
        lastOpId = request.opId
        val version = stateVersionCounter.incrementAndGet()
        val snapshot = buildSnapshot(version = version)
        lastBroadcastQueueGeneration = snapshot.queueGeneration
        onStateBroadcast(snapshot, true)

        val response = ConnectCommandResult(
            ok = true,
            state = snapshot,
            skippedCount = staged.skippedCount,
        ).toJson()
        storeCachedOp(device.id, request.opId, response)
        return response
    }

    fun handleAbortHandoff(device: TvPairedDevice, body: JSONObject): JSONObject {
        val token = body.optString("handoffToken", "").trim()
        val removed = synchronized(stagedLock) {
            purgeExpiredStagedLocked(nowMs())
            val entry = stagedByToken[token]
            if (entry != null && entry.deviceId == device.id) {
                stagedByToken.remove(token)
                true
            } else false
        }
        return JSONObject().put("ok", true).put("aborted", removed)
    }

    @Synchronized
    fun handleCommand(device: TvPairedDevice, body: JSONObject): JSONObject {
        val action = body.optString("action", "").trim().lowercase()
        val opId = body.optString("opId", "").trim()
        if (action.isEmpty()) {
            return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "缺少控制动作").toJson()
        }
        if (opId.isNotEmpty()) {
            lookupCachedOp(device.id, opId)?.let { return it }
        }
        if (action !in SUPPORTED_CONNECT_ACTIONS) {
            return ConnectCommandResult(
                ok = false,
                reason = ConnectErrorReason.INVALID_QUEUE,
                error = "不支持的连接控制指令：$action",
            ).toJson()
        }

        if (action == "volume") {
            val applied = applyVolume(body)
            if (!applied) {
                return ConnectCommandResult(ok = false, error = "电视当前不支持音量调节").toJson()
            }
            if (opId.isNotEmpty()) lastOpId = opId
            val version = stateVersionCounter.incrementAndGet()
            val snapshot = buildSnapshot(version = version)
            onStateBroadcast(snapshot, false)
            val result = ConnectCommandResult(ok = true, state = snapshot).toJson()
            if (opId.isNotEmpty()) storeCachedOp(device.id, opId, result)
            return result
        }

        val backend = resolveBackendBlocking()
            ?: return ConnectCommandResult(
                ok = false,
                reason = ConnectErrorReason.TV_NOT_READY,
                error = ConnectErrorReason.TV_NOT_READY.defaultMessage,
            ).toJson()

        if (action == "set_queue") {
            return handleSetQueueCommand(device, backend, opId, body)
        }

        if (action == "insert_next" || action == "append") {
            return handleInsertTrackCommand(device, backend, action, opId, body)
        }

        if (body.has("expectedOpId") && body.optString("expectedOpId") != lastOpId) {
            return ConnectCommandResult(ok = false, reason = ConnectErrorReason.CONFLICT).toJson()
        }
        val applied = backend.executePlaybackCommand(action, body)
        if (!applied) {
            return ConnectCommandResult(ok = false, error = "指令执行失败：$action").toJson()
        }
        if (opId.isNotEmpty()) lastOpId = opId
        val version = stateVersionCounter.incrementAndGet()
        val snapshot = buildSnapshot(version = version)
        val fullQueue = action in QUEUE_MUTATING_ACTIONS || snapshot.queueGeneration != lastBroadcastQueueGeneration
        lastBroadcastQueueGeneration = snapshot.queueGeneration
        onStateBroadcast(snapshot, fullQueue)
        val result = ConnectCommandResult(ok = true, state = snapshot).toJson()
        if (opId.isNotEmpty()) storeCachedOp(device.id, opId, result)
        return result
    }

    private fun handleSetQueueCommand(
        device: TvPairedDevice,
        backend: TvConnectPlaybackBackend,
        opId: String,
        body: JSONObject,
    ): JSONObject {
        val slotsArr = body.optJSONArray("slots")
            ?: return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "缺少播放队列").toJson()
        if (slotsArr.length() == 0 || slotsArr.length() > MAX_CONNECT_QUEUE_SLOTS) {
            return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "播放队列为空或超出上限").toJson()
        }
        val parsedSlots = ArrayList<ConnectSlotWire>(slotsArr.length())
        val seenIds = HashSet<String>(slotsArr.length())
        for (i in 0 until slotsArr.length()) {
            val slot = slotsArr.optJSONObject(i)?.let(ConnectSlotWire::fromJson)
                ?: return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "曲目数据无效").toJson()
            if (!seenIds.add(slot.id)) {
                return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "队列槽位重复").toJson()
            }
            parsedSlots.add(slot)
        }
        val requestedSlotId = body.optString("currentSlotId", "").trim().ifEmpty {
            val idx = body.optInt("startIndex", 0).coerceIn(0, parsedSlots.lastIndex)
            parsedSlots[idx].id
        }
        val targetSlot = parsedSlots.firstOrNull { it.id == requestedSlotId }
            ?: return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "目标曲目不在队列中").toJson()

        staticCompatibilityFailure(targetSlot)?.let { failure ->
            return ConnectCommandResult(ok = false, reason = failure.reason, error = failure.message).toJson()
        }

        val verification = runBlocking {
            withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                backend.verifyAndResolveTrack(targetSlot)
            }
        } ?: TvTrackVerification.Failed(
            TvTrackVerificationFailure(ConnectErrorReason.SOURCE_UNRESOLVABLE, "电视端解析音源超时，已保持当前播放"),
        )
        if (verification is TvTrackVerification.Failed) {
            return ConnectCommandResult(
                ok = false,
                reason = verification.failure.reason,
                error = verification.failure.message,
            ).toJson()
        }

        val currentRuntime = backend.captureSnapshot()
        val shuffled = if (body.has("shuffled")) body.optBoolean("shuffled") else currentRuntime.checkpoint.arrangement.shuffled
        val repeatMode = if (body.has("repeatMode")) body.optInt("repeatMode") else currentRuntime.checkpoint.repeat.playerMode()
        val targetIndex = parsedSlots.indexOfFirst { it.id == targetSlot.id }.coerceAtLeast(0)
        val permArr = body.optJSONArray("permutation")
        val permutation = buildList {
            if (permArr != null) {
                for (i in 0 until permArr.length()) add(permArr.optInt(i, -1))
            }
        }.let {
            when {
                it.isQueuePermutation(parsedSlots.size) -> it
                shuffled -> shuffledPlaybackOrder(parsedSlots.size, targetIndex)
                else -> parsedSlots.indices.toList()
            }
        }
        val positionMs = body.optLong("positionMs", 0L).coerceAtLeast(0L)
        val playing = body.optBoolean("playing", true)

        val (filteredCheckpoint, skippedCount) = filterPlayableConnectSlots(
            slots = parsedSlots,
            permutation = permutation,
            shuffled = shuffled,
            currentSlotId = targetSlot.id,
            positionMs = positionMs,
            repeatMode = repeatMode,
        )

        val ready = verification as TvTrackVerification.Ready
        backend.applyHandoffCheckpoint(
            checkpoint = filteredCheckpoint,
            startPlayback = playing,
            prepareTargetResource = ready.prepareResource,
        )
        if (opId.isNotEmpty()) lastOpId = opId
        val version = stateVersionCounter.incrementAndGet()
        val snapshot = buildSnapshot(version = version)
        lastBroadcastQueueGeneration = snapshot.queueGeneration
        onStateBroadcast(snapshot, true)
        val result = ConnectCommandResult(ok = true, state = snapshot, skippedCount = skippedCount).toJson()
        if (opId.isNotEmpty()) storeCachedOp(device.id, opId, result)
        return result
    }

    private fun handleInsertTrackCommand(
        device: TvPairedDevice,
        backend: TvConnectPlaybackBackend,
        action: String,
        opId: String,
        body: JSONObject,
    ): JSONObject {
        val slotJson = body.optJSONObject("slot")
        val trackJson = body.optJSONObject("track")
        val wireSlot = when {
            slotJson != null -> ConnectSlotWire.fromJson(slotJson)
            trackJson != null -> runCatching { Track.fromJson(trackJson) }.getOrNull()?.let { track ->
                ConnectSlotWire(
                    id = body.optString("slotId").ifBlank { QueueSlot.newId() },
                    track = sanitizeTrackForConnectWire(track),
                    localOnly = body.optBoolean("localOnly", false) || track.localUri != null,
                    privateCloudOnly = body.optBoolean("privateCloudOnly", false) || track.privateCloud,
                    offlineCacheSource = body.optBoolean("offlineCacheSource", false),
                )
            }
            else -> null
        } ?: return ConnectCommandResult(ok = false, reason = ConnectErrorReason.INVALID_QUEUE, error = "缺少有效曲目").toJson()

        staticCompatibilityFailure(wireSlot)?.let { failure ->
            return ConnectCommandResult(ok = false, reason = failure.reason, error = failure.message).toJson()
        }

        val verification = runBlocking {
            withTimeoutOrNull(PREPARE_TIMEOUT_MS) {
                backend.verifyAndResolveTrack(wireSlot)
            }
        } ?: TvTrackVerification.Failed(
            TvTrackVerificationFailure(ConnectErrorReason.SOURCE_UNRESOLVABLE, "电视端无法解析该音源，已保持当前播放"),
        )
        if (verification is TvTrackVerification.Failed) {
            return ConnectCommandResult(
                ok = false,
                reason = verification.failure.reason,
                error = verification.failure.message,
            ).toJson()
        }

        val sanitizedBody = JSONObject(body.toString()).put("track", wireSlot.track.toJson())
        val applied = backend.executePlaybackCommand(action, sanitizedBody)
        if (!applied) {
            return ConnectCommandResult(ok = false, error = "无法将曲目加入电视队列").toJson()
        }
        if (opId.isNotEmpty()) lastOpId = opId
        val version = stateVersionCounter.incrementAndGet()
        val snapshot = buildSnapshot(version = version)
        lastBroadcastQueueGeneration = snapshot.queueGeneration
        onStateBroadcast(snapshot, true)
        val result = ConnectCommandResult(ok = true, state = snapshot).toJson()
        if (opId.isNotEmpty()) storeCachedOp(device.id, opId, result)
        return result
    }

    private fun staticCompatibilityFailure(slot: ConnectSlotWire): TvTrackVerificationFailure? = when {
        slot.localOnly || slot.track.localUri != null -> TvTrackVerificationFailure(
            ConnectErrorReason.LOCAL_FILE,
            "本地文件暂不支持在电视播放，已保持当前播放",
        )
        slot.privateCloudOnly || slot.track.privateCloud -> TvTrackVerificationFailure(
            ConnectErrorReason.PRIVATE_CLOUD,
            "私密云盘曲目暂不支持跨设备接续，已保持当前播放",
        )
        slot.track.playbackProvider == null || slot.track.remoteKey.isBlank() -> {
            if (slot.offlineCacheSource) {
                TvTrackVerificationFailure(
                    ConnectErrorReason.OFFLINE_CACHE_UNSUPPORTED,
                    "此离线缓存曲目缺少可用在线音源，无法在电视端播放",
                )
            } else {
                TvTrackVerificationFailure(
                    ConnectErrorReason.SOURCE_UNRESOLVABLE,
                    "该曲目缺少有效的在线平台标识，无法在电视端播放",
                )
            }
        }
        else -> null
    }

    private fun resolveBackendBlocking(): TvConnectPlaybackBackend? {
        backendRef?.let { return it }
        return runBlocking {
            withTimeoutOrNull(BACKEND_CONNECT_TIMEOUT_MS) { ensureBackend() }
        } ?: backendRef
    }

    private fun purgeExpiredStagedLocked(now: Long) {
        stagedByToken.entries.removeAll { it.value.expiresAtMs <= now }
    }

    private fun lookupCachedOp(deviceId: String, opId: String): JSONObject? {
        val key = "$deviceId:$opId"
        val now = nowMs()
        return synchronized(opCacheLock) {
            recentOps.entries.removeAll { it.value.expiresAtMs <= now }
            recentOps[key]?.result?.let { JSONObject(it.toString()) }
        }
    }

    private fun storeCachedOp(deviceId: String, opId: String, result: JSONObject) {
        val key = "$deviceId:$opId"
        val now = nowMs()
        synchronized(opCacheLock) {
            recentOps.entries.removeAll { it.value.expiresAtMs <= now }
            while (recentOps.size >= MAX_CACHED_OPS) {
                recentOps.remove(recentOps.keys.first())
            }
            recentOps[key] = CachedOp(JSONObject(result.toString()), now + OP_CACHE_TTL_MS)
        }
    }

    companion object {
        internal const val HANDOFF_TTL_MS = 20_000L
        private const val PREPARE_TIMEOUT_MS = 15_000L
        private const val BACKEND_CONNECT_TIMEOUT_MS = 5_000L
        private const val OP_CACHE_TTL_MS = 60_000L
        private const val MAX_STAGED_HANDOFFS = 16
        private const val MAX_CACHED_OPS = 128

        private val QUEUE_MUTATING_ACTIONS = setOf(
            "set_queue",
            "insert_next",
            "append",
            "shuffle",
            "move_slot",
            "remove_slot",
            "clear_upcoming",
        )

        internal val SUPPORTED_CONNECT_ACTIONS = setOf(
            "play",
            "pause",
            "toggle",
            "seek",
            "next",
            "previous",
            "shuffle",
            "repeat",
            "set_queue",
            "insert_next",
            "append",
            "select_slot",
            "move_slot",
            "remove_slot",
            "clear_upcoming",
            "volume",
        )
    }
}
