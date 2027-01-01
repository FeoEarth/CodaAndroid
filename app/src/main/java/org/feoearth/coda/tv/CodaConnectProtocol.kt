// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

internal const val CONNECT_PROTOCOL_VERSION = 1
internal const val MAX_CONNECT_QUEUE_SLOTS = 1000
internal const val MAX_CONNECT_PAYLOAD_BYTES = 4 * 1024 * 1024

internal enum class ConnectErrorReason(val wire: String, val defaultMessage: String) {
    LOCAL_FILE("local_file", "本地文件暂不支持跨设备播放"),
    PRIVATE_CLOUD("private_cloud", "私密云盘曲目暂不支持跨设备播放"),
    OFFLINE_CACHE_UNSUPPORTED("offline_cache_unsupported", "此离线缓存曲目无法在目标设备解析在线音源"),
    MISSING_PLUGIN("missing_plugin", "目标设备未安装或未启用对应音乐插件"),
    ACCOUNT_EXPIRED("account_expired", "目标设备账号已过期，请先重新登录"),
    ACCOUNT_REQUIRED("account_required", "目标设备需要登录账号或会员权限才能播放此曲目"),
    MISSING_AUDIO_SOURCE("missing_audio_source", "目标设备暂无可用音源，请检查插件与音源设置"),
    SOURCE_UNRESOLVABLE("source_unresolvable", "目标设备无法解析该曲目的音源"),
    HANDOFF_EXPIRED("handoff_expired", "播放交接已过期，请重试"),
    INVALID_QUEUE("invalid_queue", "播放队列数据无效"),
    TV_NOT_READY("tv_not_ready", "电视播放服务尚未就绪"),
    UNAUTHORIZED("unauthorized", "设备授权已失效，请重新配对"),
    NETWORK_ERROR("network_error", "无法连接到电视，请检查同一局域网连接"),
    CONFLICT("conflict", "目标播放状态已更新");

    companion object {
        fun fromWire(value: String?): ConnectErrorReason? =
            entries.firstOrNull { it.wire.equals(value?.trim(), ignoreCase = true) }
    }
}

/**
 * Strips all device-local paths, private-cloud identifiers, and private opaque metadata
 * before a [Track] crosses the LAN boundary. Credentials never leave the owning device.
 */
internal fun sanitizeTrackForConnectWire(track: Track): Track {
    val safeOpaque = if (track.localUri != null || track.privateCloud || track.cloudAccount != null) {
        null
    } else {
        track.opaqueData?.takeUnless { raw ->
            runCatching { JSONObject(raw).privateRecording() }.getOrDefault(true)
        }
    }
    return track.copy(
        localUri = null,
        localInfo = null,
        localFilename = null,
        privateCloud = false,
        cloudAccount = null,
        opaqueData = safeOpaque,
    )
}

internal data class ConnectSlotWire(
    val id: String,
    val track: Track,
    val source: Long = 0L,
    val intent: PlaybackIntent = PlaybackIntent.Normal,
    val measuredDuration: Long? = null,
    val localOnly: Boolean = false,
    val privateCloudOnly: Boolean = false,
    val offlineCacheSource: Boolean = false,
) {
    fun toQueueSlot(): QueueSlot = QueueSlot(
        id = id,
        track = sanitizeTrackForConnectWire(track),
        source = source,
        intent = if (intent == PlaybackIntent.Download) PlaybackIntent.Normal else intent,
        offlineScope = null,
        radio = null,
        measuredDuration = measuredDuration,
    )

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("track", sanitizeTrackForConnectWire(track).toJson())
        .put("source", source)
        .put("intent", if (intent == PlaybackIntent.Download) PlaybackIntent.Normal.name else intent.name)
        .apply {
            if (measuredDuration != null && measuredDuration > 0L) put("measuredDuration", measuredDuration)
            if (localOnly) put("localOnly", true)
            if (privateCloudOnly) put("privateCloudOnly", true)
            if (offlineCacheSource) put("offlineCacheSource", true)
        }

    companion object {
        fun fromQueueSlot(slot: QueueSlot): ConnectSlotWire = ConnectSlotWire(
            id = slot.id,
            track = sanitizeTrackForConnectWire(slot.track),
            source = slot.source,
            intent = if (slot.intent == PlaybackIntent.Download) PlaybackIntent.Normal else slot.intent,
            measuredDuration = slot.measuredDuration,
            localOnly = slot.track.localUri != null,
            privateCloudOnly = slot.track.privateCloud,
            offlineCacheSource = slot.intent == PlaybackIntent.Download || slot.offlineScope != null,
        )

        fun fromJson(json: JSONObject): ConnectSlotWire? {
            val id = json.optString("id", "").trim()
            val trackJson = json.optJSONObject("track") ?: return null
            val parsedTrack = runCatching { Track.fromJson(trackJson) }.getOrNull() ?: return null
            if (id.isEmpty() || parsedTrack.id.isBlank()) return null
            val localOnly = json.optBoolean("localOnly", false) || parsedTrack.localUri != null
            val privateCloudOnly = json.optBoolean("privateCloudOnly", false) || parsedTrack.privateCloud
            val offlineCache = json.optBoolean("offlineCacheSource", false)
            val measured = json.optLong("measuredDuration", 0L).takeIf { it > 0L }
            return ConnectSlotWire(
                id = id,
                track = sanitizeTrackForConnectWire(parsedTrack),
                source = json.optLong("source", 0L),
                intent = playbackIntent(json.optString("intent")).takeUnless { it == PlaybackIntent.Download }
                    ?: PlaybackIntent.Normal,
                measuredDuration = measured,
                localOnly = localOnly,
                privateCloudOnly = privateCloudOnly,
                offlineCacheSource = offlineCache,
            )
        }
    }
}

