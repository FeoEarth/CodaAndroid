package org.feoearth.coda

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackQueueControllerRestoreTest {
    @Test
    fun restoredAutoCursorStaysColdUntilPlayAndStopReturnsToIdle() {
        val context = RuntimeEnvironment.getApplication()
        val player = ExoPlayer.Builder(context).build()
        val store = PlaybackQueueStore(context.getSharedPreferences("resume-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        val queue = PlaybackQueueController(player, store)
        val slot = QueueSlot(QueueSlot.newId(), Track("123", "Song", "Artist", duration = 200_000))
        val saved = QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 7200L, QueueRepeat.Off)
        try {
            queue.applyPreparedRestore(PreparedPlaybackQueueRestore(saved, listOf(slot.toMediaItem())))
            val session = queue.sessionPlayer
            assertEquals(Player.STATE_IDLE, session.playbackState)
            queue.carConnected = true
            assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(session))
            assertEquals(Player.STATE_READY, session.playbackState)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
            assertEquals(saved, queue.capture())
            queue.carConnected = false
            assertEquals(Player.STATE_IDLE, session.playbackState)
            queue.carConnected = true
            session.play()
            assertTrue(player.playWhenReady)
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            assertEquals(7200L, player.contentPosition)
            session.stop()
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_IDLE, session.playbackState)
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test
    fun sessionPauseDuringReplacementKeepsOccurrenceAndThenStopsLoading() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("session-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val player = ExoPlayer.Builder(context).build()
        val store = PlaybackQueueStore(prefs)
        val queue = PlaybackQueueController(player, store)
        val session = queue.sessionPlayer
        val slots = List(3) { QueueSlot(QueueSlot.newId(), Track("123", "same", "artist")) }
        try {
            queue.apply(QueueCheckpoint(QueueArrangement(slots, listOf(2, 1, 0), true), slots[1].id,
                17_500L, QueueRepeat.All), startPlayback = false)
            val old = player.currentMediaItem!!
            val replacement = old.toQueueSlot().toMediaItem()
            val id = replacement.playbackResourceId()
            var wanted: Boolean? = true
            queue.pendingIntent = { if (it == id) wanted else null }
            queue.changeIntent = { resource, play ->
                (resource == id && wanted != null).also { if (it) wanted = play }
            }
            player.stop()
            queue.replaceResource(1, replacement)
            player.seekTo(1, 17_500)
            queue.refreshTransport()
            assertEquals(PlaybackTransport.Buffering, PlaybackTransport.read(session))
            assertFalse(player.playWhenReady)
            session.pause()
            assertEquals(false, wanted)
            assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(session))
            session.play()
            assertEquals(true, wanted)
            assertFalse(player.playWhenReady)
            session.pause()
            wanted = null
            queue.refreshTransport()
            assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(session))
            assertEquals(17_500L, session.currentPosition)
            assertEquals(slots[1].id, session.currentMediaItem?.queueSlotId())
            assertEquals(slots, queue.capture().arrangement.slots)
            assertEquals(listOf(2, 1, 0), queue.capture().arrangement.permutation)
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test
    fun mediaControllerObservesIntentWhileTheDecoderIsPausedAndResamplesOnReconnect() {
        val context = RuntimeEnvironment.getApplication()
        val store = PlaybackQueueStore(context.getSharedPreferences("controls-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        val player = ExoPlayer.Builder(context).build()
        val queue = PlaybackQueueController(player, store)
        val session = MediaSession.Builder(context, queue.sessionPlayer).setId(UUID.randomUUID().toString()).build()
        val main = shadowOf(Looper.getMainLooper())
        fun dispatch() = main.idleFor(50, TimeUnit.MILLISECONDS)
        fun withController(block: (MediaController) -> Unit) {
            val request = MediaController.Builder(context, session.token).buildAsync()
            try {
                dispatch()
                val controller = request.get(2, TimeUnit.SECONDS)
                assertTrue(controller.isConnected)
                block(controller)
            } finally {
                MediaController.releaseFuture(request)
                dispatch()
            }
        }
        try {
            val slot = QueueSlot(QueueSlot.newId(), Track("123", "Song", "Artist"))
            queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 0L, QueueRepeat.Off),
                startPlayback = false)
            val resource = player.currentMediaItem!!.playbackResourceId()
            var intent: Boolean? = true
            queue.pendingIntent = { if (it == resource) intent else null }
            queue.changeIntent = { id, requested ->
                (id == resource && intent != null).also { if (it) intent = requested }
            }
            queue.refreshTransport()
            withController { controller ->
                assertEquals(PlaybackTransport.Buffering, PlaybackTransport.read(controller))
                controller.pause()
                dispatch()
                assertEquals(false, intent)
                assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(controller))
            }
            withController { controller ->
                assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(controller))
                controller.play()
                dispatch()
                assertEquals(true, intent)
                assertFalse(player.playWhenReady)
                assertEquals(PlaybackTransport.Buffering, PlaybackTransport.read(controller))
                intent = null
                queue.refreshTransport()
                dispatch()
                assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(controller))
            }
        } finally {
            session.release()
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test
    fun deckPromotionPreservesDuplicateSlotsAndMovesSessionControls() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("deck-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val left = ExoPlayer.Builder(context).build()
        val right = ExoPlayer.Builder(context).build()
        val store = PlaybackQueueStore(prefs)
        val queue = PlaybackQueueController(left, store)
        val items = List(3) { Track("same", "Song", "Artist").mediaItem() }
        try {
            queue.abandonRestore()
            left.setMediaItems(items, 0, 0L)
            right.setMediaItem(items[1], 7200L)
            right.addMediaItems(0, items.take(1))
            right.addMediaItems(items.drop(2))
            queue.promote(right)
            assertEquals(items.map { it.queueSlotId() }, PlayerQueue.state.value.slots.map { it.id })
            assertEquals(items[1].queueSlotId(), PlayerQueue.state.value.currentId)
            assertEquals(7200L, queue.sessionPlayer.currentPosition)
            queue.sessionPlayer.seekTo(2, 4500L)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(2, right.currentMediaItemIndex)
            assertEquals(0, left.currentMediaItemIndex)
            store.awaitPendingWrites()
            assertEquals(items[2].queueSlotId(), PlaybackQueueStore(prefs).load().currentId)
        } finally {
            queue.close()
            store.awaitPendingWrites()
            left.release()
            right.release()
        }
    }

    @Test
    fun newerSessionPlaylistWinsOverCheckpointPreparedInBackground() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("queue-restore-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val original = QueueSlot(QueueSlot.newId(), Track("saved-track", "Saved", "Artist"))
        val saved = QueueCheckpoint(
            QueueArrangement(listOf(original), listOf(0), shuffled = false), original.id, 8_000L, QueueRepeat.Off,
        )
        PlaybackQueueStore(preferences).apply {
            save(saved)
            awaitPendingWrites()
        }

        val player = ExoPlayer.Builder(context).setLooper(Looper.getMainLooper()).build()
        val store = PlaybackQueueStore(preferences)
        val queue = PlaybackQueueController(player, store)
        try {
            val prepared = withContext(Dispatchers.IO) { queue.prepareRestore() }
            val replacement = QueueSlot(QueueSlot.newId(), Track("new-track", "New", "Artist"))
            val incoming = QueueCheckpoint(
                QueueArrangement(listOf(replacement), listOf(0), shuffled = false), replacement.id, 0L, QueueRepeat.Off,
            )
            queue.apply(incoming, startPlayback = false)

            assertFalse(queue.applyPreparedRestore(prepared))
            assertEquals(replacement.id, player.currentMediaItem?.queueSlotId())
            store.awaitPendingWrites()
            assertEquals(incoming, PlaybackQueueStore(preferences).load())
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test
    fun repeatAndShuffleChangesDuringPreparationAreAppliedToRestoredQueue() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("queue-controls-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val slots = listOf("one", "two", "three").map { QueueSlot(QueueSlot.newId(), Track(it, it, "Artist")) }
        val saved = QueueCheckpoint(
            QueueArrangement(slots, slots.indices.toList(), shuffled = false), slots.first().id, 4_000L, QueueRepeat.Off,
        )
        PlaybackQueueStore(preferences).apply {
            save(saved)
            awaitPendingWrites()
        }

        val player = ExoPlayer.Builder(context).setLooper(Looper.getMainLooper()).build()
        val store = PlaybackQueueStore(preferences)
        val queue = PlaybackQueueController(player, store)
        try {
            val prepared = withContext(Dispatchers.IO) { queue.prepareRestore() }
            queue.sessionPlayer.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ONE
            queue.sessionPlayer.shuffleModeEnabled = true
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(queue.applyPreparedRestore(prepared))
            assertEquals(slots.size, player.mediaItemCount)
            assertEquals(slots.first().id, player.currentMediaItem?.queueSlotId())
            assertEquals(androidx.media3.common.Player.REPEAT_MODE_ONE, player.repeatMode)
            assertTrue(player.shuffleModeEnabled)

            store.awaitPendingWrites()
            val restored = PlaybackQueueStore(preferences).load()
            assertEquals(slots.map(QueueSlot::id).toSet(), restored.arrangement.slots.map(QueueSlot::id).toSet())
            assertTrue(restored.arrangement.shuffled)
            assertEquals(QueueRepeat.One, restored.repeat)
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test
    fun repeatAndShuffleChangesSurviveServiceCloseBeforeRestoreCompletes() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("queue-controls-close-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val slots = (0..3).map { index ->
            QueueSlot(QueueSlot.newId(), Track("saved-before-close-$index", "Saved $index", "Artist"))
        }
        PlaybackQueueStore(preferences).apply {
            save(QueueCheckpoint(QueueArrangement(slots, slots.indices.toList(), false), slots.first().id, 2_000L, QueueRepeat.Off))
            awaitPendingWrites()
        }

        val player = ExoPlayer.Builder(context).setLooper(Looper.getMainLooper()).build()
        val store = PlaybackQueueStore(preferences)
        val queue = PlaybackQueueController(player, store)
        try {
            queue.sessionPlayer.repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
            queue.sessionPlayer.shuffleModeEnabled = true
            shadowOf(Looper.getMainLooper()).idle()
            queue.close()
            store.awaitPendingWrites()

            val restored = withContext(Dispatchers.IO) {
                PlaybackQueueStore(preferences, restoreRandom = Random(0)).prepareRestore()
            }
            assertEquals(slots.first().id, restored.currentId)
            assertEquals(slots.map(QueueSlot::id), restored.arrangement.slots.map(QueueSlot::id))
            assertEquals(QueueRepeat.All, restored.repeat)
            assertTrue(restored.arrangement.shuffled)
            assertEquals(slots.indices.toSet(), restored.arrangement.permutation.toSet())
            assertTrue(restored.arrangement.permutation != slots.indices.toList())
        } finally {
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }
}
