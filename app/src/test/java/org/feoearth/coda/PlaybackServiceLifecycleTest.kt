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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @Test fun changingAccountsCancelsOnlyTheSelectedPendingPlatform() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val connection = CompletableDeferred<MediaController?>()
        val requests = PlaybackRequests(scope, { connection.await() }, {}, { fail("retired active queue") },
            { fail("submitted an invalidated selection") })
        try {
            val owner = MusicProvider.of("test-a")
            requests.play(listOf(Track("test-a:1", "Waiting", "A")), 0, owner) { it.mediaItemFrom(0) }
            requests.invalidate(MusicProvider.of("test-b"))
            assertTrue(requests.pending)
            requests.invalidate(owner)
            assertFalse(requests.pending)
            assertTrue(connection.isActive)
            idleUntil { scope.coroutineContext.job.children.none() }
        } finally {
            scope.cancel()
            connection.cancel()
        }
    }

    @Test fun startingAnUncachedPlaylistSupersedesTheEncodingBeforeWaitingForRows() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val encodes = AtomicInteger()
        var retired = false
        var cancelledSelections = 0
        val binding = CompletableDeferred<MediaController?>()
        val requests = PlaybackRequests(scope, { binding.await() }, { cancelledSelections++ }, { retired = true },
            { fail("obsolete queue reached player") })
        try {
            val song = Track("fixture:id", "Song", "Artist")
            requests.play(List(512) { song }, 0) {
                encodes.incrementAndGet()
                entered.countDown()
                check(release.await(8, TimeUnit.SECONDS))
                it.mediaItemFrom(0)
            }
            idleUntil { entered.count == 0L }
            assertTrue(requests.pending)
            requests.beginSelection()
            assertFalse(requests.pending)
            assertEquals(2, cancelledSelections)
            release.countDown()
            idleUntil { scope.coroutineContext.job.children.none() }
            assertEquals(1, encodes.get())
            assertFalse(retired)
            assertTrue(binding.isActive)
        } finally {
            release.countDown()
            binding.cancel()
            scope.cancel()
        }
    }

    @Test fun latestTapWinsEvenWhenOldQueueEncodingFinishesLast() {
        val app = RuntimeEnvironment.getApplication()
        val lifecycle = Robolectric.buildService(PlaybackService::class.java).create()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val self = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                app.packageName, Process.myPid(), Process.myUid(), 1, 1, true, Bundle.EMPTY, true,
            )
            val session = requireNotNull(lifecycle.get().onGetSession(self))
            val future = MediaController.Builder(app, session.token).buildAsync()
            try {
                val controller = future.completed()
                val errors = mutableListOf<String?>()
                var selections = 0
                var retired = 0
                val requests = PlaybackRequests(scope, { controller }, { selections++ }, { retired++ }, { errors.add(it) })
                var selection: String? = null
                scope.launch(start = CoroutineStart.UNDISPATCHED) { selection = requests.localSelections.first() }
                val main = Looper.getMainLooper().thread
                val onMain = AtomicBoolean()
                val encoded = AtomicInteger()
                val song = Track("local:content://fixture/old", "Old", "A", localUri = "content://fixture/old")
                requests.play(List(512) { song }, 0) { track ->
                    if (Thread.currentThread() == main) onMain.set(true)
                    encoded.incrementAndGet()
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                    track.mediaItemFrom(42)
                }
                idleUntil { entered.count == 0L }
                assertTrue(requests.pending)
                assertEquals(1, selections)
                assertEquals(0, retired)
                val newer = song.copy(id = "local:content://fixture/new", title = "New", localUri = "content://fixture/new")
                val rows = mutableListOf(newer, newer)
                requests.play(rows, 1) { track ->
                    if (Thread.currentThread() == main) onMain.set(true)
                    track.mediaItemFrom(9, PlaybackIntent.Download, "offline")
                }
                rows.clear()
                idleUntil { !requests.pending && session.player.mediaItemCount == 2 }
                release.countDown()
                idleUntil { scope.coroutineContext.job.children.none() }
                assertEquals(2, selections)
                assertEquals(1, retired)
                assertEquals(1, encoded.get())
                assertFalse(onMain.get())
                assertEquals(listOf<String?>(null), errors)
                assertEquals(2, session.player.mediaItemCount)
                val slot = session.player.getMediaItemAt(1).toQueueSlot()
                assertEquals(slot.id, selection)
                assertEquals(newer.id, slot.track.id)
                assertEquals(9L, slot.source)
                assertEquals("offline", slot.offlineScope)
                assertNotEquals(slot.id, session.player.getMediaItemAt(0).queueSlotId())

                val nextSelection = scope.launch(start = CoroutineStart.UNDISPATCHED) { requests.localSelections.first() }
                requests.play(listOf(song), 0) { error("invalid test row") }
                idleUntil { !requests.pending }
                assertEquals(3, selections)
                assertEquals(1, retired)
                assertEquals("播放队列加载失败", errors.last())
                assertEquals(2, session.player.mediaItemCount)
                requests.play(listOf(song), 0, fromRemote = true) { it.mediaItemFrom(0) }
                idleUntil { !requests.pending && session.player.mediaItemCount == 1 }
                assertFalse(nextSelection.isCompleted)
                nextSelection.cancel()
            } finally {
                MediaController.releaseFuture(future)
            }
        } finally {
            release.countDown()
            scope.cancel()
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
