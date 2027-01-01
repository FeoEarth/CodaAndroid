// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.roundToInt

internal interface CodaConnectCommandSink {
    fun onPlayWhenReady(playWhenReady: Boolean)
    fun onStop()
    fun onSeek(positionMs: Long)
    fun onNext()
    fun onPrevious()
    fun onSelectSlot(slotId: String)
    fun onSetShuffle(enabled: Boolean)
    fun onSetRepeat(repeatMode: Int)
    fun onSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long)
    fun onSetVolumeFraction(fraction: Float)
    fun onAdjustVolumeDelta(delta: Int)
}

/**
 * Media3 [SimpleBasePlayer] adapter projecting remote TV playback state into [MediaLibrarySession],
 * [PlaybackDeck], [PlaybackClock], lock screen, notification, widgets, and hardware media keys.
 *
 * All state mutations happen strictly on the main looper.
 */
@UnstableApi
internal class CodaConnectRemotePlayer(
    looper: Looper,
    private val sink: CodaConnectCommandSink,
    private val elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) : SimpleBasePlayer(looper) {

    private var snapshot: ConnectPlaybackSnapshot = ConnectPlaybackSnapshot()
    private var reconnecting: Boolean = false
    private var rating: Pair<String, Boolean>? = null
    private var pendingDiscontinuity: Pair<Int, Long>? = null
    private var cachedPlaylist: List<MediaItemData> = emptyList()
    private var cachedSlots: List<ConnectSlotWire>? = null
    private var cachedRating: Pair<String, Boolean>? = null

    fun currentSnapshot(): ConnectPlaybackSnapshot = snapshot

    fun applySnapshot(next: ConnectPlaybackSnapshot, isReconnecting: Boolean = reconnecting, discontinuityReason: Int? = null) {
        val oldPos = snapshot.interpolatedPositionMs(elapsedRealtimeMs())
        val jump = kotlin.math.abs(next.positionMs - oldPos)
        val sameSlot = next.currentSlotId == snapshot.currentSlotId
        snapshot = next
        reconnecting = isReconnecting
        if (discontinuityReason != null) {
            pendingDiscontinuity = discontinuityReason to next.positionMs.coerceAtLeast(0L)
        } else if (sameSlot && jump > POSITION_JUMP_THRESHOLD_MS) {
            pendingDiscontinuity = Player.DISCONTINUITY_REASON_SEEK to next.positionMs.coerceAtLeast(0L)
        }
        invalidateState()
    }

    fun setReconnecting(value: Boolean) {
        if (reconnecting == value) return
        val frozenPos = snapshot.interpolatedPositionMs(elapsedRealtimeMs())
        reconnecting = value
        if (value) {
            snapshot = snapshot.copy(
                positionMs = frozenPos,
                receivedElapsedRealtimeMs = elapsedRealtimeMs(),
            )
        }
        invalidateState()
    }

    fun publishRating(slotId: String, favorite: Boolean) {
        val next = slotId to favorite
        if (rating == next) return
        rating = next
        invalidateState()
    }

    fun clear() {
        snapshot = ConnectPlaybackSnapshot()
        reconnecting = false
        rating = null
        pendingDiscontinuity = null
        cachedSlots = null
        cachedPlaylist = emptyList()
        invalidateState()
    }

    private fun buildPlaylistData(slots: List<ConnectSlotWire>): List<MediaItemData> {
        if (slots === cachedSlots && rating == cachedRating) return cachedPlaylist
        val built = slots.mapIndexed { idx, slot ->
            val durationMs = slot.measuredDuration?.takeIf { it > 0L }
                ?: slot.track.duration.takeIf { it > 0L }
                ?: 0L
            val item = remoteMediaItem(slot, durationMs, rating?.takeIf { it.first == slot.id }?.second)
            MediaItemData.Builder(slot.id.ifBlank { "remote-$idx" })
                .setMediaItem(item)
                .setMediaMetadata(item.mediaMetadata)
                .setDurationUs(if (durationMs > 0L) durationMs * 1000L else C.TIME_UNSET)
                .setIsSeekable(durationMs > 0L)
                .build()
        }
        cachedSlots = slots
        cachedRating = rating
        cachedPlaylist = built
        return built
    }

    private fun remoteMediaItem(slot: ConnectSlotWire, durationMs: Long, favorite: Boolean?): MediaItem {
        val resourceId = "connect:${slot.id}"
        val queueSlot = slot.toQueueSlot()
        val metadata = slot.track.systemMetadata().apply {
            if (durationMs > 0L) setDurationMs(durationMs)
            if (favorite != null) setUserRating(HeartRating(favorite))
        }.setExtras(Bundle().apply {
            putBoolean(PREVIEW_KEY, false)
            putString(QUEUE_SLOT_KEY, slot.id)
            putString(RESOURCE_KEY, resourceId)
        }).build()
        return MediaItem.Builder()
            .setMediaId(slot.track.systemId())
            .setMediaMetadata(metadata)
            .setTag(queueSlot)
            .build()
    }

    override fun getState(): State {
        val activeSnapshot = snapshot
        val logicalSlots = activeSnapshot.playbackSlots
        val playlist = buildPlaylistData(logicalSlots)
        val hasTrack = playlist.isNotEmpty() && activeSnapshot.logicalCurrentIndex in playlist.indices
        val currentIdx = if (hasTrack) activeSnapshot.logicalCurrentIndex else C.INDEX_UNSET

        val effectiveState = when {
            !hasTrack -> Player.STATE_IDLE
            reconnecting || activeSnapshot.buffering -> Player.STATE_BUFFERING
            activeSnapshot.playbackState == Player.STATE_ENDED -> Player.STATE_ENDED
            else -> Player.STATE_READY
        }
        val playWhenReady = hasTrack && activeSnapshot.playing

        val positionSupplier = if (hasTrack && playWhenReady && !reconnecting && !activeSnapshot.buffering && effectiveState == Player.STATE_READY) {
            PositionSupplier { activeSnapshot.interpolatedPositionMs(elapsedRealtimeMs()) }
        } else {
            PositionSupplier.getConstant(if (hasTrack) activeSnapshot.positionMs.coerceAtLeast(0L) else 0L)
        }

        val volumeSteps = if (activeSnapshot.volumeFixed) 0 else REMOTE_VOLUME_MAX
        val deviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(volumeSteps)
            .build()
        val deviceVolume = if (activeSnapshot.volumeFixed) 0
        else (activeSnapshot.volume * REMOTE_VOLUME_MAX).roundToInt().coerceIn(0, REMOTE_VOLUME_MAX)

        val commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_AUDIO_ATTRIBUTES,
                Player.COMMAND_GET_DEVICE_VOLUME,
            )
            .addIf(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, !activeSnapshot.volumeFixed && !reconnecting)
            .addIf(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS, !activeSnapshot.volumeFixed && !reconnecting)
            .build()

        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(playlist)
            .setCurrentMediaItemIndex(currentIdx)
            .setPlaybackState(effectiveState)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .setIsLoading(hasTrack && (reconnecting || activeSnapshot.buffering))
            .setRepeatMode(activeSnapshot.repeatMode)
            .setShuffleModeEnabled(activeSnapshot.shuffled)
            .setContentPositionMs(positionSupplier)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setDeviceInfo(deviceInfo)
            .setDeviceVolume(deviceVolume)
            .setIsDeviceMuted(deviceVolume == 0)

        val disc = pendingDiscontinuity
        if (disc != null) {
            pendingDiscontinuity = null
            builder.setPositionDiscontinuity(disc.first, disc.second)
        }
        return builder.build()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val now = elapsedRealtimeMs()
        val livePos = snapshot.interpolatedPositionMs(now)
        snapshot = snapshot.copy(
            playing = playWhenReady,
            positionMs = livePos,
            receivedElapsedRealtimeMs = now,
        )
        invalidateState()
        sink.onPlayWhenReady(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleStop(): ListenableFuture<*> {
        val now = elapsedRealtimeMs()
        snapshot = snapshot.copy(
            playing = false,
            positionMs = snapshot.interpolatedPositionMs(now),
            receivedElapsedRealtimeMs = now,
        )
        invalidateState()
        sink.onStop()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val logical = snapshot.playbackSlots
        val currentIdx = snapshot.logicalCurrentIndex
        val resolvedPos = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                sink.onNext()
            }
            Player.COMMAND_SEEK_TO_PREVIOUS -> {
                if (mediaItemIndex == currentIdx && resolvedPos == 0L && snapshot.interpolatedPositionMs(elapsedRealtimeMs()) > 3_000L) {
                    applyOptimisticSeek(0L)
                    sink.onSeek(0L)
                } else {
                    sink.onPrevious()
                }
            }
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                sink.onPrevious()
            }
            Player.COMMAND_SEEK_TO_MEDIA_ITEM -> {
                if (mediaItemIndex != currentIdx && mediaItemIndex in logical.indices) {
                    sink.onSelectSlot(logical[mediaItemIndex].id)
                } else {
                    val clamped = clampPosition(resolvedPos)
                    applyOptimisticSeek(clamped)
                    sink.onSeek(clamped)
                }
            }
            else -> {
                val clamped = clampPosition(resolvedPos)
                applyOptimisticSeek(clamped)
                sink.onSeek(clamped)
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(
        mediaItems: List<MediaItem>,
        startIndex: Int,
        startPositionMs: Long,
    ): ListenableFuture<*> {
        // Do NOT wipe current remote track optimistically; wait for TV source verification
        // so incompatible local files or missing plugins never disturb ongoing TV playback.
        val resolvedPos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        sink.onSetMediaItems(mediaItems.toList(), startIndex, resolvedPos)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        if (snapshot.shuffled != shuffleModeEnabled) {
            snapshot = snapshot.copy(shuffled = shuffleModeEnabled)
            invalidateState()
        }
        sink.onSetShuffle(shuffleModeEnabled)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        if (snapshot.repeatMode != repeatMode) {
            snapshot = snapshot.copy(repeatMode = repeatMode)
            invalidateState()
        }
        sink.onSetRepeat(repeatMode)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        if (snapshot.volumeFixed) return Futures.immediateVoidFuture()
        val fraction = (deviceVolume.toFloat() / REMOTE_VOLUME_MAX.toFloat()).coerceIn(0f, 1f)
        snapshot = snapshot.copy(volume = fraction)
        invalidateState()
        sink.onSetVolumeFraction(fraction)
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        if (snapshot.volumeFixed) return Futures.immediateVoidFuture()
        sink.onAdjustVolumeDelta(+1)
        return Futures.immediateVoidFuture()
    }

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> {
        if (snapshot.volumeFixed) return Futures.immediateVoidFuture()
        sink.onAdjustVolumeDelta(-1)
        return Futures.immediateVoidFuture()
    }

    private fun clampPosition(positionMs: Long): Long {
        val duration = snapshot.effectiveDurationMs
        return if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
    }

    private fun applyOptimisticSeek(targetMs: Long) {
        val now = elapsedRealtimeMs()
        snapshot = snapshot.copy(
            positionMs = targetMs,
            receivedElapsedRealtimeMs = now,
        )
        pendingDiscontinuity = Player.DISCONTINUITY_REASON_SEEK to targetMs
        invalidateState()
    }

    companion object {
        private const val REMOTE_VOLUME_MAX = 100
        private const val POSITION_JUMP_THRESHOLD_MS = 1_500L
    }
}
