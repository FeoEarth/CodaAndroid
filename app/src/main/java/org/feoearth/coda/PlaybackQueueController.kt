// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import com.google.common.util.concurrent.SettableFuture
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun QueueRepeat.playerMode() = when (this) {
    QueueRepeat.Off -> Player.REPEAT_MODE_OFF
    QueueRepeat.All -> Player.REPEAT_MODE_ALL
    QueueRepeat.One -> Player.REPEAT_MODE_ONE
}

internal object PlayerQueue {
    private val updates = MutableStateFlow(PlaybackQueue())
    val state = updates.asStateFlow()
    val listening = ListeningQueueContinuation()

    fun publish(slots: List<QueueSlot>, current: String?) {
        updates.value = updates.value.updated(slots, current)
    }
}

internal data class PreparedPlaybackQueueRestore(
    val checkpoint: QueueCheckpoint,
    val mediaItems: List<MediaItem>,
    val original: QueueCheckpoint = checkpoint,
)

/** Preserve measured durations and slot identity. Only build an ID index when
 * existing occurrences actually move, and copy the unchanged prefix at most once. */
@UnstableApi
internal fun Timeline.queueSlots(previous: List<QueueSlot>): List<QueueSlot> {
    val count = windowCount
    val window = Timeline.Window()
    var moved: Map<String, QueueSlot>? = null
    var result = if (count == previous.size) null else ArrayList<QueueSlot>(count)
    for (i in 0 until count) {
        val item = getWindow(i, window).mediaItem
        val id = item.queueSlotId()
        val atIndex = previous.getOrNull(i)
        val prior = when {
            atIndex?.id == id -> atIndex
            previous.isEmpty() || i >= previous.size && moved == null -> null
            else -> {
                if (moved == null) moved = previous.associateBy(QueueSlot::id)
                moved[id]
            }
        }
        val slot = if (prior == null || prior.track.localUri != null && prior.track != item.track())
            item.toQueueSlot() else prior
        if (result == null && slot !== atIndex) {
            result = ArrayList(count)
            for (prefix in 0 until i) result.add(previous[prefix])
        }
        result?.add(slot)
    }
    return result ?: previous
}

