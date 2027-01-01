// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LocalPlaybackSnapshot(
    val checkpoint: QueueCheckpoint,
    val isPlayingOrRequested: Boolean,
    val isPreview: Boolean = false,
)

internal sealed interface LocalPrepareResult {
    data class Ready(
        val applyOnMain: (positionMs: Long, startPlaying: Boolean) -> Unit,
        val rollbackOnMain: () -> Unit,
    ) : LocalPrepareResult

    data class Failed(val message: String) : LocalPrepareResult
}

@UnstableApi
internal interface CodaConnectLocalHost {
    fun captureLocalPlayback(): LocalPlaybackSnapshot
    fun pauseLocalForHandoff()
    fun resumeLocalAfterFailedCommit()
    fun activateRemotePlayer(remotePlayer: CodaConnectRemotePlayer)
    fun activateLocalPlayer()
    fun publishRemoteQueue(slots: List<QueueSlot>, currentId: String?)
    suspend fun prepareLocalForReturn(checkpoint: QueueCheckpoint): LocalPrepareResult
}

/**
 * Owns the Phone/Tablet Coda Connect routing state machine inside [PlaybackService]:
 * - Transitions cleanly between Local, Switching, Remote, and Reconnecting.
 * - Enforces prepare-before-switch on every handoff (Phone->TV, TV->Phone, TV->TV) so failures
 *   never interrupt active playback and never cause dual playback.
 * - Keeps Media3 [CodaConnectRemotePlayer] and [PlayerQueue] synchronized over versioned SSE.
 */
