// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.provider.Settings
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.Process
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

internal fun idleUntil(ready: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
    while (!ready() && System.nanoTime() < deadline) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(5)
    }
    assertTrue("等待主线程回调超时", ready())
}

internal fun <T> ListenableFuture<T>.completed(): T {
    idleUntil { isDone }
    return get()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class SystemMediaIntegrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val loaded = CompletableDeferred<Unit>()
    private lateinit var player: ExoPlayer
    private lateinit var store: PlaybackQueueStore
    private lateinit var queue: PlaybackQueueController
    private lateinit var library: Library
    private lateinit var session: MediaLibrarySession
    private lateinit var callback: SystemMediaCallback
    private val track = Track("local:content://music/secret", "星光", "乐队", duration = 120_000,
        localUri = "content://music/secret", providerToken = "private")
    private val slots = listOf(track, Track("23", "明天", "乐队"), track)
        .map { QueueSlot(QueueSlot.newId(), it, offlineScope = "private-account") }
    private val saved = QueueCheckpoint(QueueArrangement(slots, listOf(1, 2, 0), true), slots[2].id, 23_456, QueueRepeat.All)
    private fun info(uid: Int = Process.SYSTEM_UID, pkg: String = "android", trusted: Boolean = true) =
        MediaSession.ControllerInfo.createTestOnlyControllerInfo(pkg, 2, uid, 1, 1, trusted, Bundle.EMPTY, true)

    @Before fun start() {
        library = Library(context)
        library.preferences.edit().putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true)
            .putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION).commit()
        library.update(Library.LOCAL, listOf(track))
        library.update(Library.FAVORITES, emptyList())
        player = ExoPlayer.Builder(context).build()
        store = PlaybackQueueStore(context.getSharedPreferences(UUID.randomUUID().toString(), Context.MODE_PRIVATE))
        store.save(saved)
        store.awaitPendingWrites()
        queue = PlaybackQueueController(player, store)
        callback = SystemMediaCallback(context, scope, library, queue, { loaded.await() }, { loaded.await() })
        session = MediaLibrarySession.Builder(context, queue.sessionPlayer, callback).setId(UUID.randomUUID().toString()).build()
    }

    @After fun stop() {
        scope.cancel()
        session.release()
        queue.close()
        store.awaitPendingWrites()
        player.release()
    }

    private fun restore() {
        val prepared = runBlocking { withContext(Dispatchers.IO) { queue.prepareRestore() } }
        assertTrue(queue.applyPreparedRestore(prepared))
        loaded.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun recentMetadataWaitsForRestoreAndCannotStartPlaybackOrExposePrivateFields() {
        val recent = callback.onPlaybackResumption(session, info(), false)
        assertFalse(recent.isDone)
        restore()
        val result = recent.completed()
        assertEquals(23_456L, result.startPositionMs)
        val item = result.mediaItems.single()
        assertEquals(track.title, item.mediaMetadata.title)
        assertFalse(item.mediaId.contains("content:"))
        assertNull(item.localConfiguration)
        assertFalse(item.mediaMetadata.extras!!.containsKey(OFFLINE_SCOPE_KEY))
        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertFalse(player.playWhenReady)
        assertEquals(saved, queue.capture())
    }

    @Test fun resumptionEchoKeepsDuplicateSlotsPermutationAndCursor() {
        val resume = callback.onPlaybackResumption(session, info(), true)
        restore()
        val result = resume.completed()
        assertEquals(2, result.startIndex)
        assertEquals(3, result.mediaItems.size)
        session.player.setMediaItems(result.mediaItems, result.startIndex, result.startPositionMs)
        assertEquals(saved, queue.capture())
        assertFalse(player.playWhenReady)
        assertEquals(slots[2], player.currentMediaItem!!.toQueueSlot())
        assertNull(player.currentMediaItem!!.mediaMetadata.extras!!.getString("coda.track"))
    }

    @Test fun pauseWhileColdPlayIsPendingCannotResurrectPlaybackOrEraseQueue() {
        val resume = callback.onPlaybackResumption(session, info(), true)
        resume.addListener({
            val result = resume.get()
            session.player.setMediaItems(result.mediaItems)
            session.player.prepare()
            session.player.play()
        }, Runnable::run)
        callback.onPlayerCommandRequest(session, info(), Player.COMMAND_PLAY_PAUSE)
        restore()
        resume.completed()
        assertFalse(player.playWhenReady)
        assertEquals(Player.STATE_IDLE, player.playbackState)
        assertEquals(saved, queue.capture())
    }

    @Test fun aDisconnectedControllerCannotResumeWhenTheCheckpointArrives() {
        val controller = info()
        val pending = callback.onPlaybackResumption(session, controller, true)
        pending.addListener({
            val result = pending.get()
            session.player.setMediaItems(result.mediaItems)
            session.player.prepare()
            session.player.play()
        }, Runnable::run)
        callback.onDisconnected(session, controller)
        restore()
        assertTrue(pending.completed().mediaItems.isEmpty())
        assertEquals(saved, queue.capture())
        assertFalse(player.playWhenReady)
        assertEquals(Player.STATE_IDLE, player.playbackState)
    }

    @Test fun exitStopsSessionAndCancelsPendingSelectionWithoutClearingQueue() {
        restore()
        val connection = MediaController.Builder(context, session.token).buildAsync()
        try {
            val controller = connection.completed()
            player.playWhenReady = true
            idleUntil { controller.playWhenReady }
            val binding = CompletableDeferred<MediaController?>()
            var cancelled = 0
            val requests = PlaybackRequests(scope, { binding.await() }, { cancelled++ }, {}, { fail("Unexpected submission") })
            requests.play(listOf(track), 0) { it.mediaItemFrom(0) }
            assertTrue(requests.pending)
            requests.stop(controller)
            assertFalse(requests.pending)
            assertEquals(2, cancelled)
            binding.complete(controller)
            idleUntil { !player.playWhenReady && player.playbackState == Player.STATE_IDLE }
            assertEquals(saved, queue.capture())
        } finally {
            MediaController.releaseFuture(connection)
        }
    }

    @Test fun realControllerCancelsAPlayWhileTheCheckpointIsStillLoading() {
        var started = false
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                started = started || playWhenReady
            }
        })
        val future = MediaController.Builder(context, session.token).buildAsync()
        try {
            val controller = future.completed()
            controller.play()
            shadowOf(Looper.getMainLooper()).idle()
            controller.pause()
            shadowOf(Looper.getMainLooper()).idle()
            restore()
            idleUntil { controller.currentMediaItem != null }
            assertFalse(started)
            assertFalse(controller.playWhenReady)
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertEquals(saved, queue.capture())
        } finally {
            MediaController.releaseFuture(future)
        }
    }

    @Test fun publishingFavoriteRatingDoesNotReplaceTheAudioResource() {
        restore()
        val resource = player.currentMediaItem!!.playbackResourceId()
        val publisher = SystemMediaPublisher(context, session, library, queue, scope)
        try {
            publisher.restored()
            val result = callback.onSetRating(session, info(), HeartRating(true)).completed()
            assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
            idleUntil { (session.player.mediaMetadata.userRating as? HeartRating)?.isHeart == true }
            assertEquals(resource, player.currentMediaItem!!.playbackResourceId())
            assertEquals(saved, queue.capture())
            assertFalse(player.playWhenReady)
        } finally {
            publisher.close()
        }
    }

    @Test fun trustedSystemControllerReceivesOnlyPublicIdsAndCannotSupplyUriOrEditQueue() {
        restore()
        val system = info()
        val result = callback.onConnect(session, system)
        assertTrue(result.isAccepted)
        assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_VOLUME))
        assertFalse(result.availableSessionCommands.contains(SessionCommand(EDIT_PLAYBACK_QUEUE, Bundle.EMPTY)))
        assertFalse(result.availableSessionCommands.contains(SessionCommand(DESKTOP_ACTION, Bundle.EMPTY)))
        val public = callback.onGetChildren(session, system, LIBRARY_ROOT, 0, Int.MAX_VALUE, null).completed().value!!.single()
        assertNull(public.localConfiguration)
        assertNull(public.mediaMetadata.extras)
        assertEquals(track.systemId(), public.mediaId)
        val selected = callback.onSetMediaItems(session, system, mutableListOf(public), 0, 0).completed()
        assertEquals(track, selected.mediaItems.single().track())
        val malicious = public.buildUpon().setRequestMetadata(MediaItem.RequestMetadata.Builder()
            .setMediaUri(Uri.parse("file:///private")).build()).build()
        for (bad in listOf(malicious, MediaItem.Builder().setMediaId("unknown").build(), track.mediaItem())) {
            assertThrows(ExecutionException::class.java) {
                callback.onSetMediaItems(session, system, mutableListOf(bad), 0, 0).completed()
            }
        }
        assertEquals(saved, queue.capture())
    }

    @Test fun configuredGoogleAndGeminiRequireTheRealUidAndGetNoPrivateOrQueueEditingCommands() {
        restore()
        val assistants = listOf("com.google.android.googlequicksearchbox", "com.google.android.apps.bard")
        for ((index, name) in assistants.withIndex()) {
            val callerUid = 51001 + index
            val setting = if (index == 0) "voice_interaction_service" else "assistant"
            shadowOf(context.packageManager).installPackage(PackageInfo().apply {
                packageName = name
                applicationInfo = ApplicationInfo().apply { packageName = name; uid = callerUid }
            })
            fun legacy(uid: Int) = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                name, 13, uid, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_INTERFACE_VERSION, false, Bundle.EMPTY, false)
            val caller = legacy(callerUid)
            val before = Settings.Secure.getString(context.contentResolver, setting)
            try {
                Settings.Secure.putString(context.contentResolver, setting, "$name/.Assistant")
                val grant = callback.onConnect(session, caller)
                assertTrue(grant.isAccepted)
                assertTrue(grant.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
                assertFalse(grant.availablePlayerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
                assertFalse(grant.availableSessionCommands.contains(SessionCommand(DESKTOP_ACTION, Bundle.EMPTY)))
                assertFalse(callback.onConnect(session, legacy(callerUid + 50)).isAccepted)
                val item = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                    .setSearchQuery(track.title).build()).build()
                val result = callback.onSetMediaItems(session, caller, mutableListOf(item), 0, 0).completed()
                assertEquals(track.id, result.mediaItems.single().track()?.id)
                Settings.Secure.putString(context.contentResolver, setting, "")
                assertFalse(callback.onConnect(session, caller).isAccepted)
            } finally {
                Settings.Secure.putString(context.contentResolver, setting, before)
            }
        }
    }

    @Test fun spoofedPackageIsNotTheAppAndNotificationListenersCannotReadTheLibrary() {
        val spoof = info(42001, context.packageName, false)
        assertFalse(callback.onConnect(session, spoof).isAccepted)
        val listener = info(42002, "other.app")
        val permissions = callback.onConnect(session, listener)
        assertTrue(permissions.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
        assertFalse(permissions.availablePlayerCommands.contains(Player.COMMAND_SET_MEDIA_ITEM))
        assertFalse(permissions.availableSessionCommands.contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN))
        assertNull(callback.onGetChildren(session, listener, LIBRARY_ROOT, 0, 1, null).completed().value)
        assertTrue(callback.onConnect(session, info(Process.myUid(), context.packageName))
            .availableSessionCommands.contains(SessionCommand(EDIT_PLAYBACK_QUEUE, Bundle.EMPTY)))
    }

    @Test fun searchRatingAndOrderControlsShareTheQueueAndLibrary() {
        restore()
        val controller = info()
        val request = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
            .setSearchQuery("星光").build()).build()
        val found = callback.onSetMediaItems(session, controller, mutableListOf(request), C.INDEX_UNSET, C.TIME_UNSET).completed()
        assertEquals(track, found.mediaItems.single().track())
        assertFalse(player.playWhenReady)
        repeat(2) {
            assertEquals(SessionResult.RESULT_SUCCESS, callback.onSetRating(session, controller, HeartRating(true)).completed().resultCode)
        }
        assertEquals(listOf(track.id), library.tracks(Library.FAVORITES).map(Track::id))
        callback.control(session, controller, FAVORITE_ACTION, Bundle.EMPTY).completed()
        assertTrue(library.tracks(Library.FAVORITES).isEmpty())
        callback.control(session, controller, REPEAT_ACTION, Bundle.EMPTY).completed()
        assertEquals(Player.REPEAT_MODE_ONE, player.repeatMode)
        callback.control(session, controller, SHUFFLE_ACTION, Bundle.EMPTY).completed()
        assertFalse(player.shuffleModeEnabled)
        assertEquals(saved.currentId, queue.capture().currentId)
        assertEquals(saved.position, queue.capture().position)
        assertEquals(3, MediaButtons(true, true, player.repeatMode).preferences().size)
    }

    @Test fun connectionSharesOneBindAndReconnectsOnlyInForegroundWithoutPlaying() {
        restore()
        var binds = 0
        var losses = 0
        val connected = mutableListOf<MediaController>()
        val connection = PlaybackConnection(context, scope, { connected.add(it) }, { losses++ }, { fail("连接失败") }) {
            binds++
            MediaController.Builder(context, session.token).setListener(it).buildAsync()
        }
        try {
            connection.setForeground(true)
            assertEquals(0, binds)
            repeat(3) { scope.launch { connection.connect() } }
            idleUntil { connected.isNotEmpty() }
            assertEquals(1, binds)
            connection.setForeground(false)
            session.release()
            idleUntil { losses == 1 }
            assertNull(connection.controller)
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            assertEquals(1, binds)
            session = MediaLibrarySession.Builder(context, queue.sessionPlayer, callback)
                .setId(UUID.randomUUID().toString()).build()
            connection.setForeground(true)
            idleUntil { connected.size == 2 }
            assertNotSame(connected.first(), connection.controller)
            assertFalse(connection.controller!!.playWhenReady)
            assertEquals(saved, queue.capture())
        } finally {
            connection.close()
        }
        assertNull(connection.controller)
    }

    @Test fun failedSetThenPrepareAndPlayInOneMedia3BatchCannotPlayRestoredAudio() {
        restore()
        val client = MediaBrowser.Builder(context, session.token).buildAsync().completed()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) attempts.incrementAndGet()
            }
        })
        try {
            val invalid = MediaItem.RequestMetadata.Builder().setSearchQuery("x".repeat(251)).build()
            client.setMediaItem(MediaItem.Builder().setRequestMetadata(invalid).build())
            client.prepare()
            client.play()
            client.repeatMode = Player.REPEAT_MODE_ONE
            idleUntil { player.repeatMode == Player.REPEAT_MODE_ONE }
            assertEquals(0, attempts.get())
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertEquals(saved.currentId, player.currentMediaItem?.queueSlotId())
            val valid = MediaItem.RequestMetadata.Builder().setSearchQuery(track.title).build()
            client.setMediaItem(MediaItem.Builder().setRequestMetadata(valid).build())
            client.prepare()
            client.play()
            idleUntil { attempts.get() > 0 }
            assertEquals(track.id, player.currentMediaItem?.track()?.id)
            assertNotEquals(saved.currentId, player.currentMediaItem?.queueSlotId())
        } finally {
            client.release()
        }
    }

    @Test fun browserSearchAndSelectionRoundTripWithoutImplicitPlayback() {
        restore()
        var count: Int? = null
        val connection = MediaBrowser.Builder(context, session.token).setListener(object : MediaBrowser.Listener {
            override fun onSearchResultChanged(browser: MediaBrowser, query: String, itemCount: Int, params: LibraryParams?) {
                if (query == "星光") count = itemCount
            }
        }).buildAsync()
        try {
            val browser = connection.completed()
            assertEquals(LIBRARY_ROOT, browser.getLibraryRoot(null).completed().value!!.mediaId)
            assertEquals(SessionResult.RESULT_SUCCESS, browser.search("星光", null).completed().resultCode)
            idleUntil { count != null }
            assertEquals(1, count)
            val found = browser.getSearchResult("星光", 0, 1, null).completed().value!!.single()
            assertEquals(track.systemId(), found.mediaId)
            assertNull(found.localConfiguration)
            assertNull(found.mediaMetadata.extras)
            assertEquals(saved, queue.capture())
            browser.setMediaItem(found)
            idleUntil { player.mediaItemCount == 1 }
            assertEquals(track, player.currentMediaItem!!.track())
            assertFalse(player.playWhenReady)
        } finally {
            MediaController.releaseFuture(connection)
        }
    }

    @Test fun directVoiceSelectionStartsOnlyForThePrivateCommand() {
        restore()
        val args = MediaQuery.parse("星光", null)!!.bundle().apply { putString("command", "voice") }
        assertEquals(androidx.media3.session.SessionError.ERROR_PERMISSION_DENIED,
            callback.control(session, info(), DESKTOP_ACTION, args).completed().resultCode)
        assertFalse(player.playWhenReady)
        assertEquals(SessionResult.RESULT_SUCCESS, callback.control(session,
            info(Process.myUid(), context.packageName), DESKTOP_ACTION, args).completed().resultCode)
        assertEquals(1, player.mediaItemCount)
        assertTrue(player.playWhenReady)
    }

    @Test fun legacySmartPreferencesCannotInterceptShuffleOrMoveQueue() {
        restore()
        val preferences = library.preferences
        preferences.edit().putBoolean("automix.enabled", true).putBoolean("automix.order", true).commit()
        fun cycle() {
            assertEquals(SessionResult.RESULT_SUCCESS, callback.control(session, info(), SHUFFLE_ACTION, Bundle.EMPTY)
                .completed().resultCode)
            assertEquals(saved.currentId, queue.capture().currentId)
            assertEquals(saved.position, queue.capture().position)
            assertEquals(saved.arrangement.slots, queue.capture().arrangement.slots)
        }
        cycle()
        assertFalse(player.shuffleModeEnabled)
        cycle()
        assertTrue(player.shuffleModeEnabled)
    }

    @Test fun closingWithAColdRequestDoesNotTriggerMedia3FallbackPlay() {
        val pending = callback.onPlaybackResumption(session, info(), true)
        pending.addListener({
            session.player.prepare()
            session.player.play()
        }, Runnable::run)
        scope.cancel()
        idleUntil { pending.isDone }
        assertFalse(player.playWhenReady)
        assertEquals(Player.STATE_IDLE, player.playbackState)
    }

    @Test fun directControllerRoundTripRetainsTrackAndDisconnectsOnRelease() {
        restore()
        val connection = MediaController.Builder(context, session.token).buildAsync()
        try {
            val controller = connection.completed()
            assertEquals(track, controller.currentMediaItem?.track())
            assertFalse(controller.playWhenReady)
            assertTrue(controller.isConnected)
            session.release()
            idleUntil { !controller.isConnected }
        } finally {
            MediaController.releaseFuture(connection)
        }
    }
}