/** Owns playlist edits on ExoPlayer's application looper. The timeline is the source for every snapshot. */
@UnstableApi
internal class PlaybackQueueController(
    private var exoPlayer: ExoPlayer, private val store: PlaybackQueueStore,
    private val resolveTracks: (List<Track>) -> List<Track> = { it },
    private val onProgress: () -> Unit = {},
) : Player.Listener {
    private val handler = Handler(exoPlayer.applicationLooper)
    private val savePosition = object : Runnable {
        override fun run() {
            if (closed || !exoPlayer.isPlaying) return
            save()
            onProgress()
            handler.postDelayed(this, 15_000L)
        }
    }
    private var lastTimeline: Timeline? = null
    private var publishedArrangement: QueueArrangement? = null
    private var arrangement = QueueArrangement(emptyList(), emptyList(), shuffled = false)
    private var closed = false
    private var restorePending = true
    // Progress ticks do not invalidate a remote read. A user seek, even back to
    // the same slot, or a deck/playlist change must defeat an in-flight resume.
    var handoffRevision = 0L
        private set
    private var restoreSuperseded = false
    private var resumable = false
    var carConnected = false
        set(value) {
            if (field == value) return
            field = value
            refreshTransport()
        }
    /** Disabled while Coda Connect routes playback to a remote TV so local events never overwrite PlayerQueue. */
    var publishingEnabled = true
    private var restorePlayRequested = false
    private var restoreRepeatOverride: Int? = null
    private var restoreShuffleOverride: Boolean? = null

    init {
        check(Looper.myLooper() == exoPlayer.applicationLooper) { "Queue controller must be created on the player application looper" }
        exoPlayer.addListener(this)
    }

    // Called only at the audible swap. The new timeline already has identical slots.
    fun promote(deck: ExoPlayer) {
        handoffRevision++
        resumable = false
        exoPlayer.removeListener(this)
        exoPlayer = deck
        lastTimeline = null
        exoPlayer.addListener(this)
        sessionPlayer = QueuePlayer()
        if (deck.playbackState == Player.STATE_READY) rememberDuration()
        publish()
        save()
        schedulePositionSaveIfPlaying()
    }

    // While a replacement is verified the physical player must stay paused.
    // System controls and the app both see the same logical intent and may change it.
    var pendingIntent: (String?) -> Boolean? = { null }
    var changeIntent: (String?, Boolean) -> Boolean = { _, _ -> false }
    var transportAction: ((Boolean) -> Unit)? = null
    val selection = SessionSelection()
    private var ignoringResume = false
    var sessionPlayer: Player = QueuePlayer()
        private set

    fun refreshTransport() {
        if (closed) return
        // A validated replacement may have delivered READY while its intent was pending.
        if (!restorePending && exoPlayer.playbackState == Player.STATE_READY && rememberDuration()) {
            publish()
            save()
        }
        (sessionPlayer as QueuePlayer).syncRestoredTimeline()
        PlaybackDeck.transportChanged(exoPlayer)
    }

    fun resumeItems(): MediaItemsWithStartPosition? {
        if (closed || exoPlayer.mediaItemCount == 0) return null
        val items = List(exoPlayer.mediaItemCount) { exoPlayer.getMediaItemAt(it) }
        return MediaItemsWithStartPosition(items, exoPlayer.currentMediaItemIndex, capture().position)
    }

    /** Media3 consumes the completed future inline on the application looper. */
    fun completeResumption(result: SettableFuture<MediaItemsWithStartPosition>, current: Boolean) {
        val items = if (current) resumeItems() else null
        ignoringResume = items == null
        try {
            result.set(items ?: MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET))
        } finally {
            ignoringResume = false
        }
    }


    fun publishRating(slot: String, favorite: Boolean) {
        (sessionPlayer as QueuePlayer).rate(slot, favorite)
    }

    fun displayBluetoothLyric(overlay: BluetoothLyricOverlay?) {
        if (!closed) (sessionPlayer as QueuePlayer).display(overlay)
    }

    private inner class QueuePlayer : ForwardingSimpleBasePlayer(exoPlayer) {
        private var projection: SessionQueueTimeline? = null
        private var rating: Pair<String, Boolean>? = null
        private var bluetoothLyric: BluetoothLyricOverlay? = null

        fun display(overlay: BluetoothLyricOverlay?) {
            if (bluetoothLyric == overlay) return
            bluetoothLyric = overlay
            invalidateState()
        }

        fun syncRestoredTimeline() = invalidateState()

        fun rate(slot: String, favorite: Boolean) {
            if (rating == (slot to favorite)) return
            rating = slot to favorite
            invalidateState()
        }

        override fun getState(): State {
            val physical = super.getState()
            val state = pendingIntent(exoPlayer.currentMediaItem?.playbackResourceId())?.let { requested ->
                physical.buildUpon().setPlayerError(null).setPlaybackState(Player.STATE_BUFFERING)
                    .setPlayWhenReady(requested, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()
            } ?: physical
            if (state.timeline.isEmpty) return state
            val view = projection?.takeIf { it.source === state.timeline && it.shuffled == state.shuffleModeEnabled }
                ?: SessionQueueTimeline(state.timeline, state.shuffleModeEnabled).also { projection = it }
            val index = view.logical(state.currentMediaItemIndex)
            val item = if (index in 0 until view.windowCount) view.getWindow(index, Timeline.Window()).mediaItem else null
            val original = item?.mediaMetadata ?: state.currentMetadata
            val metadata = original.buildUpon().apply {
                // Keep the timeline, IDs, title used for history and cached MediaItems intact.
                bluetoothLyric?.takeIf { it.resource == item?.playbackResourceId() }?.applyTo(this, original)
                rating?.takeIf { it.first == item?.queueSlotId() }?.let { setUserRating(HeartRating(it.second)) }
                if (state.playbackState == Player.STATE_IDLE && !carConnected) setArtworkUri(null)
            }.build()
            // LegacyConversions maps IDLE to STATE_NONE, even with a valid restored item.
            // Present that cursor as paused for Auto. The deck stays cold until an explicit play.
            val paused = carConnected && resumable && state.playbackState == Player.STATE_IDLE &&
                item != null && !state.playWhenReady && state.playerError == null
            return state.buildUpon().setPlaylist(view, state.currentTracks, metadata)
                .setCurrentMediaItemIndex(index)
                .apply { if (paused) setPlaybackState(Player.STATE_READY) }.build()
        }

        override fun handlePrepare() =
            if (ignoringResume || selection.intercept()) Futures.immediateVoidFuture() else super.handlePrepare()

        override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
            if (ignoringResume || selection.intercept(playWhenReady)) return Futures.immediateVoidFuture()
            transportAction?.invoke(playWhenReady)
            if (CodaLogger.enabled()) CodaLogger.event(LogModule.MEDIA, if (playWhenReady) "queue.play" else "queue.pause",
                trace = PlaybackTimeline.traceFor(exoPlayer.currentMediaItem?.playbackResourceId()))
            if (changeIntent(exoPlayer.currentMediaItem?.playbackResourceId(), playWhenReady)) {
                refreshTransport()
                return Futures.immediateVoidFuture()
            }
            if (playWhenReady && resumable && exoPlayer.playbackState == Player.STATE_IDLE &&
                exoPlayer.currentMediaItem != null && exoPlayer.playerError == null) exoPlayer.prepare()
            return super.handleSetPlayWhenReady(playWhenReady)
        }

        override fun handleStop(): ListenableFuture<*> {
            transportAction?.invoke(false)
            resumable = false
            changeIntent(exoPlayer.currentMediaItem?.playbackResourceId(), false)
            exoPlayer.pause()
            return super.handleStop()
        }

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) =
            if (ignoringResume || selection.intercept()) Futures.immediateVoidFuture() else super.handleSeek(projection?.physical(mediaItemIndex) ?: mediaItemIndex, positionMs, seekCommand)

        override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
            if (ignoringResume) return Futures.immediateVoidFuture()
            val selection = mediaItems.singleOrNull()?.localConfiguration?.tag as? ExistingQueueSelection
            if (selection != null) {
                val index = indexOf(selection.slot)
                if (index >= 0 && (!selection.resume || index != exoPlayer.currentMediaItemIndex)) {
                    exoPlayer.seekToDefaultPosition(index)
                }
                if (index >= 0) logCommit()
                return Futures.immediateVoidFuture()
            }
            // A resumption response echoes the already applied timeline. Preserve its exact
            // shuffle permutation, duplicate slots, resources and cursor.
            if (mediaItems.isNotEmpty() && mediaItems.size == exoPlayer.mediaItemCount &&
                startIndex == exoPlayer.currentMediaItemIndex &&
                mediaItems[startIndex] === exoPlayer.currentMediaItem &&
                mediaItems.indices.all { mediaItems[it] === exoPlayer.getMediaItemAt(it) }) {
                logCommit()
                return Futures.immediateVoidFuture()
            }
            markRestoreSuperseded()
            if (mediaItems.firstOrNull()?.radioState() != null) {
                exoPlayer.shuffleModeEnabled = false
                exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
            }
            val shuffled = exoPlayer.shuffleModeEnabled
            val first = startIndex.takeIf { it in mediaItems.indices }
            val order = if (shuffled) shuffledPlaybackOrder(mediaItems.size, first ?: C.INDEX_UNSET)
                else mediaItems.indices.toList()
            setPlaylist(mediaItems, first, startPositionMs, order)
            logCommit()
            return Futures.immediateVoidFuture()
        }

        private fun logCommit() {
            if (CodaLogger.enabled()) CodaLogger.event(LogModule.MEDIA, "queue.commit", value = exoPlayer.mediaItemCount.toLong(),
                trace = PlaybackTimeline.traceFor(exoPlayer.currentMediaItem?.playbackResourceId()))
        }

        override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
            if (exoPlayer.shuffleModeEnabled != shuffleModeEnabled) {
                if (restorePending) {
                    restoreShuffleOverride = shuffleModeEnabled
                    persistRestoreControls()
                }
                if (shuffleModeEnabled) {
                    exoPlayer.setShuffleOrder(PlaybackShuffleOrder(
                        shuffledPlaybackOrder(exoPlayer.mediaItemCount, exoPlayer.currentMediaItemIndex),
                    ))
                }
                exoPlayer.shuffleModeEnabled = shuffleModeEnabled
            }
            return Futures.immediateVoidFuture()
        }

        override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
            if (exoPlayer.repeatMode != repeatMode) {
                if (restorePending) {
                    restoreRepeatOverride = repeatMode
                    persistRestoreControls()
                }
                exoPlayer.repeatMode = repeatMode
            }
            return Futures.immediateVoidFuture()
        }

    }

    /** Parses preferences and builds immutable MediaItems away from ExoPlayer's application looper. */
    fun prepareRestore(filter: (QueueCheckpoint) -> QueueCheckpoint = { it }): PreparedPlaybackQueueRestore {
        check(Looper.myLooper() != exoPlayer.applicationLooper) { "Queue checkpoint preparation must run off the player application looper" }
        val original = store.prepareRestore()
        val saved = filter(original)
        val slots = saved.arrangement.slots
        val tracks = resolveTracks(slots.map { it.track })
        val checkpoint = saved.copy(arrangement = saved.arrangement.copy(
            slots = slots.mapIndexed { i, slot ->
                if (tracks[i] == slot.track) slot else slot.copy(track = tracks[i], measuredDuration = null)
            }))
        return PreparedPlaybackQueueRestore(checkpoint, checkpoint.arrangement.slots.map(QueueSlot::toMediaItem), original)
    }

    /** Applies a prepared checkpoint only if no newer queue command arrived while it was loading. */
    fun applyPreparedRestore(prepared: PreparedPlaybackQueueRestore): Boolean {
        check(Looper.myLooper() == exoPlayer.applicationLooper) { "Queue restore must be applied on the player application looper" }
        check(restorePending) { "Queue restore has already completed" }
        val saved = prepared.checkpoint
        val shuffle = restoreShuffleOverride ?: saved.arrangement.shuffled
        val currentIndex = saved.arrangement.slots.indexOfFirst { it.id == saved.currentId }
        val permutation = when {
            restoreShuffleOverride == null -> saved.arrangement.permutation
            shuffle && !saved.arrangement.shuffled -> shuffledPlaybackOrder(saved.arrangement.slots.size, currentIndex)
            else -> saved.arrangement.permutation
        }
        val checkpoint = saved.copy(
            arrangement = saved.arrangement.copy(shuffled = shuffle, permutation = permutation),
            repeat = restoreRepeatOverride?.let { mode ->
                when (mode) {
                    Player.REPEAT_MODE_ALL -> QueueRepeat.All
                    Player.REPEAT_MODE_ONE -> QueueRepeat.One
                    else -> QueueRepeat.Off
                }
            } ?: saved.repeat,
        )
        val superseded = restoreSuperseded
        val shouldStart = !superseded && restorePlayRequested && exoPlayer.playWhenReady &&
            checkpoint.arrangement.slots.isNotEmpty()
        restorePending = false
        if (!superseded) {
            store.acceptPreparedRestore(prepared.original)
            applyCheckpoint(checkpoint, startPlayback = false, preparedItems = prepared.mediaItems)
            resumable = !shouldStart && exoPlayer.currentMediaItem != null
            if (shouldStart) {
                exoPlayer.prepare()
                exoPlayer.play()
            }
        }
        schedulePositionSaveIfPlaying()
        publish()
        // The forwarding player normally invalidates at the end of ExoPlayer's event batch.
        // Resume callbacks waiting on this job may run inline before that batch is delivered.
        (sessionPlayer as QueuePlayer).syncRestoredTimeline()
        save()
        return !superseded
    }

    /** Leaves an unreadable checkpoint untouched while allowing subsequent player changes to persist. */
    fun abandonRestore() {
        check(Looper.myLooper() == exoPlayer.applicationLooper) { "Queue restore must be completed on the player application looper" }
        if (!restorePending) return
        restorePending = false
        persistRestoreControls()
        if (restoreSuperseded) {
            schedulePositionSaveIfPlaying()
            publish()
            save()
        }
    }

    fun apply(checkpoint: QueueCheckpoint, startPlayback: Boolean, preparedItems: List<MediaItem>? = null) {
        markRestoreSuperseded()
        applyCheckpoint(checkpoint, startPlayback, preparedItems)
    }

    private fun applyCheckpoint(
        checkpoint: QueueCheckpoint,
        startPlayback: Boolean,
        preparedItems: List<MediaItem>? = null,
    ) {
        val state = checkpoint.arrangement
        val items = preparedItems ?: state.slots.map(QueueSlot::toMediaItem)
        val index = state.slots.indexOfFirst { it.id == checkpoint.currentId }.takeIf { it >= 0 }
        setPlaylist(items, index, checkpoint.position, state.permutation)
        exoPlayer.repeatMode = checkpoint.repeat.playerMode()
        exoPlayer.shuffleModeEnabled = state.shuffled
        if (startPlayback) {
            transportAction?.invoke(true)
            exoPlayer.prepare()
            exoPlayer.play()
        }
    }

    private fun setPlaylist(items: List<MediaItem>, index: Int?, position: Long, order: List<Int>) {
        resumable = false
        markRestoreSuperseded()
        val current = exoPlayer.currentTimeline.playbackOrder(true)
        arrangement = QueueArrangement(emptyList(), emptyList(), shuffled = false)
        lastTimeline = null
        exoPlayer.setShuffleOrder(PlaybackShuffleOrder(current, nextPlaylist = order))
        if (index == null) exoPlayer.setMediaItems(items)
        else exoPlayer.setMediaItems(items, index, position)
    }

    fun insert(track: Track, intent: PlaybackIntent, next: Boolean, offlineScope: String? = null) {
        markRestoreSuperseded()
        val wasEmpty = exoPlayer.mediaItemCount == 0
        val currentIndex = exoPlayer.currentMediaItemIndex
        val item = QueueSlot(QueueSlot.newId(), track, intent = intent, offlineScope = offlineScope).toMediaItem()
        if (next && !wasEmpty) {
            if (exoPlayer.shuffleModeEnabled) {
                val order = exoPlayer.currentTimeline.playbackOrder(true)
                exoPlayer.setShuffleOrder(PlaybackShuffleOrder(order, insertionRank = order.indexOf(currentIndex) + 1))
            }
            exoPlayer.addMediaItem(currentIndex + 1, item)
        } else {
            exoPlayer.addMediaItem(item)
        }
        if (wasEmpty) {
            exoPlayer.prepare()
            exoPlayer.play()
        }
    }

    fun extend(continuationId: String, tracks: List<Track>, radio: RadioState? = null): Boolean {
        val current = contents()
        if (current.slots.none { it.id == continuationId }) return false
        val queued = current.slots.mapTo(hashSetOf()) { it.track.id }
        val fresh = tracks.filter { queued.add(it.id) }.map {
            QueueSlot(QueueSlot.newId(), it, radio = radio).toMediaItem()
        }
        if (fresh.isEmpty()) return false
        markRestoreSuperseded()
        val ended = exoPlayer.playbackState == Player.STATE_ENDED
        val tail = exoPlayer.mediaItemCount
        exoPlayer.addMediaItems(fresh)
        if (ended) {
            exoPlayer.seekToDefaultPosition(tail)
            exoPlayer.prepare()
        }
        return true
    }

    fun move(move: QueueMove): Boolean {
        val state = publish()
        val (from, to) = state.indicesFor(move) ?: return false
        markRestoreSuperseded()
        if (exoPlayer.shuffleModeEnabled) {
            val order = contents().permutation
            exoPlayer.setShuffleOrder(PlaybackShuffleOrder(order.moving(from, to)))
        } else exoPlayer.moveMediaItem(from, to)
        return true
    }

    fun seek(id: String): Boolean {
        val index = indexOf(id)
        if (index < 0) return false
        markRestoreSuperseded()
        transportAction?.invoke(true)
        exoPlayer.seekToDefaultPosition(index)
        if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
        exoPlayer.play()
        return true
    }

    /** Removes queued items from [provider] and leaves the current item playing. */
    fun dropProvider(provider: MusicProvider): Boolean {
        val current = exoPlayer.currentMediaItemIndex
        val doomed = contents().slots.mapIndexedNotNull { index, slot ->
            if (index != current && slot.track.playbackProvider == provider) index else null
        }.sortedDescending()
        if (doomed.isEmpty()) return false
        markRestoreSuperseded()
        doomed.forEach(exoPlayer::removeMediaItem)
        return true
    }

    fun remove(id: String): Boolean {
        val index = indexOf(id)
        if (index < 0) return false
        markRestoreSuperseded()
        val removingCurrent = index == exoPlayer.currentMediaItemIndex
        val successor = if (removingCurrent) exoPlayer.nextMediaItemIndex else C.INDEX_UNSET
        val nextSlot = if (successor != C.INDEX_UNSET && successor != index) exoPlayer.getMediaItemAt(successor).queueSlotId() else null
        exoPlayer.removeMediaItem(index)
        if (nextSlot != null) {
            // ExoPlayer can end based on the physical tail or choose a different fallback
            // under Repeat One. Follow the same successor as the system Next command.
            if (exoPlayer.playbackState == Player.STATE_ENDED || exoPlayer.currentMediaItem?.queueSlotId() != nextSlot) {
                exoPlayer.seekToDefaultPosition(indexOf(nextSlot))
            }
        } else if (removingCurrent && exoPlayer.mediaItemCount > 0 && exoPlayer.playbackState != Player.STATE_ENDED) {
            // The logical tail can precede other physical slots. Do not autoplay an earlier item.
            exoPlayer.pause()
        }
        return true
    }

    /** Removes all items after the current slot in logical playback order without interrupting current playback. */
    fun clearUpcoming(): Boolean {
        val snapshot = snapshot()
        val currentIndex = snapshot.currentIndex
        if (currentIndex < 0 || currentIndex >= snapshot.slots.lastIndex) return false
        val upcomingIds = snapshot.slots.drop(currentIndex + 1).mapTo(HashSet()) { it.id }
        val doomed = (0 until exoPlayer.mediaItemCount).mapNotNull { physicalIndex ->
            val slotId = exoPlayer.getMediaItemAt(physicalIndex).queueSlotId()
            if (slotId != null && slotId in upcomingIds) physicalIndex else null
        }.sortedDescending()
        if (doomed.isEmpty()) return false
        markRestoreSuperseded()
        if (!exoPlayer.shuffleModeEnabled && doomed.size == doomed.first() - doomed.last() + 1) {
            exoPlayer.removeMediaItems(doomed.last(), doomed.first() + 1)
        } else {
            doomed.forEach(exoPlayer::removeMediaItem)
        }
        return true
    }

    fun indexOf(id: String?) = contents().slots.indexOfFirst { it.id == id }

    fun replaceResource(index: Int, item: MediaItem) {
        check(item.queueSlotId() == exoPlayer.getMediaItemAt(index).queueSlotId())
        markRestoreSuperseded()
        val order = exoPlayer.currentTimeline.playbackOrder(true)
        // ExoPlayer's fallback replacement inserts the new source before removing the old
        // one. Keep the new source immediately after the old slot so ExoPlayer can follow it
        // when the current source is removed, including when the physical last slot is replaced.
        exoPlayer.setShuffleOrder(PlaybackShuffleOrder(order, insertionRank = order.indexOf(index) + 1))
        // A decoder may have learned the duration after the original MediaItem was built.
        // Carry it through a same-occurrence source switch while its timeline is still cold.
        val slot = contents().slots[index]
        val measured = slot.measuredDuration
        val replacement = if (measured != null && slot.track == item.track() &&
            item.mediaMetadata.extras?.getBoolean(PREVIEW_KEY) != true && item.mediaMetadata.durationMs != measured) {
            item.buildUpon().setTag(slot)
                .setMediaMetadata(item.mediaMetadata.buildUpon().setDurationMs(measured).build()).build()
        } else item
        exoPlayer.replaceMediaItem(index, replacement)
    }

    /** Recheck each slot after asynchronous lookup. A concurrent reorder, removal or queue
     * replacement must not retarget an edit. Metadata-only changes keep the active data source. */
    fun refreshLocal(slots: List<QueueSlot>, tracks: List<Track>) {
        if (closed || restorePending) return
        val current = contents().slots
        var positions: HashMap<String, Int>? = null
        for ((i, slot) in slots.withIndex()) {
            val next = tracks[i]
            if (slot.track == next) continue
            // Scans commonly leave the entire library unchanged. Only mixed
            // or reordered queues with an actual edit need a position table.
            val index = if (current.getOrNull(i)?.id == slot.id) i else {
                if (positions == null) {
                    positions = HashMap(current.size)
                    for (j in current.indices) positions[current[j].id] = j
                }
                positions[slot.id] ?: continue
            }
            val previous = exoPlayer.getMediaItemAt(index)
            if (previous.queueSlotId() != slot.id || previous.track() != slot.track) continue
            val item = slot.copy(track = next, measuredDuration = null).toMediaItem()
            if (previous.localConfiguration?.uri == item.localConfiguration?.uri &&
                previous.clippingConfiguration == item.clippingConfiguration) {
                val extras = android.os.Bundle(item.mediaMetadata.extras)
                extras.putString(RESOURCE_KEY, previous.playbackResourceId())
                val metadata = item.mediaMetadata.buildUpon().setExtras(extras).build()
                exoPlayer.replaceMediaItem(index, previous.buildUpon().setTag(item.localSlot()).setMediaMetadata(metadata).build())
            } else {
                val position = exoPlayer.contentPosition.takeIf { exoPlayer.currentMediaItemIndex == index }
                replaceResource(index, item)
                if (position != null) exoPlayer.seekTo(index, position.coerceAtMost(next.duration.takeIf { it > 0 } ?: position))
            }
        }
    }

    fun capture() = QueueCheckpoint(
        contents(), exoPlayer.currentMediaItem?.queueSlotId(),
        if (exoPlayer.currentMediaItem?.mediaMetadata?.extras?.getBoolean(PREVIEW_KEY) == true) 0L
        else exoPlayer.contentPosition.coerceAtLeast(0L),
        when (exoPlayer.repeatMode) {
            Player.REPEAT_MODE_ALL -> QueueRepeat.All
            Player.REPEAT_MODE_ONE -> QueueRepeat.One
            else -> QueueRepeat.Off
        },
    )

    private fun contents(): QueueArrangement {
        val timeline = exoPlayer.currentTimeline
        val shuffled = exoPlayer.shuffleModeEnabled
        if (lastTimeline !== timeline) {
            // A source becoming ready produces a new timeline even if no song moved.
            val slots = timeline.queueSlots(arrangement.slots)
            val order = timeline.playbackOrder(true, arrangement.permutation)
            if (slots !== arrangement.slots || order !== arrangement.permutation || shuffled != arrangement.shuffled) {
                arrangement = QueueArrangement(slots, order, shuffled)
            }
            lastTimeline = timeline
        } else if (arrangement.shuffled != shuffled) arrangement = arrangement.copy(shuffled = shuffled)
        return arrangement
    }

    /** Commands can arrive before ExoPlayer has dispatched the previous seek's onEvents. */
    fun snapshot(): PlaybackQueue {
        val published = PlayerQueue.state.value
        if (!publishingEnabled) return published
        return if (publishedArrangement === contents() &&
            published.currentId == exoPlayer.currentMediaItem?.queueSlotId() &&
            published.slots.size == exoPlayer.mediaItemCount) published else publish()
    }

    fun publish(): PlaybackQueue {
        if (!publishingEnabled) return PlayerQueue.state.value
        val state = contents()
        publishedArrangement = state
        PlayerQueue.publish(state.playbackSlots, exoPlayer.currentMediaItem?.queueSlotId())
        return PlayerQueue.state.value
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (closed || player !== exoPlayer) return
        if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)) {
            handoffRevision++
        }
        if (player.playbackState != Player.STATE_IDLE || player.playerError != null || player.mediaItemCount == 0) {
            resumable = false
        }

        if (restorePending) {
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY)) {
                markRestoreSuperseded()
            }
            var controlsChanged = false
            if (events.contains(Player.EVENT_REPEAT_MODE_CHANGED) && restoreRepeatOverride != player.repeatMode) {
                restoreRepeatOverride = player.repeatMode
                controlsChanged = true
            }
            if (events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED) && restoreShuffleOverride != player.shuffleModeEnabled) {
                restoreShuffleOverride = player.shuffleModeEnabled
                controlsChanged = true
            }
            if (controlsChanged) persistRestoreControls()
            if (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && player.playWhenReady) {
                restorePlayRequested = true
            }
            return
        }
        val orderChanged = events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
        val durationChanged = player.playbackState == Player.STATE_READY &&
            events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION) &&
            rememberDuration()
        if (orderChanged || durationChanged || events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) publish()
        if (orderChanged || durationChanged || events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED)) save()
        if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
            handler.removeCallbacks(savePosition)
            if (player.isPlaying) handler.postDelayed(savePosition, 15_000L)
        }
    }

    private fun rememberDuration(): Boolean {
        val item = exoPlayer.currentMediaItem ?: return false
        if (item.mediaMetadata.extras?.getBoolean(PREVIEW_KEY) == true ||
            pendingIntent(item.playbackResourceId()) != null) return false
        val before = contents()
        arrangement = before.withMeasuredDuration(exoPlayer.currentMediaItemIndex, exoPlayer.duration)
        return arrangement !== before
    }

    private fun save() {
        if (!closed && publishingEnabled) store.save(capture())
    }

    private fun schedulePositionSaveIfPlaying() {
        handler.removeCallbacks(savePosition)
        if (exoPlayer.isPlaying) handler.postDelayed(savePosition, 15_000L)
    }

    private fun markRestoreSuperseded() {
        handoffRevision++
        if (restorePending) restoreSuperseded = true
    }

    private fun persistRestoreControls() {
        store.saveRestoreControls(
            repeat = restoreRepeatOverride?.let { mode ->
                when (mode) {
                    Player.REPEAT_MODE_ALL -> QueueRepeat.All
                    Player.REPEAT_MODE_ONE -> QueueRepeat.One
                    else -> QueueRepeat.Off
                }
            },
            shuffled = restoreShuffleOverride,
        )
    }

    fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacks(savePosition)
        exoPlayer.removeListener(this)
        if (restorePending) persistRestoreControls()
        if (!restorePending || restoreSuperseded) store.saveFinal(capture())
        PlayerQueue.publish(emptyList(), null)
    }
}
