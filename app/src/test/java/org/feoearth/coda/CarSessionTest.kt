// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class CarSessionTest {
    class Host : MediaLibraryService() {
        override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = null
    }

    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val autoPackage = "com.google.android.projection.gearhead"

    @org.junit.Before fun installAuto() {
        installAutoHost(app)
        assertTrue(app.verifiedAuto(autoPackage, 42001))
        assertFalse(app.verifiedAuto(autoPackage, 42002))
    }

    private fun controller(trusted: Boolean = true) = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
        autoPackage, 13, if (trusted) 42001 else 42003, 1, 1, trusted, Bundle.EMPTY, trusted,
    )
    private val browser = controller()
    private val local = Track("local:7", "夜曲", "周杰伦", "十一月的萧邦", localUri = "content://private/audio/7",
        artwork = "https://example.com/cover.jpg", providerToken = "confidential")

    private fun <T> ListenableFuture<T>.result(): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (!isDone && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return get(1, TimeUnit.SECONDS)
    }

    private class Harness(
        val player: ExoPlayer, val queue: PlaybackQueueController, val session: MediaLibrarySession,
        val callback: CarSession, val library: Library,
    )

    private fun withSession(ready: suspend () -> Unit = {}, available: () -> Boolean = { true }, test: Harness.() -> Unit) {
        val service = Robolectric.buildService(Host::class.java).create()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = ExoPlayer.Builder(app).build()
        val library = Library(app)
        library.preferences.edit().clear().putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true).putStringSet("music-guest-platforms-v1", emptySet()).commit()
        val store = PlaybackQueueStore(library.preferences)
        val queue = PlaybackQueueController(player, store)
        queue.abandonRestore()
        val callback = CarSession(app, player, queue, scope, library, ready, { false }, runtimeAvailable = available)
        val session = MediaLibrarySession.Builder(service.get(), queue.sessionPlayer, callback).build()
        callback.start(session)
        try {
            test(Harness(player, queue, session, callback, library))
        } finally {
            callback.close()
            scope.cancel()
            queue.close()
            store.awaitPendingWrites()
            session.release()
            player.release()
            service.destroy()
        }
    }

    @Test fun authenticatedBrowserOwnsLiveTabsAndIndependentQualityUntilLastDetach() {
        withSession {
            val prefs = library.preferences
            PlaybackPreferenceStore.writeMode(prefs, PlaybackSourceMode.Official)
            PlaybackPreferenceStore.writePreferSpatial(prefs, true)
            val phone = currentQualityPreference(prefs, app)
            assertEquals(AutoPreferences(), AndroidAutoSettings.read(prefs))
            val configured = AutoPreferences(listOf(CAR_MINE, CAR_HOME, CAR_RADIO, CAR_EXPLORE),
                setOf(CAR_HOME), AudioQuality.Lossless)
            AndroidAutoSettings.save(prefs, configured)
            assertEquals(configured, AndroidAutoSettings.read(prefs))
            assertEquals(phone, AndroidAutoSettings.playbackPreference(prefs, app))
            assertFalse(AndroidAutoSettings.connected.value)
            assertFalse(callback.onConnect(session, controller(false)).isAccepted)
            assertFalse(AndroidAutoSettings.connected.value)
            val second = controller()
            for (client in listOf(browser, second)) {
                assertTrue(callback.onConnect(session, client).isAccepted)
                val root = callback.onGetLibraryRoot(session, client, null).result()
                assertEquals(CAR_ROOT, root.value!!.mediaId)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(AndroidAutoSettings.connected.value)
            assertEquals(PlaybackPreference(AudioQuality.Lossless, false, sourceMode = phone.sourceMode),
                AndroidAutoSettings.playbackPreference(prefs, app))
            assertEquals(phone, currentQualityPreference(prefs, app))
            fun visibleIds() = callback.onGetChildren(session, browser, CAR_ROOT, 0, Int.MAX_VALUE, null)
                .result().value!!.map(MediaItem::mediaId)
            assertEquals(listOf(CAR_MINE, CAR_RADIO, CAR_EXPLORE), visibleIds())
            AndroidAutoSettings.save(prefs, AutoPreferences())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(carTabs.map(CarRow::id), visibleIds())
            assertEquals(phone, AndroidAutoSettings.playbackPreference(prefs, app))
            AndroidAutoSettings.save(prefs, configured)
            callback.onDisconnected(session, browser)
            assertTrue(AndroidAutoSettings.connected.value)
            callback.onDisconnected(session, second)
            assertFalse(AndroidAutoSettings.connected.value)
            assertEquals(phone, AndroidAutoSettings.playbackPreference(prefs, app))
            assertEquals(Player.STATE_IDLE, player.playbackState)
            assertFalse(player.playWhenReady)
        }
        assertFalse(AndroidAutoSettings.connected.value)
    }

    @Test fun hostHintsBoundArtworkAndFilterRecentRootWithoutTouchingPlayback() = withSession {
        val track = local.copy(duration = 128_000)
        library.update(Library.FAVORITES, listOf(track))
        val slot = QueueSlot(QueueSlot.newId(), track)
        queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 1234, QueueRepeat.Off), false)
        val hints = LibraryParams.Builder().setRecent(true).setExtras(Bundle().apply {
            putBoolean(MediaConstants.EXTRA_KEY_ROOT_CHILDREN_BROWSABLE_ONLY, true)
            putInt(MediaConstants.EXTRAS_KEY_MEDIA_ART_SIZE_PIXELS, 180)
            putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 1)
        }).build()
        assertTrue(callback.onConnect(session, browser).isAccepted)
        assertEquals(AUTO_RECENT, callback.onGetLibraryRoot(session, browser, hints).result().value!!.mediaId)
        val recent = callback.onGetChildren(session, browser, AUTO_RECENT, 0, Int.MAX_VALUE, null).result().value!!.single()
        assertTrue(recent.mediaMetadata.isBrowsable == true)
        assertEquals(CAR_RECENT, recent.mediaId)
        val song = callback.onGetChildren(session, browser, CAR_FAVORITES, 0, 10, null).result().value!!.last()
        val art = requireNotNull(song.mediaMetadata.artworkUri)
        assertEquals(180, CarArtwork.request(art)?.size)
        assertEquals(512, carArtSize(Int.MAX_VALUE))
        assertEquals(96, carArtSize(1))
        assertEquals(track.duration, song.mediaMetadata.durationMs)
        assertEquals(track.album, song.mediaMetadata.albumTitle)
        assertNull(CarArtwork.lookup(art.buildUpon().appendQueryParameter("url", "injected").build()))
        assertNull(CarArtwork.lookup(art.buildUpon().scheme("https").build()))
        assertNull(CarArtwork.uri("file:///private/file.jpg"))
        CarArtwork.clear()
        assertNull(CarArtwork.lookup(art))
        assertFalse(player.playWhenReady)
        assertEquals(1234L, player.contentPosition)
    }

    @Test fun recentCardAndGuardedResumeKeepTheExactOccurrenceAndCursor() = withSession {
        val track = local.copy(duration = 120_000)
        val slots = List(4) { QueueSlot(QueueSlot.newId(), track) }
        val checkpoint = QueueCheckpoint(QueueArrangement(slots, listOf(2, 0, 3, 1), true),
            slots[3].id, 30_000, QueueRepeat.All)
        queue.apply(checkpoint, false)
        val hints = LibraryParams.Builder().setRecent(true).build()
        callback.onConnect(session, browser)
        callback.onGetLibraryRoot(session, browser, hints).result()
        val recent = callback.onGetChildren(session, browser, AUTO_RECENT, 0, 4, null).result().value!!.first()
        assertEquals("$CAR_QUEUE/${slots[3].id}", recent.mediaId)
        assertEquals(0.25, recent.mediaMetadata.extras!!.getDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE), 0.0)
        assertFalse(player.playWhenReady)
        callback.onDisconnected(session, browser)
        assertFalse(runBlocking { callback.resumeInVehicle { false } })
        assertEquals(checkpoint, queue.capture())
        assertTrue(runBlocking { callback.resumeInVehicle { true } })
        assertTrue(player.playWhenReady)
        assertEquals(checkpoint, queue.capture())
        assertFalse(runBlocking { callback.resumeInVehicle { true } })
        assertEquals(30_000, player.contentPosition)
    }

    @Test fun unbindingAutoCannotCancelAPendingPhoneMediaButton() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }) {
            val slot = QueueSlot(QueueSlot.newId(), local)
            queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 1234, QueueRepeat.Off), false)
            val phone = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                "android", 13, android.os.Process.SYSTEM_UID, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_INTERFACE_VERSION, true, Bundle.EMPTY, true,
            )
            val pending = callback.onPlaybackResumption(session, phone, true)
            callback.legacyUnbound()
            gate.complete(Unit)
            val restored = pending.result()
            assertEquals(slot.id, restored.mediaItems.single().queueSlotId())
            assertEquals(1234L, restored.startPositionMs)
            assertFalse(player.playWhenReady)
        }
    }

    @Test fun legacyUnbindCancelsAStandaloneAutoTransportDuringBootstrap() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }) {
            val legacy = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                autoPackage, 13, 42001, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_INTERFACE_VERSION, true, Bundle.EMPTY, true,
            )
            assertTrue(callback.onConnect(session, legacy).isAccepted)
            val item = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery(local.title).build()).build()
            val pending = callback.onSetMediaItems(session, legacy, mutableListOf(item), 0, 0)
            callback.legacyUnbound()
            assertTrue(pending.isCancelled)
            gate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(player.playWhenReady)
        }
    }

    @Test fun legacyPauseDuringVoiceResolutionCannotReplaceTheRestoredQueue() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }) {
            val slot = QueueSlot(QueueSlot.newId(), local)
            queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 1234, QueueRepeat.Off), false)
            val voice = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("").build()).build()
            val legacy = MediaSession.ControllerInfo.createTestOnlyControllerInfo(
                autoPackage, 13, 42001, MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION,
                MediaSession.ControllerInfo.LEGACY_CONTROLLER_INTERFACE_VERSION, true, Bundle.EMPTY, true,
            )
            assertTrue(callback.onConnect(session, legacy).isAccepted)
            val pending = callback.onSetMediaItems(session, legacy, mutableListOf(voice), 0, 0)
            assertFalse(pending.isDone)
            callback.onPlayerCommandRequest(session, legacy, Player.COMMAND_PLAY_PAUSE)
            gate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(pending.isCancelled)
            assertEquals(slot.id, player.currentMediaItem?.queueSlotId())
            assertFalse(player.playWhenReady)
            assertEquals(1234L, player.contentPosition)
        }
    }

    @Test fun media3PlayQueuedBehindSelectionPreservesTheSelectedSongAndPosition() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }) {
            library.update(Library.FAVORITES, listOf(local.copy(duration = 120_000)))
            val voice = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery(local.title).build()).build()
            val pending = callback.onSetMediaItems(session, browser, mutableListOf(voice), 0, 7500L)
            callback.onPlayerCommandRequest(session, browser, Player.COMMAND_PLAY_PAUSE)
            assertFalse(pending.isDone)
            gate.complete(Unit)
            val selection = pending.result()
            assertEquals(local.title, selection.mediaItems.single().track()?.title)
            assertEquals(7500L, selection.startPositionMs)
            // Only Media3's subsequent explicit command may start playback.
            assertFalse(player.playWhenReady)
        }
    }

    @Test fun autoSelectionCanRejoinThePlaybackTraceWithoutAnyPrivateControllerExtras() = withSession {
        runBlocking { CodaLogger.awaitReady() }
        library.update(Library.FAVORITES, listOf(local))
        val request = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
            .setSearchQuery(local.title).build()).build()
        val selection = callback.onSetMediaItems(session, browser, mutableListOf(request), 0, 0).result()
        val item = selection.mediaItems.single()
        val playback = requireNotNull(PlaybackTimeline.traceFor(item.playbackResourceId()))
        val action = runBlocking {
            CodaLogger.read(LogFilter(module = LogModule.AUTO, traceId = playback.traceId))
        }.single { it.name == "play.voice" }
        assertEquals(action.spanId, playback.parentId)
        assertFalse(action.text().contains(local.title))
        assertFalse(item.sessionItem().mediaMetadata.extras!!.keySet().any { it.contains("trace", true) })
    }

    @Test fun structuredSearchMatchesArtistsAndRejectsInvalidOrOversizedRequests() = withSession {
        library.update(Library.FAVORITES, listOf(local))
        val hints = LibraryParams.Builder().setExtras(Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
            putString(MediaStore.EXTRA_MEDIA_ARTIST, local.artist)
        }).build()
        val found = callback.onGetSearchResult(session, browser, "搜索歌手", 0, 4, hints).result()
        assertEquals(local.title, found.value!!.single().mediaMetadata.title)
        for (bad in listOf("   ", "a".repeat(251), "a\nb")) {
            val invalid = callback.onGetSearchResult(session, browser, bad, 0, 4, null).result()
            assertEquals(SessionError.ERROR_BAD_VALUE, invalid.resultCode)
        }
        assertFalse(player.playWhenReady)
    }

    @Test fun noActivityRequiredForRootHintsAndCancellationWhileBootstrapping() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }, { gate.isCompleted }) {
            assertFalse(callback.onConnect(session, controller(false)).isAccepted)
            val result = callback.onConnect(session, browser)
            assertTrue(result.isAccepted)
            assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_GET_TIMELINE))
            assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_MEDIA_ITEM))
            assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
            assertFalse(result.availableSessionCommands.contains(SessionCommand(EDIT_PLAYBACK_QUEUE, Bundle.EMPTY)))
            val hints = LibraryParams.Builder().setExtras(Bundle().apply {
                putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, 2)
            }).build()
            val root = callback.onGetLibraryRoot(session, browser, hints)
            assertTrue(root.isDone)
            val tabs = callback.onGetChildren(session, browser, root.result().value!!.mediaId, 0, Int.MAX_VALUE, null)
            assertTrue(tabs.isDone)
            val rows = tabs.result().value!!
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
            for (id in listOf(CAR_ROOT, CAR_HOME, CAR_EXPLORE, CAR_RADIO, CAR_MINE, "auto/more2", AUTO_OFFLINE, AUTO_RECENT)) {
                assertTrue(id, callback.onGetItem(session, browser, id).isDone)
                assertTrue(id, callback.onSubscribe(session, browser, id, null).isDone)
                assertTrue(id, callback.onGetChildren(session, browser, id, 0, 20, null).isDone)
            }
            val duringBoot = callback.onGetChildren(session, browser, CAR_MINE, 0, 20, null).result().value!!
            assertTrue(duringBoot.any { it.mediaId == CAR_LOCAL })
            assertFalse(duringBoot.any { it.mediaId == "auto/cloud" })
            assertTrue(callback.onGetChildren(session, browser, CAR_RADIO, 0, 5, null).result().value!!.isEmpty())
            val loading = callback.onGetChildren(session, browser, CAR_FAVORITES, 0, 20, null)
            assertFalse(loading.isDone)
            callback.onDisconnected(session, browser)
            assertTrue(loading.isCancelled)
            gate.complete(Unit)
            assertEquals(4, callback.onGetChildren(session, browser, CAR_ROOT, 0, 5, null).result().value!!.size)
            assertEquals(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED,
                callback.onGetChildren(session, browser, CAR_RADIO, 0, 5, null).result().resultCode)
        }
    }

    @Test fun localBrowseVoiceAndFullPlaylistRejectForeignUrisAndRetainDuplicateOccurrence() = withSession {
        val tracks = List(305) { local }
        library.update(Library.FAVORITES, tracks)
        val first = callback.onGetChildren(session, browser, CAR_FAVORITES, 0, 4, null).result().value!!
        assertNotEquals(first[1].mediaId, first[2].mediaId)
        val selected = first[2]
        assertNull(selected.localConfiguration)
        assertNull(selected.mediaMetadata.extras)
        assertEquals("content", selected.mediaMetadata.artworkUri?.scheme)
        assertFalse(selected.mediaMetadata.artworkUri.toString().contains("example.com"))
        assertEquals(selected, callback.onGetItem(session, browser, selected.mediaId).result().value)
        assertEquals(local.title, callback.onGetItem(session, browser, local.id).result().value?.mediaMetadata?.title)
        assertNull(callback.onGetItem(session, browser, "local:8").result().value)
        val supplied = selected.buildUpon().setUri("file:///not-allowed").build()
        val command = callback.onSetMediaItems(session, browser, mutableListOf(supplied), 0, 0).result()
        assertEquals(305, command.mediaItems.size)
        assertEquals(1, command.startIndex)
        assertEquals(local.localUri, command.mediaItems[1].localConfiguration!!.uri.toString())
        assertEquals(305, command.mediaItems.map { it.queueSlotId() }.toSet().size)
        val invalid = callback.onGetItem(session, browser, "file:///private").result()
        assertEquals(SessionError.ERROR_BAD_VALUE, invalid.resultCode)
        assertEquals(SessionError.ERROR_BAD_VALUE, callback.onGetChildren(session, browser, "auto/cloud", 0, 5, null).result().resultCode)
        val search = callback.onGetSearchResult(session, browser, "夜曲", 0, 10, null).result().value!!
        assertEquals("夜曲", search.first().mediaMetadata.title)
        val voice = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
            .setSearchQuery("夜曲").build()).build()
        val resolved = callback.onSetMediaItems(session, browser, mutableListOf(voice), 0, C.TIME_UNSET).result()
        assertEquals(local, resolved.mediaItems.first().track())
        assertEquals(1, resolved.mediaItems.size)
        assertTrue(callback.onGetSearchResult(session, browser, "夜曲", Int.MAX_VALUE, Int.MAX_VALUE, null).result().value!!.isEmpty())
    }

    @Test fun shuffleSessionIndicesMapBackToPhysicalSlotsAndResumptionPreservesPlayer() = withSession {
        val slots = List(4) { QueueSlot(QueueSlot.newId(), local.copy(artwork = null)) }
        val arrangement = QueueArrangement(slots, listOf(2, 3, 0, 1), true)
        queue.apply(QueueCheckpoint(arrangement, slots[2].id, 5400, QueueRepeat.Off), false)
        shadowOf(Looper.getMainLooper()).idle()
        val view = session.player
        assertEquals(0, view.currentMediaItemIndex)
        assertEquals(slots[2].id, view.currentMediaItem?.queueSlotId())
        assertEquals(local.copy(artwork = null), view.currentMediaItem?.track())
        assertNull(view.currentMediaItem?.localConfiguration)
        assertFalse(view.mediaMetadata.extras!!.containsKey("coda.track"))
        assertFalse(view.mediaMetadata.extras!!.containsKey(OFFLINE_SCOPE_KEY))
        assertEquals(4, (0..3).map { view.getMediaItemAt(it).mediaId }.toSet().size)
        for (index in 0..3) {
            val uid = view.currentTimeline.getUidOfPeriod(index)
            assertEquals(index, view.currentTimeline.getIndexOfPeriod(uid))
            assertEquals(index, view.currentTimeline.getPeriod(index, Timeline.Period()).windowIndex)
        }
        val resume = callback.onPlaybackResumption(session, browser, isForPlayback = true).result()
        view.setMediaItems(resume.mediaItems, resume.startIndex, resume.startPositionMs)
        assertEquals(5400L, player.contentPosition)
        assertEquals(4, player.mediaItemCount)
        assertFalse(player.playWhenReady)
        view.seekToDefaultPosition(1)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(3, player.currentMediaItemIndex)
        val items = callback.onGetChildren(session, browser, CAR_QUEUE, 0, 20, null).result().value!!
        assertEquals(3, items.size)
        assertEquals("$CAR_QUEUE/${slots[1].id}", items.last().mediaId)
        val chosen = callback.onSetMediaItems(session, browser, mutableListOf(items.last()), 0, 0).result()
        view.setMediaItems(chosen.mediaItems, chosen.startIndex, chosen.startPositionMs)
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(arrangement, queue.capture().arrangement)
        val emptyVoice = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("").build()).build()
        val resumed = callback.onSetMediaItems(session, browser, mutableListOf(emptyVoice), 0, 0).result()
        assertEquals(1, resumed.mediaItems.size)
        assertEquals("$CAR_QUEUE/${slots[1].id}", resumed.mediaItems.single().mediaId)
        assertEquals(view.currentMediaItem?.mediaId, resumed.mediaItems.single().mediaId)
        val rating = callback.onSetRating(session, browser, HeartRating(true)).result()
        assertEquals(SessionResult.RESULT_SUCCESS, rating.resultCode)
        assertEquals(listOf(slots.first().track), library.tracks(Library.FAVORITES))
    }

    @Test fun restoringTheVaultWhileColdDoesNotDiscardAnUnboundVoiceRequest() {
        val ready = CompletableDeferred<Unit>()
        withSession({ ready.await() }) {
            library.update(Library.FAVORITES, listOf(local))
            val item = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery(local.title).build()).build()
            val result = callback.onSetMediaItems(session, browser, mutableListOf(item), 0, 0)
            shadowOf(Looper.getMainLooper()).idle()
            callback.invalidateAccounts()
            ready.complete(Unit)
            assertEquals(local.id, result.result().mediaItems.single().track()?.id)
            assertFalse(player.playWhenReady)
        }
    }

    @Test fun searchTimeoutKeepsOldCursorPausedAndCompletesCaller() {
        val gate = CompletableDeferred<Unit>()
        withSession({ gate.await() }) {
            val slot = QueueSlot(QueueSlot.newId(), local)
            queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 1234, QueueRepeat.Off), false)
            val item = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
                .setSearchQuery(local.title).build()).build()
            val future = callback.onSetMediaItems(session, browser, mutableListOf(item), 0, 0)
            shadowOf(Looper.getMainLooper()).idleFor(13, TimeUnit.SECONDS)
            assertTrue(future.isDone)
            assertThrows(java.util.concurrent.ExecutionException::class.java) { future.get() }
            gate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(player.playWhenReady)
            assertEquals(1234L, player.contentPosition)
            assertEquals(slot.id, player.currentMediaItem?.queueSlotId())
        }
    }

    @Test fun voiceRespectsAlbumAndArtistAndShufflesOnlyOnAnExplicitRequest() = withSession {
        val wrong = local.copy(id = "local:10", artist = "乙", album = "其他")
        library.update(Library.FAVORITES, listOf(wrong, local))
        fun request(text: String, extras: Bundle = Bundle.EMPTY) =
            callback.onSetMediaItems(session, browser, mutableListOf(MediaItem.Builder()
                .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery(text).setExtras(extras).build())
                .build()), 0, 0).result()
        val selected = request("", Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_TITLE, local.title)
            putString(MediaStore.EXTRA_MEDIA_ARTIST, local.artist)
            putString(MediaStore.EXTRA_MEDIA_ALBUM, local.album)
        })
        assertEquals(local, selected.mediaItems.single().track())
        assertEquals(local, request("播放歌手" + local.artist).mediaItems.single().track())
        assertEquals(local, request("搜索夜曲 by 周杰伦").mediaItems.single().track())
        assertEquals(local, request("播放专辑" + local.album).mediaItems.single().track())
        assertFalse(player.shuffleModeEnabled)
        val shuffled = request("随机播放歌单我的收藏")
        assertEquals(2, shuffled.mediaItems.size)
        assertTrue(shuffled.startIndex in shuffled.mediaItems.indices)
        assertTrue(player.shuffleModeEnabled)
        assertFalse(player.playWhenReady)
    }

    @Test fun voiceFocusSelectsCorrectCatalogAndAvoidsUnrelatedResults() {
        val extras = Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_TITLE, "夜曲")
            putString(MediaStore.EXTRA_MEDIA_ARTIST, "周杰伦")
        }
        val song = requireNotNull(MediaQuery.parse("播放周杰伦的夜曲", extras))
        assertEquals("夜曲", song.searchTerm)
        assertEquals("周杰伦", song.artist)
        assertEquals(CatalogKind.Songs, song.kind)
        extras.putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
        val artist = requireNotNull(MediaQuery.parse("周杰伦", extras))
        assertEquals(CatalogKind.Artists, artist.kind)
        assertEquals("周杰伦", artist.searchTerm)
        val genre = requireNotNull(MediaQuery.parse("", Bundle().apply {
            putString(MediaStore.EXTRA_MEDIA_GENRE, "古典")
        }))
        assertEquals(CatalogKind.Playlists, genre.kind)
        assertEquals("古典", genre.searchTerm)
        assertTrue(requireNotNull(MediaQuery.parse("播放周杰伦的歌", null)).matches(local))
        assertTrue(requireNotNull(MediaQuery.parse("play 夜曲 by 周杰伦", null)).matches(local))
        assertTrue(requireNotNull(MediaQuery.parse("继续播放", null)).resume)
        assertTrue(requireNotNull(MediaQuery.parse("shuffle", null)).shuffle)
    }

    @Config(sdk = [26, 35])
    @Test fun realServiceColdStartsAndReconnectsWithoutAnActivity() {
        val library = Library(app)
        library.preferences.edit().clear().putInt(Disclaimer.ACCEPTED_VERSION_KEY, Disclaimer.VERSION)
            .putBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, true).putStringSet("music-guest-platforms-v1", emptySet()).commit()
        library.update(Library.LOCAL, listOf(local.copy(artwork = null)))
        val current = QueueSlot(QueueSlot.newId(), local.copy(artwork = null))
        val expired = QueueSlot(QueueSlot.newId(), Track("13", "云盘歌曲", "歌手", "专辑",
            privateCloud = true, cloudAccount = "43"))
        val store = PlaybackQueueStore(library.preferences)
        store.saveFinal(QueueCheckpoint(QueueArrangement(listOf(expired, current), listOf(1, 0), true),
            current.id, 2345, QueueRepeat.Off))
        store.awaitPendingWrites()
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            assertNotNull(service.get().onBind(Intent("android.media.browse.MediaBrowserService")))
            val session = requireNotNull(service.get().onGetSession(browser))
            repeat(2) {
                val client = MediaBrowser.Builder(app, session.token).buildAsync().result()
                try {
                    val root = client.getLibraryRoot(null).result().value!!
                    val tabs = client.getChildren(root.mediaId, 0, 4, null).result().value!!
                    assertEquals(carTabs.map(CarRow::id), tabs.map(MediaItem::mediaId))
                    val children = client.getChildren(CAR_LOCAL, 0, 10, null).result().value!!
                    assertEquals("夜曲", children.last().mediaMetadata.title)
                    assertEquals(0, client.search("夜曲", null).result().resultCode)
                    val results = client.getSearchResult("夜曲", 0, 1, null).result().value!!
                    assertEquals("夜曲", results.single().mediaMetadata.title)
                    assertEquals(2, session.player.mediaItemCount)
                    assertEquals(setOf(expired.id, current.id),
                        (0..1).map { session.player.getMediaItemAt(it).queueSlotId() }.toSet())
                    assertEquals(current.id, session.player.currentMediaItem?.queueSlotId())
                    assertEquals(2345L, session.player.contentPosition)
                    assertFalse(session.player.playWhenReady)
                } finally {
                    client.release()
                }
            }
        } finally {
            service.destroy()
        }
    }

    @Test fun controlsShareExoPlayerAndFailedVoiceSearchLeavesCurrentSlotAlone() = withSession {
        val slot = QueueSlot(QueueSlot.newId(), local)
        queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 3456, QueueRepeat.Off), false)
        shadowOf(Looper.getMainLooper()).idle()
        fun command(action: String) = callback.onCustomCommand(session, browser,
            SessionCommand("coda.car.$action", Bundle.EMPTY), Bundle.EMPTY).result().resultCode
        assertEquals(0, command("shuffle"))
        assertTrue(player.shuffleModeEnabled)
        for (expected in listOf(Player.REPEAT_MODE_ALL, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_OFF)) {
            assertEquals(0, command("repeat"))
            assertEquals(expected, player.repeatMode)
        }
        assertEquals(0, command("favorite"))
        assertEquals(listOf(local), library.tracks(Library.FAVORITES))
        assertEquals(SessionError.ERROR_PERMISSION_DENIED, command("trash"))
        val voice = MediaItem.Builder().setRequestMetadata(MediaItem.RequestMetadata.Builder()
            .setSearchQuery("找不到的歌").build()).build()
        assertThrows(java.util.concurrent.ExecutionException::class.java) {
            callback.onSetMediaItems(session, browser, mutableListOf(voice), 0, C.TIME_UNSET).result()
        }
        assertEquals(slot.id, player.currentMediaItem?.queueSlotId())
        assertEquals(3456L, player.contentPosition)
        assertFalse(player.playWhenReady)
    }

    @Test fun fmNextJoinsRefillAndUsesTheNewOccurrenceInsteadOfReplacingHistory() = withSession {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val provider = MusicProvider.Netease
            val access = CarAccess(listOf(provider), mapOf(provider to PlaybackAccount("42", "key")), false)
            val cursor = RadioState(RadioMode.Personal, carDigest("42"))
            val slot = QueueSlot(QueueSlot.newId(), Track("13", "第一首", "歌手", "专辑"), radio = cursor)
            queue.apply(QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 0, QueueRepeat.Off), false)
            player.playWhenReady = true
            shadowOf(Looper.getMainLooper()).idle()
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val radio = PlaybackRadio(player, queue, scope, { access }, { true }) { state, excluded ->
                calls++
                assertEquals(setOf("13"), excluded)
                gate.await()
                listOf(slot.track, slot.track.copy(id = "14")) to state
            }
            radio.update()
            radio.update()
            var next: QueueSlot? = null
            scope.launch { next = radio.next(slot.id) }
            gate.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, calls)
            assertEquals("14", next?.track?.id)
            assertEquals(cursor, next?.radio)
            assertEquals(listOf(slot.id, next?.id), queue.snapshot().slots.map { it.id })
        } finally {
            scope.cancel()
        }
    }

    @Test fun browserDispatchesIdAndVoiceToTheServiceWithNoScreenOrSecondPlayer() = withSession {
        val client = MediaBrowser.Builder(app, session.token).buildAsync().result()
        fun awaitCount(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (player.mediaItemCount != count && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(count, player.mediaItemCount)
        }
        try {
            library.update(Library.FAVORITES, listOf(local, local))
            val rows = client.getChildren(CAR_FAVORITES, 0, 10, null).result().value!!
            client.setMediaItem(rows.last())
            awaitCount(2)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(local, player.currentMediaItem?.track())
            val spoken = MediaItem.RequestMetadata.Builder().setSearchQuery("夜曲").build()
            client.setMediaItem(MediaItem.Builder().setRequestMetadata(spoken).build())
            awaitCount(1)
            assertEquals(local, player.currentMediaItem?.track())
            assertFalse(player.playWhenReady)
        } finally {
            client.release()
        }
    }
}
