// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class ColdPlaybackSeekTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val main get() = shadowOf(Looper.getMainLooper())

    @Test fun coldSliderAndLyricSeeksPersistWithoutPreparingAndPlayUsesLastTarget() {
        val prefs = context.getSharedPreferences("cold-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val slots = List(2) { QueueSlot(QueueSlot.newId(), Track("same", "Song", "Artist")) }
        val arrangement = QueueArrangement(slots, listOf(1, 0), true).withMeasuredDuration(1, 180_000)
        val saved = QueueCheckpoint(arrangement, slots[1].id, 35_000, QueueRepeat.All)
        PlaybackQueueStore(prefs).apply { save(saved); awaitPendingWrites() }
        val store = PlaybackQueueStore(prefs)
        val checkpoint = store.load()
        assertEquals(saved, checkpoint)
        assertNull(checkpoint.arrangement.slots[0].measuredDuration)
        assertEquals(0L, checkpoint.arrangement.slots[1].track.duration)
        val player = ExoPlayer.Builder(context).build()
        val queue = PlaybackQueueController(player, store)
        val scope = MainScope()
        val clock = PlaybackClock(scope, { null }, MutableStateFlow(PlaybackDeck(player)))
        try {
            queue.applyPreparedRestore(PreparedPlaybackQueueRestore(checkpoint, checkpoint.arrangement.slots.map { it.toMediaItem() }))
            clock.setForeground(true)
            main.idle()
            assertEquals(PlaybackTransport.Paused, clock.transport)
            assertEquals(180_000L, clock.duration)
            assertEquals(35_000L, clock.position)
            assertTrue(clock.seek(sliderTime(.75f, clock.duration)))
            assertEquals(135_000L, clock.position)
            assertTrue(clock.seek(28_456))
            assertEquals(28_456L, clock.position)
            assertEquals(28.456, clock.lyrics.position(System.nanoTime()), 1e-6)
            main.idle()
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
            assertFalse(player.isLoading)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(28_456L, queue.resumeItems()?.startPositionMs)
            store.awaitPendingWrites()
            assertEquals(saved.copy(position = 28_456), PlaybackQueueStore(prefs).load())

            queue.sessionPlayer.play()
            assertTrue(player.playWhenReady)
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            assertEquals(28_456L, player.contentPosition)
            assertTrue(clock.seek(82_000))
            assertEquals(82_000L, player.contentPosition)
            assertTrue(player.playWhenReady)
            player.pause()
            assertTrue(clock.seek(12_000))
            assertFalse(player.playWhenReady)
            assertEquals(12_000L, queue.capture().position)
        } finally {
            clock.setForeground(false)
            scope.cancel()
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }

    @Test fun obsoleteGestureCannotSeekAnotherOccurrenceReplacementOrPromotedDeck() {
        val prefs = context.getSharedPreferences("promotion-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val store = PlaybackQueueStore(prefs)
        val first = ExoPlayer.Builder(context).build()
        val second = ExoPlayer.Builder(context).build()
        val queue = PlaybackQueueController(first, store)
        val scope = MainScope()
        val decks = MutableStateFlow<PlaybackDeck?>(PlaybackDeck(first))
        // A controller can still report the outgoing item after the audible swap.
        val clock = PlaybackClock(scope, { first }, decks)
        val slots = List(2) { QueueSlot(QueueSlot.newId(), Track("same", "Song", "Artist", duration = 160_000)) }
        val items = slots.map { it.toMediaItem() }
        try {
            queue.abandonRestore()
            first.setMediaItems(items, 0, 5_000)
            clock.setForeground(true)
            main.idle()
            val oldOccurrence = clock.epoch
            first.seekTo(1, 7_000)
            main.idle()
            assertFalse(clock.seek(55_000, oldOccurrence))
            assertEquals(7_000L, first.contentPosition)

            val oldResource = clock.epoch
            queue.replaceResource(1, slots.last().toMediaItem())
            first.seekTo(1, 9_000)
            main.idle()
            assertFalse(clock.seek(60_000, oldResource))
            assertEquals(9_000L, first.contentPosition)

            val beforePromotion = clock.epoch
            second.setMediaItems(items, 0, 16_000)
            queue.promote(second)
            decks.value = PlaybackDeck(second)
            assertFalse(clock.seek(99_000, beforePromotion))
            main.idle()
            assertFalse(clock.seek(99_000, beforePromotion))
            assertTrue(clock.seek(175_000))
            assertEquals(160_000L, second.contentPosition)
            assertEquals(9_000L, first.contentPosition)
            assertEquals(slots.first().id, queue.capture().currentId)
            assertEquals(Player.STATE_IDLE, second.playbackState)
        } finally {
            clock.setForeground(false)
            scope.cancel()
            queue.close()
            store.awaitPendingWrites()
            first.release()
            second.release()
        }
    }
}