internal data class ConnectPlaybackSnapshot(
    val protocolVersion: Int = CONNECT_PROTOCOL_VERSION,
    val stateVersion: Long = 0L,
    val lastOpId: String? = null,
    val updatedAtMs: Long = 0L,
    val receivedElapsedRealtimeMs: Long = 0L,
    val queueGeneration: Long = 0L,
    val hasFullQueue: Boolean = true,
    val slots: List<ConnectSlotWire> = emptyList(),
    val permutation: List<Int> = emptyList(),
    val shuffled: Boolean = false,
    val currentSlotId: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val playbackState: Int = Player.STATE_IDLE,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    val volume: Float = 0.5f,
    val volumeFixed: Boolean = false,
    val qualityLabel: String = "",
    val instanceId: String = "",
) {
    val validPermutation: List<Int> by lazy {
        if (permutation.isQueuePermutation(slots.size)) permutation else slots.indices.toList()
    }

    val playbackSlots: List<ConnectSlotWire> by lazy {
        if (shuffled) validPermutation.map(slots::get) else slots
    }

    val logicalCurrentIndex: Int by lazy {
        if (currentSlotId.isNullOrEmpty()) -1 else playbackSlots.indexOfFirst { it.id == currentSlotId }
    }

    val currentSlot: ConnectSlotWire? get() = playbackSlots.getOrNull(logicalCurrentIndex)

    val effectiveDurationMs: Long
        get() = durationMs.takeIf { it > 0L }
            ?: currentSlot?.measuredDuration?.takeIf { it > 0L }
            ?: currentSlot?.track?.duration?.takeIf { it > 0L }
            ?: 0L

    fun interpolatedPositionMs(nowElapsedRealtimeMs: Long): Long {
        val base = positionMs.coerceAtLeast(0L)
        val ceiling = effectiveDurationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        if (!playing || buffering || playbackState != Player.STATE_READY || receivedElapsedRealtimeMs <= 0L) {
            return base.coerceAtMost(ceiling)
        }
        val elapsed = (nowElapsedRealtimeMs - receivedElapsedRealtimeMs).coerceAtLeast(0L)
        return (base + elapsed).coerceIn(0L, ceiling)
    }

    /**
     * Merges a compact (queue-omitted) update when [queueGeneration] matches.
     * Returns null when the queue changed and the caller must fetch full `/api/connect/state`.
     */
    fun mergeUpdate(incoming: ConnectPlaybackSnapshot): ConnectPlaybackSnapshot? {
        if (instanceId != incoming.instanceId) return incoming.takeIf { it.hasFullQueue }
        if (incoming.stateVersion > 0L && stateVersion > 0L && incoming.stateVersion < stateVersion) {
            return this
        }
        if (incoming.hasFullQueue) return incoming
        if (incoming.queueGeneration != queueGeneration) return null
        return incoming.copy(
            hasFullQueue = true,
            slots = slots,
            permutation = validPermutation,
        )
    }

    fun toQueueCheckpoint(): QueueCheckpoint {
        val queueSlots = slots.map(ConnectSlotWire::toQueueSlot)
        val perm = if (permutation.isQueuePermutation(queueSlots.size)) permutation else queueSlots.indices.toList()
        val repeat = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> QueueRepeat.All
            Player.REPEAT_MODE_ONE -> QueueRepeat.One
            else -> QueueRepeat.Off
        }
        return QueueCheckpoint(
            arrangement = QueueArrangement(queueSlots, perm, shuffled),
            currentId = currentSlotId,
            position = positionMs.coerceAtLeast(0L),
            repeat = repeat,
        )
    }

    fun toJson(includeFullQueue: Boolean = hasFullQueue): JSONObject = JSONObject()
        .put("ok", true)
        .put("protocolVersion", protocolVersion)
        .put("instanceId", instanceId)
        .put("stateVersion", stateVersion)
        .put("lastOpId", lastOpId ?: JSONObject.NULL)
        .put("updatedAtMs", updatedAtMs)
        .put("queueGeneration", queueGeneration)
        .put("hasFullQueue", includeFullQueue)
        .put("shuffled", shuffled)
        .put("currentSlotId", currentSlotId ?: JSONObject.NULL)
        .put("currentIndex", logicalCurrentIndex)
        .put("positionMs", positionMs.coerceAtLeast(0L))
        .put("durationMs", effectiveDurationMs)
        .put("playing", playing)
        .put("buffering", buffering)
        .put("playbackState", playbackState)
        .put("repeatMode", repeatMode)
        .put("volume", volume.toDouble().coerceIn(0.0, 1.0))
        .put("volumeFixed", volumeFixed)
        .put("qualityLabel", qualityLabel)
        .apply {
            if (includeFullQueue) {
                val slotsArr = JSONArray()
                slots.forEach { slotsArr.put(it.toJson()) }
                put("slots", slotsArr)
                val permArr = JSONArray()
                validPermutation.forEach { permArr.put(it) }
                put("permutation", permArr)
            }
        }

    companion object {
        fun fromJson(json: JSONObject, receivedElapsedRealtimeMs: Long = 0L): ConnectPlaybackSnapshot {
            val hasFull = json.optBoolean("hasFullQueue", json.has("slots"))
            val parsedSlots = if (hasFull) {
                val arr = json.optJSONArray("slots")
                buildList {
                    if (arr != null) {
                        val limit = minOf(arr.length(), MAX_CONNECT_QUEUE_SLOTS)
                        for (i in 0 until limit) {
                            arr.optJSONObject(i)?.let(ConnectSlotWire::fromJson)?.let(::add)
                        }
                    }
                }
            } else {
                emptyList()
            }
            val parsedPerm = if (hasFull) {
                val arr = json.optJSONArray("permutation")
                buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) add(arr.optInt(i, -1))
                    }
                }
            } else {
                emptyList()
            }
            val currentSlotId = if (json.isNull("currentSlotId")) null
            else json.optString("currentSlotId", "").trim().ifEmpty { null }
            val lastOpId = if (json.isNull("lastOpId")) null
            else json.optString("lastOpId", "").trim().ifEmpty { null }
            val playing = json.optBoolean("playing", false)
            val buffering = json.optBoolean("buffering", false)
            val rawState = json.optInt(
                "playbackState",
                when {
                    currentSlotId == null -> Player.STATE_IDLE
                    buffering -> Player.STATE_BUFFERING
                    else -> Player.STATE_READY
                },
            )
            return ConnectPlaybackSnapshot(
                protocolVersion = json.optInt("protocolVersion", CONNECT_PROTOCOL_VERSION),
                stateVersion = json.optLong("stateVersion", 0L),
                instanceId = json.optString("instanceId", ""),
                lastOpId = lastOpId,
                updatedAtMs = json.optLong("updatedAtMs", 0L),
                receivedElapsedRealtimeMs = receivedElapsedRealtimeMs,
                queueGeneration = json.optLong("queueGeneration", 0L),
                hasFullQueue = hasFull,
                slots = parsedSlots,
                permutation = parsedPerm,
                shuffled = json.optBoolean("shuffled", false),
                currentSlotId = currentSlotId,
                positionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L),
                durationMs = json.optLong("durationMs", 0L).coerceAtLeast(0L),
                playing = playing,
                buffering = buffering,
                playbackState = rawState,
                repeatMode = json.optInt("repeatMode", Player.REPEAT_MODE_OFF),
                volume = json.optDouble("volume", 0.5).toFloat().coerceIn(0f, 1f),
                volumeFixed = json.optBoolean("volumeFixed", false),
                qualityLabel = json.optString("qualityLabel", ""),
            )
        }
    }
}

