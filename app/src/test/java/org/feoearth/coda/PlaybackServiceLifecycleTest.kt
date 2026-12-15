// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import android.view.KeyEvent
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.PlaybackPendingIntentBuilder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackServiceLifecycleTest {
    @Test fun appQueueUsesRealServiceAndKeepsOfflineScopePrivate() {
        val app = RuntimeEnvironment.getApplication()
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val self = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName, Process.myPid(), Process.myUid(), 1, 1, true, Bundle.EMPTY, true,
            )
            val session = requireNotNull(lifecycle.get().onGetSession(self))
            val future = MediaController.Builder(app, session.token).buildAsync()
            try {
                val controller = future.completed()
                val track = Track("local:content://fixture/song", "曲目", "歌手", localUri = "content://fixture/song")
                controller.setMediaItems(listOf(track.mediaItemFrom(9), track.mediaItemFrom(7, PlaybackIntent.Download, "scope")), 1, 0)
                idleUntil { session.player.mediaItemCount == 2 && PlayerQueue.state.value.slots.size == 2 }
                val item = requireNotNull(session.player.currentMediaItem)
                assertEquals("scope", item.toQueueSlot().offlineScope)
                assertEquals(7L, item.toQueueSlot().source)
                assertEquals(PlaybackIntent.Download, item.toQueueSlot().intent)
                assertFalse(item.mediaId.contains("content://"))
                assertNull(item.mediaMetadata.extras!!.getString(OFFLINE_SCOPE_KEY))
                assertNull(item.mediaMetadata.extras!!.getString("coda.track"))
                assertNotEquals(session.player.getMediaItemAt(0).queueSlotId(), item.queueSlotId())
                assertFalse(session.player.playWhenReady)
            } finally {
                MediaController.releaseFuture(future)
            }
        } finally {
            lifecycle.destroy()
        }
    }

    @Test fun recreationRestoresWithoutStartingAudioAndRejectsUnattributedStarts() {
        val app = RuntimeEnvironment.getApplication()
        val library = Library(app)
        val track = Track("local:content://fixture/local", "保留曲目", "作者", duration = 90_000,
            localUri = "content://fixture/local")
        val slot = QueueSlot(QueueSlot.newId(), track)
        val checkpoint = QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 7300L, QueueRepeat.One)
        PlaybackQueueStore(library.preferences).apply {
            save(checkpoint)
            awaitPendingWrites()
        }
        val self = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName, Process.myPid(), Process.myUid(), 1, 1, true, Bundle.EMPTY, true,
        )
        val spoof = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
            app.packageName, 6000, 42001, 1, 1, false, Bundle.EMPTY, false,
        )
        repeat(2) {
            val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
            try {
                val service = lifecycle.get()
                assertNull(service.onGetSession(spoof))
                val session = requireNotNull(service.onGetSession(self))
                assertSame(session, service.onGetSession(self))
                idleUntil { session.player.currentMediaItem != null }
                assertEquals(slot.id, session.player.currentMediaItem?.queueSlotId())
                assertEquals(7300L, session.player.currentPosition)
                assertEquals(Player.REPEAT_MODE_ONE, session.player.repeatMode)
                assertFalse(session.player.playWhenReady)
                val bare = Intent(Intent.ACTION_MEDIA_BUTTON).setClass(app, PlaybackService::class.java)
                    .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
                service.onStartCommand(bare, 0, 1)
                service.onStartCommand(bare.setData(Uri.parse("androidx://media3.session/fake")), 0, 2)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(Player.STATE_IDLE, session.player.playbackState)
                assertFalse(session.player.playWhenReady)
                val real = PlaybackPendingIntentBuilder(app, Player.COMMAND_PLAY_PAUSE, PlaybackService::class.java)
                    .setSessionId(session.id).build()
                assertTrue(shadowOf(real).savedIntent.isSessionAction(session.id))
                assertEquals(PLAYER_LINK, shadowOf(requireNotNull(session.sessionActivity)).savedIntent.dataString)
            } finally {
                lifecycle.destroy()
            }
            assertTrue(PlayerQueue.state.value.slots.isEmpty())
        }
    }
}