@UnstableApi
internal class CodaConnectController(
    private val scope: CoroutineScope,
    private val localHost: CodaConnectLocalHost,
    private val client: CodaConnectClient = LanCodaConnectClient(),
    private val looper: Looper = Looper.getMainLooper(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
    private val publishRouteState: (CodaConnectRouteState) -> Unit = CodaConnectRouter::update,
    private val publishNotice: (String) -> Unit = CodaConnectRouter::emitNotice,
    private val reconnectBaseDelayMs: Long = 1_500L,
) : CodaConnectCommandSink {

    private var routeState: CodaConnectRouteState = CodaConnectRouteState()
    private var routeGeneration: Long = 0L
    private var switchJob: Job? = null
    private var sseJob: Job? = null
    private var resyncJob: Job? = null
    private var closed = false
    private val handoff = CodaHandoff(client)
    private val commandLock = Mutex()
    private val retiredInstances = mutableSetOf<String>()

    val remotePlayer: CodaConnectRemotePlayer = CodaConnectRemotePlayer(
        looper = looper,
        sink = this,
        elapsedRealtimeMs = elapsedRealtimeMs,
    )

    val state: CodaConnectRouteState get() = routeState
    val isRemoteActive: Boolean get() = routeState.isRemote

    private fun updateRoute(next: CodaConnectRouteState) {
        routeState = next
        publishRouteState(next)
    }

    fun switchToTv(targetTv: SavedTvEndpoint, followExisting: Boolean = false) {
        if (closed) return
        val current = routeState
        if (current.isSwitching) {
            publishNotice("正在切换播放设备，请稍候")
            return
        }
        if (current.phase == CodaConnectPhase.Remote && current.activeTv?.deviceId == targetTv.deviceId) {
            return
        }
        val previousPhase = current.phase
        val previousTv = current.activeTv
        val generation = ++routeGeneration
        switchJob?.cancel()
        switchJob = scope.launch(mainDispatcher) {
            try {
                if (followExisting) {
                    performAttachToTv(targetTv, generation, previousPhase, previousTv)
                } else if (previousPhase == CodaConnectPhase.Remote || previousPhase == CodaConnectPhase.Reconnecting) {
                    if (previousTv != null && previousTv.deviceId != targetTv.deviceId) {
                        performTvToTvSwitch(previousTv, targetTv, previousPhase, generation)
                    } else if (previousTv != null) {
                        // Reconnecting to the same TV: trigger immediate state fetch + SSE restart.
                        performAttachToTv(targetTv, generation, fallbackPhase = previousPhase, fallbackTv = previousTv)
                    }
                } else {
                    performLocalToTvSwitch(targetTv, generation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != routeGeneration || closed) return@launch
                restoreRouteAfterFailure(previousPhase, previousTv, error.readableConnectError())
            }
        }
    }

    fun switchToLocal(source: SavedTvEndpoint? = null) {
        if (closed) return
        val current = routeState
        if (current.isSwitching) {
            publishNotice("正在切换播放设备，请稍候")
            return
        }
        if (current.phase == CodaConnectPhase.Local && source == null) return
        if (current.activeTv != null && source != null && current.activeTv.deviceId != source.deviceId) {
            publishNotice("播放设备已改变，请重新选择")
            return
        }
        val activeTv = current.activeTv ?: source ?: run {
            disconnectRemote(notice = null)
            return
        }
        val previousPhase = current.phase
        val generation = ++routeGeneration
        switchJob?.cancel()
        switchJob = scope.launch(mainDispatcher) {
            try {
                performTvToLocalSwitch(activeTv, previousPhase, generation)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (generation != routeGeneration || closed) return@launch
                restoreRouteAfterFailure(previousPhase, activeTv, error.readableConnectError())
            }
        }
    }

    /**
     * Leaves the remote TV session without pausing TV and without auto-starting local playback.
     * Used when the user explicitly disconnects (e.g. while TV is unreachable) or TV revokes pairing.
     */
    fun disconnectRemote(notice: String? = "已断开与电视的连接") {
        if (closed) return
        routeGeneration++
        switchJob?.cancel()
        switchJob = null
        sseJob?.cancel()
        sseJob = null
        resyncJob?.cancel()
        resyncJob = null
        if (routeState.isRemote || routeState.activeTv != null) {
            // Ensure local player stays paused and never unexpectedly starts audio.
            localHost.pauseLocalForHandoff()
            localHost.activateLocalPlayer()
            remotePlayer.clear()
        }
        updateRoute(CodaConnectRouteState(phase = CodaConnectPhase.Local))
        if (!notice.isNullOrBlank()) publishNotice(notice)
    }

    fun setRemoteVolume(fraction: Float) {
        if (!isRemoteActive) return
        val clamped = fraction.coerceIn(0f, 1f)
        val snap = remotePlayer.currentSnapshot()
        if (snap.volumeFixed) return
        remotePlayer.applySnapshot(snap.copy(volume = clamped), isReconnecting = routeState.isReconnecting)
        updateRoute(routeState.copy(volume = clamped))
        onSetVolumeFraction(clamped)
    }

    fun editRemoteQueue(args: Bundle): Boolean {
        if (!isRemoteActive) return false
        val tv = routeState.activeTv ?: return false
        val action = args.getString("action") ?: return false
        return when (action) {
            "next", "append" -> {
                val track = args.getString("track")?.let { encoded ->
                    runCatching { Track.fromJson(JSONObject(encoded)) }.getOrNull()
                } ?: return false
                val intent = playbackIntent(args.getString("intent"))
                val offlineScope = args.getString(OFFLINE_SCOPE_KEY)
                val localFailure = checkLocalTrackCompatibilityForTv(track, intent, offlineScope)
                if (localFailure != null) {
                    publishNotice(localFailure)
                    return true
                }
                val wireSlot = ConnectSlotWire(
                    id = QueueSlot.newId(),
                    track = sanitizeTrackForConnectWire(track),
                    intent = PlaybackIntent.Normal,
                    offlineCacheSource = intent == PlaybackIntent.Download || offlineScope != null,
                )
                dispatchRemoteCommand(
                    tv = tv,
                    body = JSONObject()
                        .put("action", if (action == "next") "insert_next" else "append")
                        .put("slot", wireSlot.toJson()),
                )
                true
            }
            "select" -> {
                val slotId = args.getString("slot") ?: return false
                onSelectSlot(slotId)
                true
            }
            "move" -> {
                val move = QueueMove(
                    generation = args.getLong("generation", -1L),
                    from = args.getString("from").orEmpty(),
                    to = args.getString("to").orEmpty(),
                    expectedCurrent = args.getString("current"),
                )
                val snapshot = remotePlayer.currentSnapshot()
                val queue = PlaybackQueue(
                    generation = PlayerQueue.state.value.generation,
                    slots = snapshot.playbackSlots.map(ConnectSlotWire::toQueueSlot),
                    currentId = snapshot.currentSlotId,
                )
                val (fromIdx, toIdx) = queue.indicesFor(move) ?: return false
                dispatchRemoteCommand(
                    tv = tv,
                    body = JSONObject()
                        .put("action", "move_slot")
                        .put("from", fromIdx)
                        .put("to", toIdx)
                        .put("slotId", move.from),
                )
                true
            }
            "remove" -> {
                val slotId = args.getString("slot") ?: return false
                dispatchRemoteCommand(
                    tv = tv,
                    body = JSONObject()
                        .put("action", "remove_slot")
                        .put("slotId", slotId),
                )
                true
            }
            "clear-upcoming" -> {
                dispatchRemoteCommand(
                    tv = tv,
                    body = JSONObject().put("action", "clear_upcoming"),
                )
                true
            }
            else -> false
        }
    }

    // --- CodaConnectCommandSink (called by CodaConnectRemotePlayer on main looper) ---

    override fun onPlayWhenReady(playWhenReady: Boolean) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", if (playWhenReady) "play" else "pause"))
    }

    override fun onStop() {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "pause"))
    }

    override fun onSeek(positionMs: Long) {
        val tv = routeState.activeTv ?: return
        val slot = remotePlayer.currentSnapshot().currentSlotId ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "seek").put("expectedSlotId", slot)
            .put("positionMs", positionMs.coerceAtLeast(0L)))
    }

    override fun onNext() {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "next"))
    }

    override fun onPrevious() {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "previous"))
    }

    override fun onSelectSlot(slotId: String) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "select_slot").put("slotId", slotId))
    }

    override fun onSetShuffle(enabled: Boolean) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "shuffle").put("enabled", enabled))
    }

    override fun onSetRepeat(repeatMode: Int) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "repeat").put("repeatMode", repeatMode))
    }

    override fun onSetVolumeFraction(fraction: Float) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "volume").put("level", fraction.toDouble().coerceIn(0.0, 1.0)))
    }

    override fun onAdjustVolumeDelta(delta: Int) {
        val tv = routeState.activeTv ?: return
        dispatchRemoteCommand(tv, JSONObject().put("action", "volume").put("delta", delta))
    }

    override fun onSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        val tv = routeState.activeTv ?: return
        if (mediaItems.isEmpty()) return
        val safeIndex = startIndex.coerceIn(0, mediaItems.lastIndex)
        val targetItem = mediaItems[safeIndex]
        val targetTrack = targetItem.track()
        if (targetTrack == null) {
            publishNotice("曲目数据无效，已保持电视当前播放")
            return
        }
        val targetIntent = targetItem.playbackIntent()
        val targetOfflineScope = targetItem.mediaMetadata.extras?.getString(OFFLINE_SCOPE_KEY)
            ?: targetItem.localSlot()?.offlineScope
        checkLocalTrackCompatibilityForTv(targetTrack, targetIntent, targetOfflineScope)?.let { reason ->
            publishNotice(reason)
            return
        }
        val slots = ArrayList<QueueSlot>(mediaItems.size)
        val seenIds = HashSet<String>(mediaItems.size)
        var targetSlotId: String? = null
        mediaItems.forEachIndexed { idx, item ->
            val track = item.track() ?: return@forEachIndexed
            val candidateId = item.queueSlotId()?.takeIf { it.isNotBlank() && seenIds.add(it) }
                ?: QueueSlot.newId().also(seenIds::add)
            if (idx == safeIndex) targetSlotId = candidateId
            slots.add(
                QueueSlot(
                    id = candidateId,
                    track = track,
                    source = item.localSlot()?.source ?: 0L,
                    intent = item.playbackIntent(),
                    offlineScope = item.mediaMetadata.extras?.getString(OFFLINE_SCOPE_KEY)
                        ?: item.localSlot()?.offlineScope,
                    measuredDuration = item.localSlot()?.measuredDuration,
                ),
            )
        }
        val resolvedTargetId = targetSlotId ?: return
        val checkpoint = QueueCheckpoint(
            arrangement = QueueArrangement(slots, slots.indices.toList(), shuffled = false),
            currentId = resolvedTargetId,
            position = startPositionMs.coerceAtLeast(0L),
            repeat = when (remotePlayer.currentSnapshot().repeatMode) {
                Player.REPEAT_MODE_ALL -> QueueRepeat.All
                Player.REPEAT_MODE_ONE -> QueueRepeat.One
                else -> QueueRepeat.Off
            },
        )
        val (wireSlots, wirePerm) = encodeCheckpointForConnect(checkpoint)
        val body = JSONObject()
            .put("action", "set_queue")
            .put("currentSlotId", resolvedTargetId)
            .put("positionMs", startPositionMs.coerceAtLeast(0L))
            .put("playing", true)
            .put("slots", JSONArray().apply { wireSlots.forEach { put(it.toJson()) } })
            .put("permutation", JSONArray().apply { wirePerm.forEach { put(it) } })
        dispatchRemoteCommand(tv, body, reportSkipped = true)
    }

    // --- Core Switch Flows ---

    private suspend fun performLocalToTvSwitch(targetTv: SavedTvEndpoint, generation: Long) {
        val local = localHost.captureLocalPlayback()
        val checkpoint = local.checkpoint
        val currentSlot = checkpoint.arrangement.slots.firstOrNull { it.id == checkpoint.currentId }

        // If local queue is empty, attach directly to TV's live playback state without overwriting TV.
        if (currentSlot == null) {
            performAttachToTv(targetTv, generation, fallbackPhase = CodaConnectPhase.Local, fallbackTv = null)
            return
        }

        // Fast-fail obvious local-only / private-cloud / custom-offline tracks BEFORE disturbing playback.
        checkLocalTrackCompatibilityForTv(
            track = currentSlot.track,
            intent = currentSlot.intent,
            offlineScope = currentSlot.offlineScope,
        )?.let { message ->
            publishNotice(message)
            return
        }

        updateRoute(
            CodaConnectRouteState(
                phase = CodaConnectPhase.Switching,
                activeTv = null,
                targetTv = targetTv,
                switchingToLocal = false,
            ),
        )

        val (wireSlots, wirePerm) = encodeCheckpointForConnect(checkpoint)
        val prepareOpId = newOpId()
        val prepareReq = ConnectHandoffPrepareRequest(
            opId = prepareOpId,
            slots = wireSlots,
            permutation = wirePerm,
            shuffled = checkpoint.arrangement.shuffled,
            currentSlotId = currentSlot.id,
            positionMs = checkpoint.position.coerceAtLeast(0L),
            playing = local.isPlayingOrRequested,
            repeatMode = checkpoint.repeat.playerMode(),
        )

        val prepareRes = withContext(ioDispatcher) { client.prepareHandoff(targetTv, prepareReq) }
        if (generation != routeGeneration || closed) {
            prepareRes.handoffToken?.let { token ->
                scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            }
            return
        }
        if (!prepareRes.ok || prepareRes.handoffToken.isNullOrBlank()) {
            updateRoute(CodaConnectRouteState(phase = CodaConnectPhase.Local))
            publishNotice(prepareRes.error ?: prepareRes.reason?.defaultMessage ?: "电视端准备播放失败，已保持本机播放")
            return
        }

        val token = prepareRes.handoffToken
        // Capture the freshest local position & play state right before pausing local deck.
        val freshLocal = localHost.captureLocalPlayback()
        if (freshLocal.checkpoint.currentId != checkpoint.currentId ||
            freshLocal.checkpoint.arrangement.slots.map { it.id } != checkpoint.arrangement.slots.map { it.id } ||
            freshLocal.checkpoint.arrangement.permutation != checkpoint.arrangement.permutation ||
            freshLocal.checkpoint.arrangement.shuffled != checkpoint.arrangement.shuffled ||
            freshLocal.checkpoint.repeat != checkpoint.repeat
        ) {
            scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            updateRoute(CodaConnectRouteState())
            publishNotice("本机曲目或队列已改变，已保持本机播放")
            return
        }
        val freshPos = if (freshLocal.isPreview) 0L else freshLocal.checkpoint.position.coerceAtLeast(0L)
        val freshPlaying = freshLocal.isPlayingOrRequested

        // Pause source BEFORE committing target to eliminate dual playback.
        localHost.pauseLocalForHandoff()

        val commitRes = withContext(ioDispatcher) {
            handoff.commit(targetTv, ConnectHandoffCommitRequest(newOpId(), token, freshPos, freshPlaying))
        }
        if (generation != routeGeneration || closed) return
        if (commitRes == null) return awaitTarget(targetTv, generation)
        if (!commitRes.ok || commitRes.state == null) {
            scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            if (freshPlaying) localHost.resumeLocalAfterFailedCommit()
            updateRoute(CodaConnectRouteState(phase = CodaConnectPhase.Local))
            publishNotice(commitRes.error ?: "切换到「${targetTv.tvName}」失败，已恢复本机播放")
            return
        }

        commitRemoteSession(targetTv, commitRes.state, generation)
        val skipped = maxOf(prepareRes.skippedCount, commitRes.skippedCount)
        val msg = if (skipped > 0) {
            "已切换到「${targetTv.tvName}」播放（已跳过 $skipped 首仅本机曲目）"
        } else {
            "已切换到「${targetTv.tvName}」播放"
        }
        publishNotice(msg)
    }

    private suspend fun performAttachToTv(
        targetTv: SavedTvEndpoint,
        generation: Long,
        fallbackPhase: CodaConnectPhase,
        fallbackTv: SavedTvEndpoint?,
    ) {
        updateRoute(
            CodaConnectRouteState(
                phase = CodaConnectPhase.Switching,
                activeTv = fallbackTv,
                targetTv = targetTv,
                switchingToLocal = false,
            ),
        )
        val snapshot = withContext(ioDispatcher) { client.fetchState(targetTv) }
        if (generation != routeGeneration || closed) return
        localHost.pauseLocalForHandoff()
        commitRemoteSession(targetTv, snapshot, generation)
        publishNotice("已连接到「${targetTv.tvName}」")
    }

    private fun awaitTarget(tv: SavedTvEndpoint, generation: Long) {
        // The target may already be audible. Keep the phone silent until a full state arrives.
        retiredInstances.clear()
        remotePlayer.clear()
        localHost.activateRemotePlayer(remotePlayer)
        enterReconnecting(tv, "正在确认「${tv.tvName}」的播放状态…")
        startSseLoop(tv, generation)
        triggerFullResync(tv, generation)
    }

    private fun resumeSource(tv: SavedTvEndpoint, snapshot: ConnectPlaybackSnapshot, pauseId: String) {
        if (snapshot.playing) scope.launch(ioDispatcher) {
            handoff.resume(tv, snapshot, pauseId, newOpId())
        }
    }

    private suspend fun performTvToLocalSwitch(
        activeTv: SavedTvEndpoint,
        previousPhase: CodaConnectPhase,
        generation: Long,
    ) {
        updateRoute(
            routeState.copy(
                phase = CodaConnectPhase.Switching,
                activeTv = activeTv,
                targetTv = null,
                switchingToLocal = true,
            ),
        )

        // Always fetch TV's latest live state before switching back to phone.
        val latest = withContext(ioDispatcher) { client.fetchState(activeTv) }
        if (generation != routeGeneration || closed) return

        val currentWire = latest.currentSlot
        if (currentWire == null || latest.slots.isEmpty()) {
            if (previousPhase == CodaConnectPhase.Local) {
                updateRoute(CodaConnectRouteState())
                publishNotice("电视当前没有可接续的曲目")
                return
            }
            sseJob?.cancel()
            sseJob = null
            resyncJob?.cancel()
            resyncJob = null
            localHost.pauseLocalForHandoff()
            localHost.activateLocalPlayer()
            remotePlayer.clear()
            updateRoute(CodaConnectRouteState(phase = CodaConnectPhase.Local))
            publishNotice("已切回本机")
            return
        }

        if (currentWire.localOnly) {
            restoreRouteAfterFailure(previousPhase, activeTv, "电视正在播放本地文件，暂不支持切回本机播放")
            return
        }
        if (currentWire.privateCloudOnly) {
            restoreRouteAfterFailure(previousPhase, activeTv, "私密云盘曲目暂不支持切回本机播放")
            return
        }

        val (filteredCheckpoint, skipped) = filterPlayableConnectSlots(
            slots = latest.slots,
            permutation = latest.validPermutation,
            shuffled = latest.shuffled,
            currentSlotId = currentWire.id,
            positionMs = latest.positionMs,
            repeatMode = latest.repeatMode,
        )

        // Target (Phone) prepares & confirms readiness BEFORE pausing source (TV).
        val prepared = localHost.prepareLocalForReturn(filteredCheckpoint)
        if (generation != routeGeneration || closed) {
            if (prepared is LocalPrepareResult.Ready) prepared.rollbackOnMain()
            return
        }
        if (prepared is LocalPrepareResult.Failed) {
            restoreRouteAfterFailure(previousPhase, activeTv, prepared.message)
            return
        }
        val ready = prepared as LocalPrepareResult.Ready

        val wasTvPlaying = latest.playing
        // Pause TV and read its exact pause position before making local audible.
        val pauseId = newOpId()
        val pauseRes = withContext(ioDispatcher) { handoff.pause(activeTv, latest, pauseId) }
        if (generation != routeGeneration || closed) {
            ready.rollbackOnMain()
            return
        }
        if (pauseRes?.ok != true) {
            ready.rollbackOnMain()
            if (pauseRes == null) resumeSource(activeTv, latest, pauseId)
            restoreRouteAfterFailure(
                previousPhase,
                activeTv,
                pauseRes?.error ?: "无法暂停电视，为避免双端同时播放已取消切换",
            )
            return
        }

        val exactPosition = pauseRes.state?.positionMs ?: latest.positionMs
        sseJob?.cancel()
        sseJob = null
        resyncJob?.cancel()
        resyncJob = null

        try {
            ready.applyOnMain(exactPosition, wasTvPlaying)
            localHost.activateLocalPlayer()
        } catch (failure: Exception) {
            ready.rollbackOnMain()
            resumeSource(activeTv, latest, pauseId)
            throw failure
        }
        remotePlayer.clear()
        updateRoute(CodaConnectRouteState(phase = CodaConnectPhase.Local))
        val msg = if (skipped > 0) "已切回本机播放（已跳过 $skipped 首仅电视曲目）" else "已切回本机播放"
        publishNotice(msg)
    }

    private suspend fun performTvToTvSwitch(
        sourceTv: SavedTvEndpoint,
        targetTv: SavedTvEndpoint,
        previousPhase: CodaConnectPhase,
        generation: Long,
    ) {
        updateRoute(
            routeState.copy(
                phase = CodaConnectPhase.Switching,
                activeTv = sourceTv,
                targetTv = targetTv,
                switchingToLocal = false,
            ),
        )
        val latest = withContext(ioDispatcher) { client.fetchState(sourceTv) }
        if (generation != routeGeneration || closed) return
        val currentWire = latest.currentSlot
        if (currentWire == null) {
            performAttachToTv(targetTv, generation, fallbackPhase = previousPhase, fallbackTv = sourceTv)
            return
        }
        if (currentWire.localOnly) {
            restoreRouteAfterFailure(previousPhase, sourceTv, "电视正在播放本地文件，暂不支持切换至其他电视")
            return
        }
        val prepareRes = withContext(ioDispatcher) {
            client.prepareHandoff(
                targetTv,
                ConnectHandoffPrepareRequest(
                    opId = newOpId(),
                    slots = latest.slots,
                    permutation = latest.validPermutation,
                    shuffled = latest.shuffled,
                    currentSlotId = currentWire.id,
                    positionMs = latest.positionMs,
                    playing = latest.playing,
                    repeatMode = latest.repeatMode,
                ),
            )
        }
        if (generation != routeGeneration || closed) {
            prepareRes.handoffToken?.let { token -> scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) } }
            return
        }
        if (!prepareRes.ok || prepareRes.handoffToken.isNullOrBlank()) {
            restoreRouteAfterFailure(
                previousPhase,
                sourceTv,
                prepareRes.error ?: "目标电视准备失败，已保持原播放",
            )
            return
        }
        val token = prepareRes.handoffToken
        val pauseId = newOpId()
        val pauseRes = withContext(ioDispatcher) { handoff.pause(sourceTv, latest, pauseId) }
        if (generation != routeGeneration || closed) {
            scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            return
        }
        if (pauseRes?.ok != true) {
            if (pauseRes == null) resumeSource(sourceTv, latest, pauseId)
            scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            restoreRouteAfterFailure(previousPhase, sourceTv, "无法暂停原电视，已取消切换")
            return
        }
        val exactPos = pauseRes.state?.positionMs ?: latest.positionMs
        val commitRes = withContext(ioDispatcher) {
            handoff.commit(targetTv, ConnectHandoffCommitRequest(newOpId(), token, exactPos, latest.playing))
        }
        if (generation != routeGeneration || closed) return
        if (commitRes == null) return awaitTarget(targetTv, generation)
        if (!commitRes.ok || commitRes.state == null) {
            scope.launch(ioDispatcher) { client.abortHandoff(targetTv, token) }
            resumeSource(sourceTv, latest, pauseId)
            restoreRouteAfterFailure(previousPhase, sourceTv, commitRes.error ?: "切换到「${targetTv.tvName}」失败")
            return
        }
        commitRemoteSession(targetTv, commitRes.state, generation)
        publishNotice("已切换到「${targetTv.tvName}」播放")
    }

    private fun commitRemoteSession(tv: SavedTvEndpoint, snapshot: ConnectPlaybackSnapshot, generation: Long) {
        retiredInstances.clear()
        val stamped = if (snapshot.receivedElapsedRealtimeMs > 0L) snapshot
        else snapshot.copy(receivedElapsedRealtimeMs = elapsedRealtimeMs())
        remotePlayer.applySnapshot(stamped, isReconnecting = false, discontinuityReason = Player.DISCONTINUITY_REASON_SEEK)
        localHost.publishRemoteQueue(stamped.playbackSlots.map(ConnectSlotWire::toQueueSlot), stamped.currentSlotId)
        localHost.activateRemotePlayer(remotePlayer)
        updateRoute(
            CodaConnectRouteState(
                phase = CodaConnectPhase.Remote,
                activeTv = client.endpoint(tv),
                targetTv = null,
                switchingToLocal = false,
                stateVersion = stamped.stateVersion,
                lastOpId = stamped.lastOpId,
                volume = stamped.volume,
                volumeFixed = stamped.volumeFixed,
                qualityLabel = stamped.qualityLabel,
                reconnectingReason = null,
            ),
        )
        startSseLoop(tv, generation)
    }

    private fun restoreRouteAfterFailure(previousPhase: CodaConnectPhase, previousTv: SavedTvEndpoint?, message: String) {
        if (previousTv == null || previousPhase == CodaConnectPhase.Local) {
            updateRoute(CodaConnectRouteState())
            if (message.isNotBlank()) publishNotice(message)
            return
        }
        updateRoute(
            routeState.copy(
                phase = previousPhase,
                activeTv = previousTv,
                targetTv = null,
                switchingToLocal = false,
            ),
        )
        // Switching invalidated the old stream generation, even if the target failed.
        startSseLoop(previousTv, routeGeneration)
        if (message.isNotBlank()) publishNotice(message)
    }

    // --- Remote Commands & Versioned SSE Synchronization ---

    private fun dispatchRemoteCommand(tv: SavedTvEndpoint, body: JSONObject, reportSkipped: Boolean = false) {
        val generation = routeGeneration
        val opId = newOpId()
        val payload = JSONObject(body.toString())
            .put("opId", opId)
            .put("expectedStateVersion", routeState.stateVersion)
        // Acquire the FIFO mutex on the caller thread before dispatching socket work.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                commandLock.withLock {
                    if (generation != routeGeneration || closed) return@launch
                    withContext(ioDispatcher) { client.sendCommand(tv, payload) }
                }
            } catch (error: CodaConnectHttpException) {
                withContext(mainDispatcher) {
                    if (generation != routeGeneration || closed) return@withContext
                    if (error.statusCode == 401) {
                        disconnectRemote(notice = ConnectErrorReason.UNAUTHORIZED.defaultMessage)
                    } else {
                        publishNotice(error.message)
                    }
                }
                return@launch
            } catch (error: Exception) {
                withContext(mainDispatcher) {
                    if (generation != routeGeneration || closed) return@withContext
                    if (routeState.isRemote) {
                        enterReconnecting(tv, "网络连接中断，正在重连…")
                    } else {
                        publishNotice(error.readableConnectError())
                    }
                }
                return@launch
            }

            withContext(mainDispatcher) {
                if (generation != routeGeneration || closed) return@withContext
                if (!result.ok) {
                    publishNotice(result.error ?: result.reason?.defaultMessage ?: "电视控制失败")
                    // Reconcile optimistic remote player state back to authoritative TV snapshot.
                    result.state?.let { applyIncomingSnapshot(tv, it, generation) }
                        ?: triggerFullResync(tv, generation)
                    return@withContext
                }
                result.state?.let { applyIncomingSnapshot(tv, it, generation) }
                if (reportSkipped && result.skippedCount > 0) {
                    publishNotice("已跳过 ${result.skippedCount} 首仅本机曲目")
                }
            }
        }
    }

    private fun startSseLoop(tv: SavedTvEndpoint, generation: Long) {
        sseJob?.cancel()
        sseJob = scope.launch(ioDispatcher) {
            var failures = 0
            while (isActive && !closed && generation == routeGeneration) {
                val target = client.endpoint(tv)
                val status = try {
                    client.streamEvents(target) { type, data ->
                        if (isActive && !closed && generation == routeGeneration) {
                            handleSseFrame(tv, generation, type, data)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }

                if (!isActive || closed || generation != routeGeneration) break

                if (client.rediscover(target)) {
                    failures = 0
                    continue
                }
                if (status == 401) {
                    withContext(mainDispatcher) {
                        if (generation == routeGeneration && !closed) {
                            disconnectRemote(notice = ConnectErrorReason.UNAUTHORIZED.defaultMessage)
                        }
                    }
                    break
                }

                failures = if (status == 200) 0 else (failures + 1).coerceAtMost(5)
                withContext(mainDispatcher) {
                    if (generation == routeGeneration && !closed && routeState.phase != CodaConnectPhase.Switching) {
                        enterReconnecting(tv, "与「${tv.tvName}」断开连接，正在重连…")
                    }
                }
                val waitMs = if (status == 200) reconnectBaseDelayMs
                else minOf(15_000L, reconnectBaseDelayMs * (1L shl failures.coerceAtMost(3)))
                delay(waitMs)
                if (!isActive || closed || generation != routeGeneration) break

                // Reconcile latest state immediately upon reconnect attempt.
                runCatching { client.fetchState(tv) }.onSuccess { latest ->
                    withContext(mainDispatcher) {
                        if (generation == routeGeneration && !closed && routeState.phase != CodaConnectPhase.Switching) {
                            applyIncomingSnapshot(tv, latest, generation)
                        }
                    }
                }
            }
        }
    }

    private fun handleSseFrame(tv: SavedTvEndpoint, generation: Long, type: String, data: String) {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return
        when (type) {
            "connect_state" -> {
                val incoming = ConnectPlaybackSnapshot.fromJson(obj, receivedElapsedRealtimeMs = elapsedRealtimeMs())
                scope.launch(mainDispatcher) {
                    if (generation != routeGeneration || closed || routeState.phase == CodaConnectPhase.Switching) return@launch
                    applyIncomingSnapshot(tv, incoming, generation)
                }
            }
            "tick" -> {
                val tickPlaying = obj.optBoolean("playing", true)
                val tickPos = obj.optLong("positionMs", -1L)
                val tickDur = obj.optLong("durationMs", -1L)
                if (tickPos < 0L) return
                val now = elapsedRealtimeMs()
                scope.launch(mainDispatcher) {
                    if (generation != routeGeneration || closed || routeState.phase != CodaConnectPhase.Remote) return@launch
                    val current = remotePlayer.currentSnapshot()
                    val interpolated = current.interpolatedPositionMs(now)
                    val drift = kotlin.math.abs(tickPos - interpolated)
                    val durationChanged = tickDur > 0L && tickDur != current.durationMs
                    if (drift > 700L || tickPlaying != current.playing || durationChanged) {
                        remotePlayer.applySnapshot(
                            current.copy(
                                playing = tickPlaying,
                                positionMs = tickPos,
                                durationMs = if (tickDur > 0L) tickDur else current.durationMs,
                                receivedElapsedRealtimeMs = now,
                            ),
                            isReconnecting = false,
                        )
                    }
                }
            }
        }
    }

    private fun applyIncomingSnapshot(tv: SavedTvEndpoint, incoming: ConnectPlaybackSnapshot, generation: Long) {
        val current = remotePlayer.currentSnapshot()
        if (incoming.instanceId in retiredInstances) return
        if (incoming.instanceId == current.instanceId && incoming.stateVersion > 0L &&
            incoming.stateVersion < current.stateVersion) return
        val merged = current.mergeUpdate(incoming)
        if (merged == null) {
            triggerFullResync(tv, generation)
            return
        }
        if (incoming.instanceId != current.instanceId) retiredInstances += current.instanceId
        val stamped = if (merged.receivedElapsedRealtimeMs > 0L) merged
        else merged.copy(receivedElapsedRealtimeMs = elapsedRealtimeMs())
        remotePlayer.applySnapshot(stamped, isReconnecting = false)
        localHost.publishRemoteQueue(stamped.playbackSlots.map(ConnectSlotWire::toQueueSlot), stamped.currentSlotId)
        updateRoute(
            CodaConnectRouteState(
                phase = CodaConnectPhase.Remote,
                activeTv = client.endpoint(tv),
                targetTv = null,
                switchingToLocal = false,
                stateVersion = stamped.stateVersion,
                lastOpId = stamped.lastOpId,
                volume = stamped.volume,
                volumeFixed = stamped.volumeFixed,
                qualityLabel = stamped.qualityLabel,
                reconnectingReason = null,
            ),
        )
    }

    private fun triggerFullResync(tv: SavedTvEndpoint, generation: Long) {
        if (resyncJob?.isActive == true) return
        resyncJob = scope.launch(ioDispatcher) {
            runCatching { client.fetchState(tv) }.onSuccess { full ->
                withContext(mainDispatcher) {
                    if (generation == routeGeneration && !closed && routeState.phase != CodaConnectPhase.Switching) {
                        applyIncomingSnapshot(tv, full, generation)
                    }
                }
            }
        }
    }

    private fun enterReconnecting(tv: SavedTvEndpoint, reason: String) {
        // Never touch or auto-start local phone playback when TV disconnects.
        remotePlayer.setReconnecting(true)
        updateRoute(
            routeState.copy(
                phase = CodaConnectPhase.Reconnecting,
                activeTv = client.endpoint(tv),
                targetTv = null,
                switchingToLocal = false,
                reconnectingReason = reason,
            ),
        )
    }

    fun close() {
        closed = true
        routeGeneration++
        switchJob?.cancel()
        sseJob?.cancel()
        resyncJob?.cancel()
        remotePlayer.clear()
        publishRouteState(CodaConnectRouteState())
    }

    private fun newOpId(): String = "op-${UUID.randomUUID()}"

    companion object {
        internal fun checkLocalTrackCompatibilityForTv(
            track: Track,
            intent: PlaybackIntent,
            offlineScope: String?,
        ): String? = when {
            track.localUri != null -> "本地文件暂不支持在电视播放，已保持当前播放"
            track.privateCloud -> "私密云盘曲目暂不支持跨设备接续，已保持当前播放"
            (intent == PlaybackIntent.Download || offlineScope != null) &&
                (track.playbackProvider == null || track.remoteKey.isBlank() || offlineScope == OfflineScope.CUSTOM_SOURCE) ->
                "此离线缓存曲目无法在电视端解析在线音源，已保持当前播放"
            track.playbackProvider == null || track.remoteKey.isBlank() ->
                "该曲目缺少有效的在线音源信息，无法在电视端播放"
            else -> null
        }

        private fun Exception.readableConnectError(): String = when (this) {
            is CodaConnectHttpException -> message
            else -> message?.takeIf { it.isNotBlank() } ?: ConnectErrorReason.NETWORK_ERROR.defaultMessage
        }
    }
}