internal data class ConnectHandoffPrepareRequest(
    val opId: String,
    val slots: List<ConnectSlotWire>,
    val permutation: List<Int>,
    val shuffled: Boolean,
    val currentSlotId: String,
    val positionMs: Long,
    val playing: Boolean,
    val repeatMode: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("protocolVersion", CONNECT_PROTOCOL_VERSION)
        .put("opId", opId)
        .put("shuffled", shuffled)
        .put("currentSlotId", currentSlotId)
        .put("positionMs", positionMs.coerceAtLeast(0L))
        .put("playing", playing)
        .put("repeatMode", repeatMode)
        .put("slots", JSONArray().apply { slots.forEach { put(it.toJson()) } })
        .put("permutation", JSONArray().apply { permutation.forEach { put(it) } })

    companion object {
        fun fromJson(json: JSONObject): ConnectHandoffPrepareRequest? {
            val opId = json.optString("opId", "").trim()
            val currentSlotId = json.optString("currentSlotId", "").trim()
            val arr = json.optJSONArray("slots") ?: return null
            if (opId.isEmpty() || currentSlotId.isEmpty() || arr.length() == 0 || arr.length() > MAX_CONNECT_QUEUE_SLOTS) {
                return null
            }
            val slots = ArrayList<ConnectSlotWire>(arr.length())
            val seenIds = HashSet<String>(arr.length())
            for (i in 0 until arr.length()) {
                val parsed = arr.optJSONObject(i)?.let(ConnectSlotWire::fromJson) ?: return null
                if (!seenIds.add(parsed.id)) return null
                slots.add(parsed)
            }
            if (currentSlotId !in seenIds) return null
            val permArr = json.optJSONArray("permutation")
            val permutation = buildList {
                if (permArr != null) {
                    for (i in 0 until permArr.length()) add(permArr.optInt(i, -1))
                }
            }.let { if (it.isQueuePermutation(slots.size)) it else slots.indices.toList() }
            return ConnectHandoffPrepareRequest(
                opId = opId,
                slots = slots,
                permutation = permutation,
                shuffled = json.optBoolean("shuffled", false),
                currentSlotId = currentSlotId,
                positionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L),
                playing = json.optBoolean("playing", false),
                repeatMode = json.optInt("repeatMode", Player.REPEAT_MODE_OFF),
            )
        }
    }
}

