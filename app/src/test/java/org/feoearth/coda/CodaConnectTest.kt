// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(application = CodaApplication::class, sdk = [35], qualifiers = "zh-rCN-w411dp-h891dp-port-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CodaConnectTest : CodaSettingsComposeFixture() {

    private fun sampleTrack(
        id: String,
        title: String = "Track $id",
        localUri: String? = null,
        privateCloud: Boolean = false,
        duration: Long = 210_000L,
    ) = Track(
        id = id,
        title = title,
        artist = "Artist $id",
        album = "Album $id",
        duration = duration,
        sourceId = "netease",
        localUri = localUri,
        localFilename = if (localUri != null) "$id.flac" else null,
        privateCloud = privateCloud,
        cloudAccount = if (privateCloud) "secret-account-42" else null,
        opaqueData = if (privateCloud) """{"privateRecording":true,"token":"secret"}""" else null,
    )

    private fun sampleTv(deviceId: String = "tv-living-room", name: String = "客厅电视") = SavedTvEndpoint(
        tvName = name,
        host = "192.168.1.55",
        port = 41890,
        deviceId = deviceId,
        secretB64 = TvConnectCrypto.encodeBase64Url(TvConnectCrypto.generateSecretKey()),
    )

    private fun sampleDevice(id: String = "phone-1") = TvPairedDevice(
        id = id,
        name = "Test Phone",
        clientType = "android",
        secretB64 = TvConnectCrypto.encodeBase64Url(TvConnectCrypto.generateSecretKey()),
        pairedAt = 1_750_000_000_000L,
        lastSeenAt = 1_750_000_000_000L,
        lastSeq = 0L,
    )

    @Test
    fun protocolSanitizationWindowingAndVersionMerge() {
        // 1) Wire sanitization strips local paths, private cloud flags, cloudAccount, and private opaqueData.
        val sensitive = sampleTrack("s1", localUri = "content://media/external/audio/99", privateCloud = true)
        val wireSlot = ConnectSlotWire.fromQueueSlot(
            QueueSlot("slot-1", sensitive, intent = PlaybackIntent.Download, offlineScope = "offline-user"),
        )
        assertTrue(wireSlot.localOnly)
        assertTrue(wireSlot.privateCloudOnly)
        assertTrue(wireSlot.offlineCacheSource)
        val wireJson = wireSlot.toJson()
        val trackJson = wireJson.getJSONObject("track").toString()
        assertFalse("Local URI must never cross LAN", trackJson.contains("content://"))
        assertFalse("Cloud account must never cross LAN", trackJson.contains("secret-account-42"))
        assertFalse("Private opaque token must never cross LAN", trackJson.contains("secret"))
        val roundTripped = ConnectSlotWire.fromJson(wireJson)
        assertNotNull(roundTripped)
        assertNull(roundTripped!!.track.localUri)
        assertNull(roundTripped.track.cloudAccount)
        assertFalse(roundTripped.track.privateCloud)
        assertTrue(roundTripped.localOnly)
        assertTrue(roundTripped.privateCloudOnly)

        // 2) Windowing keeps current slot centered and preserves valid shuffle permutation.
        val slots = List(20) { idx -> QueueSlot("slot-$idx", sampleTrack("t-$idx")) }
        val reversedPerm = slots.indices.reversed().toList()
        val checkpoint = QueueCheckpoint(
            arrangement = QueueArrangement(slots, reversedPerm, shuffled = true),
            currentId = "slot-10",
            position = 45_000L,
            repeat = QueueRepeat.All,
        )
        val (encodedSlots, encodedPerm) = encodeCheckpointForConnect(checkpoint, maxSlots = 6)
        assertEquals(6, encodedSlots.size)
        assertTrue(encodedSlots.any { it.id == "slot-10" })
        assertTrue(encodedPerm.isQueuePermutation(encodedSlots.size))

        // 3) Filtering drops unplayable non-current slots while preserving permutation.
        val mixed = listOf(
            ConnectSlotWire("a", sampleTrack("a")),
            ConnectSlotWire("b", sampleTrack("b"), localOnly = true),
            ConnectSlotWire("c", sampleTrack("c"), privateCloudOnly = true),
            ConnectSlotWire("d", sampleTrack("d")),
        )
        val (filtered, skipped) = filterPlayableConnectSlots(
            slots = mixed,
            permutation = listOf(3, 1, 0, 2),
            shuffled = true,
            currentSlotId = "a",
            positionMs = 12_000L,
            repeatMode = Player.REPEAT_MODE_ONE,
        )
        assertEquals(2, skipped)
        assertEquals(listOf("a", "d"), filtered.arrangement.slots.map { it.id })
        assertEquals(listOf(1, 0), filtered.arrangement.permutation)
        assertEquals(QueueRepeat.One, filtered.repeat)

        // 4) Snapshot merge enforces monotonic stateVersion, merges compact same-gen updates, and detects queueGeneration changes.
        val base = ConnectPlaybackSnapshot(
            stateVersion = 10L,
            queueGeneration = 3L,
            hasFullQueue = true,
            slots = listOf(ConnectSlotWire("a", sampleTrack("a")), ConnectSlotWire("d", sampleTrack("d"))),
            permutation = listOf(0, 1),
            currentSlotId = "a",
            positionMs = 30_000L,
            durationMs = 210_000L,
            playing = true,
            playbackState = Player.STATE_READY,
            receivedElapsedRealtimeMs = 1_000L,
        )
        assertEquals(35_000L, base.interpolatedPositionMs(6_000L))
        assertEquals(30_000L, base.copy(playing = false).interpolatedPositionMs(6_000L))

        val stale = base.copy(stateVersion = 9L, positionMs = 1_000L)
        assertEquals(base, base.mergeUpdate(stale))
        val restarted = stale.copy(instanceId = "new-tv-process", stateVersion = 1L)
        assertEquals(restarted, base.mergeUpdate(restarted))
        assertNull(base.mergeUpdate(restarted.copy(hasFullQueue = false)))
        assertEquals(restarted.instanceId, ConnectPlaybackSnapshot.fromJson(restarted.toJson()).instanceId)

        val compactSameGen = base.copy(
            stateVersion = 11L,
            hasFullQueue = false,
            slots = emptyList(),
            permutation = emptyList(),
            positionMs = 50_000L,
        )
        val merged = base.mergeUpdate(compactSameGen)
        assertNotNull(merged)
        assertEquals(2, merged!!.slots.size)
        assertEquals(50_000L, merged.positionMs)

        val compactNewGen = compactSameGen.copy(stateVersion = 12L, queueGeneration = 4L)
        assertNull(base.mergeUpdate(compactNewGen))
    }

    @Test
    fun tvHostPrepareCommitIdempotencyAndSourceCompatibilityGuard() {
        var now = 100_000L
        var activeCheckpoint = QueueCheckpoint(
            arrangement = QueueArrangement(listOf(QueueSlot("tv-0", sampleTrack("tv-0"))), listOf(0), false),
            currentId = "tv-0",
            position = 20_000L,
            repeat = QueueRepeat.Off,
        )
        var tvPlaying = true
        var queueGen = 1L
        val applyCount = AtomicInteger(0)
        var nextVerification: TvTrackVerification = TvTrackVerification.Ready()

        val backend = object : TvConnectPlaybackBackend {
            override fun captureSnapshot() = TvPlaybackRuntimeSnapshot(
                checkpoint = activeCheckpoint,
                queueGeneration = queueGen,
                playing = tvPlaying,
                buffering = false,
                playbackState = Player.STATE_READY,
                durationMs = 210_000L,
                qualityLabel = "无损 FLAC",
            )
            override suspend fun verifyAndResolveTrack(slot: ConnectSlotWire): TvTrackVerification = nextVerification
            override fun applyHandoffCheckpoint(
                checkpoint: QueueCheckpoint,
                startPlayback: Boolean,
                prepareTargetResource: ((String) -> Unit)?,
            ): TvPlaybackRuntimeSnapshot {
                applyCount.incrementAndGet()
                activeCheckpoint = checkpoint
                tvPlaying = startPlayback
                queueGen++
                return captureSnapshot()
            }
            override fun executePlaybackCommand(action: String, params: JSONObject): Boolean {
                when (action) {
                    "pause" -> tvPlaying = false
                    "play" -> tvPlaying = true
                    else -> return false
                }
                return true
            }
        }

        val broadcasts = mutableListOf<Pair<Long, Boolean>>()
        val host = TvConnectPlaybackHost(
            readVolume = { TvVolumeSnapshot(fraction = 0.65f, fixed = false) },
            applyVolume = { true },
            onStateBroadcast = { snap, full -> broadcasts += snap.stateVersion to full },
            nowMs = { now },
        )
        host.attachBackend(backend)
        val device = sampleDevice()

        // 1) Static compatibility rejections (local file & private cloud) never mutate TV playback.
        val localReq = ConnectHandoffPrepareRequest(
            opId = "op-local",
            slots = listOf(ConnectSlotWire("s-local", sampleTrack("l1"), localOnly = true)),
            permutation = listOf(0),
            shuffled = false,
            currentSlotId = "s-local",
            positionMs = 10_000L,
            playing = true,
            repeatMode = Player.REPEAT_MODE_OFF,
        )
        val localResp = ConnectHandoffPrepareResponse.fromJson(host.handlePrepareHandoff(device, localReq.toJson()))
        assertFalse(localResp.ok)
        assertEquals(ConnectErrorReason.LOCAL_FILE, localResp.reason)
        assertEquals(0, applyCount.get())
        assertEquals("tv-0", activeCheckpoint.currentId)

        val cloudReq = localReq.copy(
            opId = "op-cloud",
            slots = listOf(ConnectSlotWire("s-cloud", sampleTrack("c1"), privateCloudOnly = true)),
            currentSlotId = "s-cloud",
        )
        val cloudResp = ConnectHandoffPrepareResponse.fromJson(host.handlePrepareHandoff(device, cloudReq.toJson()))
        assertFalse(cloudResp.ok)
        assertEquals(ConnectErrorReason.PRIVATE_CLOUD, cloudResp.reason)
        assertEquals(0, applyCount.get())

        // 2) Dynamic verification failure (missing plugin / account required / offline cache) rejects cleanly without disturbing TV.
        val validSlot = ConnectSlotWire("s-ok", sampleTrack("ok-1"))
        val validReq = ConnectHandoffPrepareRequest(
            opId = "op-missing-plugin",
            slots = listOf(validSlot, ConnectSlotWire("s-drop", sampleTrack("drop"), localOnly = true)),
            permutation = listOf(1, 0),
            shuffled = true,
            currentSlotId = "s-ok",
            positionMs = 33_000L,
            playing = true,
            repeatMode = Player.REPEAT_MODE_ALL,
        )
        nextVerification = TvTrackVerification.Failed(
            TvTrackVerificationFailure(ConnectErrorReason.MISSING_PLUGIN, "电视端未安装对应插件"),
        )
        val missingPluginResp = ConnectHandoffPrepareResponse.fromJson(host.handlePrepareHandoff(device, validReq.toJson()))
        assertFalse(missingPluginResp.ok)
        assertEquals(ConnectErrorReason.MISSING_PLUGIN, missingPluginResp.reason)
        assertEquals(0, applyCount.get())
        assertTrue(tvPlaying)

        // 3) Successful prepare + commit applies filtered queue & live commit position, and opId replay is idempotent.
        nextVerification = TvTrackVerification.Ready()
        val prepResp = ConnectHandoffPrepareResponse.fromJson(
            host.handlePrepareHandoff(device, validReq.copy(opId = "op-prep-1").toJson()),
        )
        assertTrue(prepResp.ok)
        assertNotNull(prepResp.handoffToken)
        assertEquals(1, prepResp.skippedCount)
        assertEquals("Prepare alone must not interrupt active TV playback", 0, applyCount.get())

        val commitReq = ConnectHandoffCommitRequest(
            opId = "op-commit-1",
            handoffToken = prepResp.handoffToken!!,
            positionMs = 34_500L,
            playing = true,
        )
        val commit1 = ConnectCommandResult.fromJson(host.handleCommitHandoff(device, commitReq.toJson()))
        assertTrue(commit1.ok)
        assertEquals(1, applyCount.get())
        assertEquals("s-ok", commit1.state?.currentSlotId)
        assertEquals(34_500L, commit1.state?.positionMs)
        assertEquals(1, commit1.skippedCount)
        assertEquals(1, commit1.state?.slots?.size)
        val committedVersion = commit1.state!!.stateVersion

        // Retrying same commit opId returns cached result without applying twice.
        val commitRetry = ConnectCommandResult.fromJson(host.handleCommitHandoff(device, commitReq.toJson()))
        assertTrue(commitRetry.ok)
        assertEquals(1, applyCount.get())
        assertEquals(committedVersion, commitRetry.state?.stateVersion)

        // 4) Expired token and aborted token are rejected cleanly.
        val prepExpire = ConnectHandoffPrepareResponse.fromJson(
            host.handlePrepareHandoff(device, validReq.copy(opId = "op-prep-2").toJson()),
        )
        now += 30_000L
        val expiredCommit = ConnectCommandResult.fromJson(
            host.handleCommitHandoff(
                device,
                ConnectHandoffCommitRequest("op-commit-expired", prepExpire.handoffToken!!, 1_000L, true).toJson(),
            ),
        )
        assertFalse(expiredCommit.ok)
        assertEquals(ConnectErrorReason.HANDOFF_EXPIRED, expiredCommit.reason)

        val prepAbort = ConnectHandoffPrepareResponse.fromJson(
            host.handlePrepareHandoff(device, validReq.copy(opId = "op-prep-3").toJson()),
        )
        val abortResp = host.handleAbortHandoff(device, JSONObject().put("handoffToken", prepAbort.handoffToken))
        assertTrue(abortResp.getBoolean("aborted"))
        val afterAbortCommit = ConnectCommandResult.fromJson(
            host.handleCommitHandoff(
                device,
                ConnectHandoffCommitRequest("op-commit-aborted", prepAbort.handoffToken!!, 1_000L, true).toJson(),
            ),
        )
        assertFalse(afterAbortCommit.ok)
        assertEquals(ConnectErrorReason.HANDOFF_EXPIRED, afterAbortCommit.reason)

        // 5) Remote set_queue with unplayable local track fails cleanly without mutating active playback.
        val badSetQueue = ConnectCommandResult.fromJson(
            host.handleCommand(
                device,
                JSONObject()
                    .put("action", "set_queue")
                    .put("opId", "op-bad-queue")
                    .put("startIndex", 0)
                    .put("slots", JSONArray().put(ConnectSlotWire("bad-local", sampleTrack("bl"), localOnly = true).toJson())),
            ),
        )
        assertFalse(badSetQueue.ok)
        assertEquals(ConnectErrorReason.LOCAL_FILE, badSetQueue.reason)
        assertEquals("s-ok", activeCheckpoint.currentId)
    }

    @Test
    fun controllerBidirectionalHandoffDisconnectSyncAndLockScreenCommands() {
        val looper = Looper.getMainLooper()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var clockNow = 10_000L

        val track1 = sampleTrack("song-1", "海湾来信", duration = 220_000L)
        val track2 = sampleTrack("song-2", "初夏放映室", duration = 240_000L)
        val slot1 = QueueSlot("slot-1", track1)
        val slot2 = QueueSlot("slot-2", track2)

        var localCheckpoint = QueueCheckpoint(
            arrangement = QueueArrangement(listOf(slot1, slot2), listOf(0, 1), shuffled = false),
            currentId = "slot-1",
            position = 18_000L,
            repeat = QueueRepeat.Off,
        )
        var localPlaying = true
        var activePlayerIsRemote = false
        var localPausedForHandoffCount = 0
        var localResumedAfterFailCount = 0
        var activateLocalCount = 0
        var localReturnFailMessage: String? = null
        val publishedQueues = CopyOnWriteArrayList<Pair<List<String>, String?>>()

        val localHost = object : CodaConnectLocalHost {
            override fun captureLocalPlayback() = LocalPlaybackSnapshot(localCheckpoint, localPlaying)
            override fun pauseLocalForHandoff() {
                localPausedForHandoffCount++
                localPlaying = false
            }
            override fun resumeLocalAfterFailedCommit() {
                localResumedAfterFailCount++
                localPlaying = true
            }
            override fun activateRemotePlayer(remotePlayer: CodaConnectRemotePlayer) {
                activePlayerIsRemote = true
            }
            override fun activateLocalPlayer() {
                activateLocalCount++
                activePlayerIsRemote = false
            }
            override fun publishRemoteQueue(slots: List<QueueSlot>, currentId: String?) {
                publishedQueues += slots.map { it.id } to currentId
            }
            override suspend fun prepareLocalForReturn(checkpoint: QueueCheckpoint): LocalPrepareResult {
                localReturnFailMessage?.let { return LocalPrepareResult.Failed(it) }
                return LocalPrepareResult.Ready(
                    applyOnMain = { pos, playing ->
                        localCheckpoint = checkpoint.copy(position = pos)
                        localPlaying = playing
                    },
                    rollbackOnMain = {},
                )
            }
        }

        val tv = sampleTv()
        var tvSnapshot = ConnectPlaybackSnapshot(
            stateVersion = 1L,
            queueGeneration = 1L,
            hasFullQueue = true,
            slots = listOf(ConnectSlotWire.fromQueueSlot(slot1), ConnectSlotWire.fromQueueSlot(slot2)),
            permutation = listOf(0, 1),
            shuffled = false,
            currentSlotId = "slot-1",
            positionMs = 18_000L,
            durationMs = 220_000L,
            playing = true,
            playbackState = Player.STATE_READY,
            repeatMode = Player.REPEAT_MODE_OFF,
            volume = 0.5f,
            receivedElapsedRealtimeMs = clockNow,
        )
        var prepareResponseOverride: ConnectHandoffPrepareResponse? = null
        var failCommit = false
        var changeSongDuringPrepare = false
        var loseCommitResponse = false
        var losePauseResponse = false
        var offline = false
        val abortedTokens = CopyOnWriteArrayList<String>()
        val sentCommands = CopyOnWriteArrayList<JSONObject>()
        var sseEvents = Channel<Pair<String, String>>(Channel.UNLIMITED)
        var sseExitCode = 200
        var sseShouldThrow = false

        val fakeClient = object : CodaConnectClient {
            override suspend fun fetchState(tv: SavedTvEndpoint): ConnectPlaybackSnapshot =
                if (offline) throw IOException("unreachable") else tvSnapshot.copy(receivedElapsedRealtimeMs = clockNow)

            override suspend fun prepareHandoff(
                tv: SavedTvEndpoint,
                request: ConnectHandoffPrepareRequest,
            ): ConnectHandoffPrepareResponse {
                if (changeSongDuringPrepare) localCheckpoint = localCheckpoint.copy(currentId = "slot-2")
                prepareResponseOverride?.let { return it }
                return ConnectHandoffPrepareResponse(ok = true, handoffToken = "tok-1", stateVersion = tvSnapshot.stateVersion)
            }

            override suspend fun commitHandoff(
                tv: SavedTvEndpoint,
                request: ConnectHandoffCommitRequest,
            ): ConnectCommandResult {
                if (failCommit) {
                    return ConnectCommandResult(ok = false, reason = ConnectErrorReason.TV_NOT_READY, error = "TV commit failed")
                }
                tvSnapshot = tvSnapshot.copy(
                    stateVersion = tvSnapshot.stateVersion + 1L,
                    positionMs = request.positionMs,
                    playing = request.playing,
                    lastOpId = request.opId,
                    receivedElapsedRealtimeMs = clockNow,
                )
                if (loseCommitResponse) throw IOException("lost commit response")
                return ConnectCommandResult(ok = true, state = tvSnapshot)
            }

            override suspend fun abortHandoff(tv: SavedTvEndpoint, handoffToken: String) {
                abortedTokens += handoffToken
            }

            override suspend fun sendCommand(tv: SavedTvEndpoint, body: JSONObject): ConnectCommandResult {
                sentCommands += JSONObject(body.toString())
                val action = body.optString("action")
                tvSnapshot = when (action) {
                    "pause" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, playing = false)
                    "play" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, playing = true)
                    "seek" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, positionMs = body.optLong("positionMs"))
                    "next" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, currentSlotId = "slot-2", positionMs = 0L)
                    "previous" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, currentSlotId = "slot-1", positionMs = 0L)
                    "shuffle" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, shuffled = body.optBoolean("enabled"))
                    "repeat" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, repeatMode = body.optInt("repeatMode"))
                    "volume" -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, volume = body.optDouble("level", 0.5).toFloat())
                    else -> tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L)
                }.copy(receivedElapsedRealtimeMs = clockNow, lastOpId = body.optString("opId"))
                if (losePauseResponse && action == "pause") throw IOException("lost pause response")
                return ConnectCommandResult(ok = true, state = tvSnapshot)
            }

            override suspend fun streamEvents(tv: SavedTvEndpoint, onEvent: (String, String) -> Unit): Int {
                if (sseShouldThrow) throw IOException("LAN unreachable")
                for ((event, data) in sseEvents) {
                    onEvent(event, data)
                }
                return sseExitCode
            }
        }

        val notices = CopyOnWriteArrayList<String>()
        val controller = CodaConnectController(
            scope = scope,
            localHost = localHost,
            client = fakeClient,
            looper = looper,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined,
            elapsedRealtimeMs = { clockNow },
            publishRouteState = {},
            publishNotice = { notices += it },
            reconnectBaseDelayMs = 60_000L,
        )

        fun drainMain() {
            shadowOf(looper).idle()
        }

        try {
            // 1) Phone -> TV prepare failure keeps local playback untouched (no pause, no dual playback).
            prepareResponseOverride = ConnectHandoffPrepareResponse(
                ok = false,
                reason = ConnectErrorReason.LOCAL_FILE,
                error = ConnectErrorReason.LOCAL_FILE.defaultMessage,
            )
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertEquals(0, localPausedForHandoffCount)
            assertTrue(localPlaying)
            assertFalse(activePlayerIsRemote)
            assertTrue(notices.last().contains("本地文件"))

            // 2) Phone -> TV commit failure aborts staged token and resumes local cleanly.
            prepareResponseOverride = null
            failCommit = true
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertEquals(1, localPausedForHandoffCount)
            assertEquals(1, localResumedAfterFailCount)
            assertEquals(listOf("tok-1"), abortedTokens.toList())
            assertTrue(localPlaying)
            assertFalse(activePlayerIsRemote)

            // 3) Successful Phone -> TV handoff switches active player to remotePlayer with REMOTE DeviceInfo.
            failCommit = false
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Remote, controller.state.phase)
            assertEquals(tv.deviceId, controller.state.activeTv?.deviceId)
            assertFalse("Phone local deck must stay paused after handoff", localPlaying)
            assertTrue(activePlayerIsRemote)
            assertEquals(DeviceInfo.PLAYBACK_TYPE_REMOTE, controller.remotePlayer.deviceInfo.playbackType)
            assertEquals(2, controller.remotePlayer.mediaItemCount)
            assertEquals(0, controller.remotePlayer.currentMediaItemIndex)
            assertTrue(controller.remotePlayer.isPlaying)
            assertTrue(publishedQueues.isNotEmpty())

            // 4) Lock-screen / media-key / player commands route cleanly to TV via SimpleBasePlayer adapter.
            controller.remotePlayer.pause()
            controller.remotePlayer.play()
            controller.remotePlayer.seekTo(42_000L)
            controller.remotePlayer.seekToNext()
            controller.remotePlayer.shuffleModeEnabled = true
            controller.remotePlayer.repeatMode = Player.REPEAT_MODE_ALL
            controller.remotePlayer.setDeviceVolume(75, 0)
            drainMain()
            val actions = sentCommands.map { it.getString("action") }
            assertTrue(actions.containsAll(listOf("pause", "play", "seek", "next", "shuffle", "repeat", "volume")))
            assertEquals("slot-2", controller.remotePlayer.currentSnapshot().currentSlotId)
            assertTrue(controller.remotePlayer.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL, controller.remotePlayer.repeatMode)

            // 5) Multi-controller SSE sync: newer state applies, stale stateVersion ignored, bumped queueGeneration triggers resync.
            val remoteAdvance = tvSnapshot.copy(
                stateVersion = tvSnapshot.stateVersion + 5L,
                currentSlotId = "slot-2",
                positionMs = 95_000L,
                playing = true,
            )
            tvSnapshot = remoteAdvance
            sseEvents.trySend("connect_state" to remoteAdvance.toJson(includeFullQueue = true).toString())
            drainMain()
            assertEquals(95_000L, controller.remotePlayer.currentSnapshot().positionMs)
            assertEquals(remoteAdvance.stateVersion, controller.state.stateVersion)

            val staleUpdate = remoteAdvance.copy(stateVersion = remoteAdvance.stateVersion - 2L, positionMs = 5_000L)
            sseEvents.trySend("connect_state" to staleUpdate.toJson(includeFullQueue = true).toString())
            drainMain()
            assertEquals(95_000L, controller.remotePlayer.currentSnapshot().positionMs)

            // 6) TV -> Phone prepare failure keeps TV playing in Remote (never interrupts TV).
            localReturnFailMessage = "本机解析失败"
            val pauseCallsBefore = sentCommands.count { it.getString("action") == "pause" }
            controller.switchToLocal()
            drainMain()
            assertEquals(CodaConnectPhase.Remote, controller.state.phase)
            assertEquals(pauseCallsBefore, sentCommands.count { it.getString("action") == "pause" })
            assertTrue(activePlayerIsRemote)

            val resumed = remoteAdvance.copy(stateVersion = remoteAdvance.stateVersion + 1, positionMs = 98_000L)
            sseEvents.trySend("connect_state" to resumed.toJson(includeFullQueue = true).toString())
            drainMain()
            assertEquals(98_000L, controller.remotePlayer.currentSnapshot().positionMs)

            // 7) Successful TV -> Phone uses TV's latest live state (slot-2 @ 95_000ms), pauses TV, and resumes local.
            localReturnFailMessage = null
            val freshTv = tvSnapshot.copy(stateVersion = tvSnapshot.stateVersion + 1L, currentSlotId = "slot-2", positionMs = 95_000L, playing = true)
            tvSnapshot = freshTv
            sseEvents.close()
            controller.switchToLocal()
            drainMain()
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertFalse(activePlayerIsRemote)
            assertEquals("slot-2", localCheckpoint.currentId)
            assertEquals(95_000L, localCheckpoint.position)
            assertTrue(localPlaying)
            assertFalse("TV must be paused on commit to prevent dual playback", tvSnapshot.playing)

            // 8) Network disconnect during Remote enters Reconnecting, keeps TV playing, and NEVER auto-starts phone!
            sseEvents = Channel(Channel.UNLIMITED)
            sseShouldThrow = true
            val activateLocalBeforeDrop = activateLocalCount
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Reconnecting, controller.state.phase)
            assertEquals(Player.STATE_BUFFERING, controller.remotePlayer.playbackState)
            assertFalse("Local playback must NEVER auto-start on disconnect", localPlaying)
            assertEquals(activateLocalBeforeDrop, activateLocalCount)

            // 9) 401 Unauthorized revocation returns cleanly to paused Local.
            sseShouldThrow = false
            sseEvents = Channel(Channel.UNLIMITED)
            sseExitCode = 401
            sseEvents.close()
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertFalse("Local playback must stay paused after 401 revoke", localPlaying)

            // The remote can take over live TV audio without pushing its own queue first.
            tvSnapshot = tvSnapshot.copy(currentSlotId = "slot-1", positionMs = 47_000L, playing = true)
            controller.switchToLocal(tv)
            drainMain()
            assertTrue(localPlaying)
            assertEquals("slot-1", localCheckpoint.currentId)
            assertEquals(47_000L, localCheckpoint.position)
            assertFalse(tvSnapshot.playing)
            assertEquals("slot-1", sentCommands.last().getString("expectedSlotId"))

            changeSongDuringPrepare = true
            val pauses = localPausedForHandoffCount
            controller.switchToTv(tv)
            drainMain()
            assertEquals(pauses, localPausedForHandoffCount)
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertTrue(localPlaying)

            changeSongDuringPrepare = false
            loseCommitResponse = true
            sseEvents = Channel(Channel.UNLIMITED)
            sseExitCode = 200
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Remote, controller.state.phase)
            assertFalse(localPlaying)
            assertTrue(tvSnapshot.playing)

            losePauseResponse = true
            controller.switchToLocal()
            drainMain()
            assertEquals(CodaConnectPhase.Local, controller.state.phase)
            assertTrue(localPlaying)
            assertFalse(tvSnapshot.playing)

            offline = true
            controller.switchToTv(tv)
            drainMain()
            assertEquals(CodaConnectPhase.Reconnecting, controller.state.phase)
            assertTrue(tvSnapshot.playing)
            assertFalse(localPlaying)
            offline = false
            val reboot = tvSnapshot.copy(stateVersion = 1L, instanceId = "boot-2", positionMs = 1_111)
            sseEvents.trySend("connect_state" to reboot.toJson().toString())
            sseEvents.trySend("connect_state" to tvSnapshot.toJson().toString())
            drainMain()
            assertEquals("boot-2", controller.remotePlayer.currentSnapshot().instanceId)
            assertEquals(1L, controller.state.stateVersion)

            // Choosing to follow existing playback must not stage or replace the TV queue.
            controller.disconnectRemote()
            localPlaying = true
            val existing = tvSnapshot.copy(positionMs = 41_234L, stateVersion = 3L)
            tvSnapshot = existing
            controller.switchToTv(tv, followExisting = true)
            drainMain()
            assertEquals(existing, tvSnapshot)
            assertFalse(localPlaying)
            assertEquals(CodaConnectPhase.Remote, controller.state.phase)
            assertEquals(41_234L, controller.remotePlayer.currentSnapshot().positionMs)
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test
    fun audioOutputMenuListsPairedTvAndSwitchesDirectlyWithoutForcingRemoteSheet() {
        val tv = sampleTv(name = "客厅电视")
        var switchedTv: SavedTvEndpoint? = null
        var switchedLocal = false

        render(wide = false, content = {
            CodaMenuHost(modifier = Modifier.size(320.dp, 240.dp), captureContents = false) {
                Box(Modifier.size(320.dp, 240.dp)) {
                    AudioOutputButton(
                        iconOnly = false,
                        routeOverride = CodaConnectRouteState(phase = CodaConnectPhase.Local),
                        savedTvsOverride = listOf(tv),
                        onSwitchToTv = { switchedTv = it },
                        onSwitchToLocal = { switchedLocal = true },
                    )
                }
            }
        }) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            var trigger: androidx.compose.ui.semantics.SemanticsNode? = null
            while (trigger == null && System.nanoTime() < end) {
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS)
                (getChildAt(0) as? androidx.compose.ui.node.RootForTest)?.measureAndLayoutForTest()
                trigger = nodes().firstOrNull {
                    it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag) == "audioOutputButton"
                }
                if (trigger == null) Thread.sleep(5)
            }
            assertNotNull("Expected audioOutputButton node", trigger)

            val previous = androidx.compose.ui.platform.ViewRootForTest.onViewCreatedCallback
            var popup: androidx.compose.ui.platform.ViewRootForTest? = null
            fun settlePopup() {
                repeat(12) {
                    androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                    shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                }
            }
            try {
                androidx.compose.ui.platform.ViewRootForTest.onViewCreatedCallback = {
                    popup = it
                    previous?.invoke(it)
                }
                trigger!!.press()
                settlePopup()
                val root = checkNotNull(popup) { "Expected audio output CodaMenu popup to open" }
                root.measureAndLayoutForTest()
                val menuNodes = root.semanticsOwner.rootSemanticsNode.walk()
                assertTrue(menuNodes.any { n -> n.labels.any { it.contains("系统音频输出") } })
                val tvEntry = menuNodes.first { n -> n.labels.any { it.contains("客厅电视") } }
                tvEntry.press()
                settlePopup()
            } finally {
                androidx.compose.ui.platform.ViewRootForTest.onViewCreatedCallback = previous
            }
            assertEquals(tv, switchedTv)
            assertFalse(switchedLocal)
            // Must NOT force open the TV Remote Sheet Dialog when switching playback output.
            assertTrue(nodes().none { n -> n.labels.any { it.contains("连接手机与浏览器") } })
        }

        // Verify Remote & Reconnecting & Switching display states directly on AudioOutputButton.
        render(wide = false, content = {
            CodaMenuHost(modifier = Modifier.size(320.dp, 120.dp), captureContents = false) {
                Box(Modifier.size(320.dp, 120.dp)) {
                    AudioOutputButton(
                        iconOnly = false,
                        routeOverride = CodaConnectRouteState(phase = CodaConnectPhase.Reconnecting, activeTv = tv),
                        savedTvsOverride = listOf(tv),
                        onSwitchToLocal = { switchedLocal = true },
                    )
                }
            }
        }) {
            awaitLabel("客厅电视 · 重连中")
        }
    }
}
