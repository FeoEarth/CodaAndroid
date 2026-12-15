// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class AccountPlaybackIntegrationTest {
    @Test fun disableInvalidatesOnlyTheServingResourceAndPreservesTheCheckpoint() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val player = ExoPlayer.Builder(context).build()
        val store = PlaybackQueueStore(context.getSharedPreferences("authority-${UUID.randomUUID()}", Context.MODE_PRIVATE))
        val queue = PlaybackQueueController(player, store)
        val sourceSwitch = PlaybackSourceSwitch(this, {})
        val tracks = listOf(Track("123", "Local", "Artist", localUri = "content://file/music"),
            Track("qq:one", "Song", "Artist"), Track("qq:one", "Song", "Artist"))
        val slots = tracks.map { QueueSlot(QueueSlot.newId(), it) }
        val checkpoint = QueueCheckpoint(QueueArrangement(slots, listOf(2, 0, 1), true), slots[1].id, 63_500L, QueueRepeat.All)
        try {
            queue.apply(checkpoint, startPlayback = false)
            val original = player.currentMediaItem!!.playbackResourceId()
            val local = player.getMediaItemAt(0).playbackResourceId()
            val next = player.getMediaItemAt(2).playbackResourceId()
            var invalidated = 0
            var selected = ResolvedPlayback(PlaybackOrigin(tracks[1], PlaybackAttempt.Custom, scriptId = "independent"),
                OfficialAudio(URI("https://example.org/music"), null))
            val coordinator = PlaybackAccountCoordinator(player, queue, sourceSwitch,
                { if (it == original) selected else null }, { invalidated++ })
            fun disable(provider: MusicProvider) {
                val affected = setOf(provider)
                coordinator.reconcile(affected, affected, affected, PlaybackSourceMode.Automatic)
            }
            disable(MusicProvider.QQ)
            assertEquals(original, player.currentMediaItem!!.playbackResourceId())
            assertNotEquals(next, player.getMediaItemAt(2).playbackResourceId())
            assertEquals(local, player.getMediaItemAt(0).playbackResourceId())
            assertEquals(0, invalidated)
            selected = selected.copy(origin = PlaybackOrigin(tracks[1].copy(id = "789")))
            disable(MusicProvider.Bodian)
            assertEquals(original, player.currentMediaItem!!.playbackResourceId())
            player.playWhenReady = true
            disable(MusicProvider.Netease)
            assertEquals(1, invalidated)
            assertNotEquals(original, player.currentMediaItem!!.playbackResourceId())
            assertFalse(player.playWhenReady)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertEquals(checkpoint, queue.capture())
            assertEquals(PlaybackTransport.Paused, PlaybackTransport.read(queue.sessionPlayer))
        } finally {
            sourceSwitch.close()
            queue.close()
            store.awaitPendingWrites()
            player.release()
        }
    }
}