internal data class ConnectHandoffPrepareResponse(
    val ok: Boolean,
    val handoffToken: String? = null,
    val skippedCount: Int = 0,
    val stateVersion: Long = 0L,
    val reason: ConnectErrorReason? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .put("stateVersion", stateVersion)
        .apply {
            if (handoffToken != null) put("handoffToken", handoffToken)
            if (skippedCount > 0) put("skippedCount", skippedCount)
            if (reason != null) put("reason", reason.wire)
            if (!error.isNullOrBlank()) put("error", error)
        }

    companion object {
        fun fromJson(json: JSONObject): ConnectHandoffPrepareResponse = ConnectHandoffPrepareResponse(
            ok = json.optBoolean("ok", false),
            handoffToken = if (json.isNull("handoffToken")) null else json.optString("handoffToken", "").ifBlank { null },
            skippedCount = json.optInt("skippedCount", 0).coerceAtLeast(0),
            stateVersion = json.optLong("stateVersion", 0L),
            reason = ConnectErrorReason.fromWire(json.optString("reason")),
            error = json.optString("error", "").ifBlank { null },
        )
    }
}

internal data class ConnectHandoffCommitRequest(
    val opId: String,
    val handoffToken: String,
    val positionMs: Long,
    val playing: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("opId", opId)
        .put("handoffToken", handoffToken)
        .put("positionMs", positionMs.coerceAtLeast(0L))
        .put("playing", playing)

    companion object {
        fun fromJson(json: JSONObject): ConnectHandoffCommitRequest? {
            val opId = json.optString("opId", "").trim()
            val token = json.optString("handoffToken", "").trim()
            if (opId.isEmpty() || token.isEmpty()) return null
            return ConnectHandoffCommitRequest(
                opId = opId,
                handoffToken = token,
                positionMs = json.optLong("positionMs", 0L).coerceAtLeast(0L),
                playing = json.optBoolean("playing", false),
            )
        }
    }
}

internal data class ConnectCommandResult(
    val ok: Boolean,
    val state: ConnectPlaybackSnapshot? = null,
    val skippedCount: Int = 0,
    val reason: ConnectErrorReason? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .apply {
            if (state != null) put("state", state.toJson(includeFullQueue = true))
            if (skippedCount > 0) put("skippedCount", skippedCount)
            if (reason != null) put("reason", reason.wire)
            if (!error.isNullOrBlank()) put("error", error)
        }

    companion object {
        fun fromJson(json: JSONObject, receivedElapsedRealtimeMs: Long = 0L): ConnectCommandResult =
            ConnectCommandResult(
                ok = json.optBoolean("ok", false),
                state = json.optJSONObject("state")?.let { ConnectPlaybackSnapshot.fromJson(it, receivedElapsedRealtimeMs) },
                skippedCount = json.optInt("skippedCount", 0).coerceAtLeast(0),
                reason = ConnectErrorReason.fromWire(json.optString("reason")),
                error = json.optString("error", "").ifBlank { null },
            )
    }
}

/**
 * Converts a local [QueueCheckpoint] into a bounded wire-ready slot list and permutation
 * while preserving exact slot IDs, shuffle order, and keeping the active slot inside the window.
 */
internal fun encodeCheckpointForConnect(
    checkpoint: QueueCheckpoint,
    maxSlots: Int = MAX_CONNECT_QUEUE_SLOTS,
): Pair<List<ConnectSlotWire>, List<Int>> {
    val arrangement = checkpoint.arrangement
    val slots = arrangement.slots
    if (slots.isEmpty()) return emptyList<ConnectSlotWire>() to emptyList()
    val validPerm = if (arrangement.permutation.isQueuePermutation(slots.size)) {
        arrangement.permutation
    } else {
        slots.indices.toList()
    }
    if (slots.size <= maxSlots) {
        return slots.map(ConnectSlotWire::fromQueueSlot) to validPerm
    }
    // Window around the current slot in logical playback order so upcoming tracks survive.
    val order = if (arrangement.shuffled) validPerm else slots.indices.toList()
    val currentLogical = order.indexOfFirst { slots[it].id == checkpoint.currentId }.coerceAtLeast(0)
    val half = maxSlots / 2
    val start = (currentLogical - half).coerceIn(0, order.size - maxSlots)
    val keepOrder = order.subList(start, start + maxSlots)
    val keepPhysicalSet = keepOrder.toHashSet()
    val keptPhysical = slots.indices.filter { it in keepPhysicalSet }
    val remap = HashMap<Int, Int>(keptPhysical.size)
    keptPhysical.forEachIndexed { newIdx, oldIdx -> remap[oldIdx] = newIdx }
    val newSlots = keptPhysical.map { ConnectSlotWire.fromQueueSlot(slots[it]) }
    val newPerm = validPerm.mapNotNull { remap[it] }
    return newSlots to newPerm
}

/**
 * Filters unplayable non-current slots (`localOnly` / `privateCloudOnly`) while preserving
 * exact shuffle permutation. Never drops the current slot; caller must validate current slot first.
 */
internal fun filterPlayableConnectSlots(
    slots: List<ConnectSlotWire>,
    permutation: List<Int>,
    shuffled: Boolean,
    currentSlotId: String,
    positionMs: Long,
    repeatMode: Int,
): Pair<QueueCheckpoint, Int> {
    val rawCheckpoint = QueueCheckpoint(
        arrangement = QueueArrangement(
            slots = slots.map(ConnectSlotWire::toQueueSlot),
            permutation = if (permutation.isQueuePermutation(slots.size)) permutation else slots.indices.toList(),
            shuffled = shuffled,
        ),
        currentId = currentSlotId,
        position = positionMs.coerceAtLeast(0L),
        repeat = when (repeatMode) {
            Player.REPEAT_MODE_ALL -> QueueRepeat.All
            Player.REPEAT_MODE_ONE -> QueueRepeat.One
            else -> QueueRepeat.Off
        },
    )
    val blockedIds = slots.filter { it.id != currentSlotId && (it.localOnly || it.privateCloudOnly) }
        .mapTo(HashSet()) { it.id }
    if (blockedIds.isEmpty()) return rawCheckpoint to 0
    val filtered = rawCheckpoint.retaining { it.id !in blockedIds }
    return filtered to (slots.size - filtered.arrangement.slots.size)
}
