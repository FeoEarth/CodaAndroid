// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Looper
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OptimizationRobolectricTest {
    @Before
    fun resetSingletonsBeforeTest() {
        StreamingAudioCache.resetForTests()
    }

    @After
    fun resetSingletonsAfterTest() {
        StreamingAudioCache.resetForTests()
    }
    @Test
    fun widgetPlaybackEquivalentToIgnoresNormalRealtimeDriftAndDetectsSeeksAndChanges() {
        val track = Track("w-1", "晴天", "周杰伦", duration = 269_000L)
        val buttons = MediaButtons(favorite = false, shuffled = false, repeat = Player.REPEAT_MODE_OFF, radio = null)
        val initial = WidgetPlayback(track, pauseButton = true, position = 10_000L, duration = 269_000L, buttons = buttons, output = "扬声器", realtime = true)

        org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(1_000L))
        val ticking = WidgetPlayback(track, pauseButton = true, position = 11_000L, duration = 269_000L, buttons = buttons, output = "扬声器", realtime = true)
        assertTrue("Routine 1x realtime clock progress should be treated as equivalent", ticking.equivalentTo(initial))

        val seeked = WidgetPlayback(track, pauseButton = true, position = 30_000L, duration = 269_000L, buttons = buttons, output = "扬声器", realtime = true)
        assertFalse("Seek beyond drift tolerance must trigger widget update", seeked.equivalentTo(initial))

        val paused = ticking.copy(pauseButton = false)
        assertFalse("Play/pause change must trigger widget update", paused.equivalentTo(ticking))

        val pausedMoved = paused.copy(position = 11_500L)
        assertFalse("Position change while paused must trigger widget update", pausedMoved.equivalentTo(paused))

        val nonUnitSpeed = ticking.copy(realtime = false)
        assertFalse("Playback speed change must trigger widget update", nonUnitSpeed.equivalentTo(ticking))
    }

    @Test
    fun cacheCoordinatorClearTemporaryCachePreservesAmllAndHomeScenes() {
        val app = RuntimeEnvironment.getApplication()
        val oldTime = System.currentTimeMillis() - 1_200_000L
        val amllFile = File(File(app.cacheDir, "amll").apply { mkdirs() }, "cached.ttml").apply {
            writeText("ttml")
            setLastModified(oldTime)
        }
        val homeSceneFile = File(File(app.cacheDir, "home-scenes").apply { mkdirs() }, "scene.json").apply {
            writeText("{}")
            setLastModified(oldTime)
        }
        val staleTemp = File(app.cacheDir, "stale-temp-${UUID.randomUUID()}.tmp").apply {
            writeText("stale")
            setLastModified(oldTime)
        }
        try {
            CacheCoordinator.clearTemporaryCache(app, reconcileOffline = false)
            assertTrue("amll cache must be protected", amllFile.isFile)
            assertTrue("home-scenes cache must be protected", homeSceneFile.isFile)
            assertFalse("Unprotected stale temporary file should be cleaned up", staleTemp.exists())
        } finally {
            amllFile.delete()
            homeSceneFile.delete()
            staleTemp.delete()
        }
    }

    @Test
    fun playbackOutputDeduplicatesUnchangedRouteGenerationWhileUpdatingProbe() {
        try {
            PlaybackOutput.update(emptyList())
            val baseline = PlaybackOutput.snapshot().generation
            var probeCalls = 0
            PlaybackOutput.update(emptyList(), formatProbe = { probeCalls++; true })
            assertEquals("Identical devices/capabilities must not bump generation", baseline, PlaybackOutput.snapshot().generation)
            assertTrue(PlaybackOutput.canBeSpatialized(AudioSpecification("audio/flac", 48_000, 2)))
            assertEquals("formatProbe must still be refreshed even when generation stays unchanged", 1, probeCalls)

            PlaybackOutput.update(
                devices = emptyList(),
                spatializerAvailable = true,
                spatializerEnabled = true,
                immersiveAudioLevel = 1,
                multichannelSpatializationSupported = true,
            )
            assertTrue("Capability change must bump generation", PlaybackOutput.snapshot().generation > baseline)
        } finally {
            PlaybackOutput.update(emptyList())
        }
    }

    @Test
    fun lyricCacheObtainSharesSingleInstancePerApp() {
        val app = RuntimeEnvironment.getApplication()
        assertSame(LyricCache.obtain(app), LyricCache.obtain(app))
    }

    @Test
    fun playbackQueueStoreObtainMigratesLegacyCodaAndIsolatesCursorWrites() {
        val app = RuntimeEnvironment.getApplication()
        val coda = app.getSharedPreferences("coda", Context.MODE_PRIVATE)
        val payload = app.getSharedPreferences(PlaybackQueueStore.PAYLOAD_PREFS, Context.MODE_PRIVATE)
        val cursor = app.getSharedPreferences(PlaybackQueueStore.CURSOR_PREFS, Context.MODE_PRIVATE)
        coda.edit().clear().commit()
        payload.edit().clear().commit()
        cursor.edit().clear().commit()

        val track = Track("q-1", "夜曲", "周杰伦", duration = 226_000L)
        val slot = QueueSlot(QueueSlot.newId(), track)
        val initial = QueueCheckpoint(QueueArrangement(listOf(slot), listOf(0), false), slot.id, 12_000L, QueueRepeat.All)

        // Write legacy checkpoint into monolithic "coda" prefs.
        PlaybackQueueStore(coda).apply {
            save(initial)
            awaitPendingWrites()
        }
        assertTrue(coda.contains("queue-arrangement"))
        assertTrue(hasPersistedPlaybackQueue(app))

        // Split store loads transparently from legacy "coda" and migrates on save.
        val store = PlaybackQueueStore.obtain(app)
        assertEquals(initial, store.load())
        val updated = initial.copy(position = 24_000L)
        store.save(updated)
        store.awaitPendingWrites()
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(payload.contains("queue-arrangement"))
        assertEquals(24_000L, cursor.getLong("queue-position", 0L))
        assertFalse("Legacy queue-arrangement must be removed from coda prefs after migration", coda.contains("queue-arrangement"))
        assertFalse("Legacy queue-position must be removed from coda prefs after migration", coda.contains("queue-position"))
        assertTrue(hasPersistedPlaybackQueue(app))

        // Subsequent cursor-only update must NOT touch payload or coda prefs.
        val payloadWrites = AtomicInteger()
        val codaWrites = AtomicInteger()
        val payloadListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> payloadWrites.incrementAndGet() }
        val codaListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> codaWrites.incrementAndGet() }
        payload.registerOnSharedPreferenceChangeListener(payloadListener)
        coda.registerOnSharedPreferenceChangeListener(codaListener)
        try {
            store.save(updated.copy(position = 36_000L))
            store.awaitPendingWrites()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(36_000L, cursor.getLong("queue-position", 0L))
            assertEquals("Cursor-only save must not touch coda-queue-payload", 0, payloadWrites.get())
            assertEquals("Cursor-only save must not touch monolithic coda prefs", 0, codaWrites.get())
        } finally {
            payload.unregisterOnSharedPreferenceChangeListener(payloadListener)
            coda.unregisterOnSharedPreferenceChangeListener(codaListener)
        }

        // Clearing queue updates hasPersistedPlaybackQueue to false.
        store.save(QueueCheckpoint(QueueArrangement(emptyList(), emptyList(), false), null, 0L, QueueRepeat.Off))
        store.awaitPendingWrites()
        assertFalse(hasPersistedPlaybackQueue(app))
    }

    @Test
    fun librarySplitsFavoritesAndHistoryAndNotifiesListPreferencesListener() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val library = Library(app)
        library.preferences.edit().clear().commit()
        library.listPreferences.edit().clear().commit()

        val track = Track("fav-1", "七里香", "周杰伦", duration = 299_000L)
        val localTrack = Track("local:1", "本地", "歌手", localUri = "content://local/1")
        // Seed legacy keys inside "coda" prefs.
        val legacyEncoded = JSONArray().put(track.toJson()).toString()
        library.preferences.edit()
            .putString(Library.FAVORITES, legacyEncoded)
            .putString(Library.HISTORY, legacyEncoded)
            .commit()

        assertEquals(listOf(track.id), library.tracks(Library.FAVORITES).map(Track::id))
        assertEquals(listOf(track.id), library.tracks(Library.HISTORY).map(Track::id))

        val notifiedKeys = mutableListOf<String?>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> notifiedKeys += key }
        library.listPreferences.registerOnSharedPreferenceChangeListener(listener)
        try {
            val track2 = Track("fav-2", "搁浅", "周杰伦", duration = 240_000L)
            library.setFavorite(track2, desired = true)
            library.update(Library.HISTORY, listOf(track2, track))
            library.update(Library.LOCAL, listOf(localTrack))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(Library.FAVORITES in notifiedKeys)
            assertTrue(Library.HISTORY in notifiedKeys)
            assertFalse("Legacy favorites key should be cleaned from coda prefs", library.preferences.contains(Library.FAVORITES))
            assertFalse("Legacy history key should be cleaned from coda prefs", library.preferences.contains(Library.HISTORY))
            assertTrue("Library.LOCAL must remain in coda prefs", library.preferences.contains(Library.LOCAL))
            assertEquals(listOf(track2.id, track.id), library.tracks(Library.FAVORITES).map(Track::id))
            assertEquals(listOf(track2.id, track.id), library.tracks(Library.HISTORY).map(Track::id))
        } finally {
            library.listPreferences.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }

    @Test
    fun androidLyricPreferencesMigratesResumeHintToRuntimePreferences() {
        val app = RuntimeEnvironment.getApplication()
        val mainPrefs = app.getSharedPreferences("lyric-main-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val runtimePrefs = app.getSharedPreferences("lyric-runtime-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val hash64 = "a".repeat(64)
        val hint = LyricResumeHint(hash64, "/$hash64", hash64, hash64, hash64)
        mainPrefs.edit().putString("lyric-resume-hint", hint.encode()).commit()

        val prefs = AndroidLyricPreferences(mainPrefs, runtimePrefs)
        assertEquals(hint, prefs.resumeHint)

        val updated = hint.copy(digest = "b".repeat(64))
        prefs.resumeHint = updated
        assertEquals(updated, prefs.resumeHint)
        assertEquals(updated.encode(), runtimePrefs.getString("lyric-resume-hint", null))
        assertFalse("Legacy lyric-resume-hint should be removed from main prefs", mainPrefs.contains("lyric-resume-hint"))
    }

    @Test
    fun streamingAudioCacheExportToFileWithSha256MatchesFileContents() {
        val app = RuntimeEnvironment.getApplication()
        Library(app).preferences.edit()
            .putBoolean("enable-audio-cache", true)
            .putBoolean("automatic-audio-cache", false)
            .putInt("audio-cache-megabytes", 100)
            .commit()
        val audioCache = StreamingAudioCache.obtain(app)
        val payload = ByteArray(4096) { (it * 19 + 3).toByte() }
        val track = Track("exp-${UUID.randomUUID()}", "导出测试", "歌手", duration = 180_000L)
        val audio = OfficialAudio(
            url = URI("https://cache.local/${track.id}.flac"),
            quality = AudioQuality.Lossless,
            bytes = payload.size.toLong(),
            verification = AudioVerification.Verified,
            specification = AudioSpecification("audio/flac", 44_100, 16, 2),
            durationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
            resourceIdentity = "export-sha-test",
        )
        val identity = PlaybackCacheIdentity(
            sourceId = null,
            platform = MusicProvider.QQ,
            matchedTrackId = track.id,
            sourceRevision = null,
            accountRevision = PlaybackAccount(null, "").cacheFingerprint(),
            requestedQuality = AudioQuality.Lossless,
            requestedHighest = false,
            verifiedQuality = AudioQuality.Lossless,
            durationMs = track.duration,
            targetDurationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Actual,
            integrityVerified = true,
            preview = false,
            resourceIdentity = "export-sha-test",
        )
        val spec = audioCache.remember(DataSpec(Uri.parse(audio.url.toASCIIString())), "scope-exp", track.id, audio, identity)
        val key = requireNotNull(spec.key)
        val exported = File(app.cacheDir, "exported-${UUID.randomUUID()}.flac")
        try {
            CacheWriter(
                audioCache.createPrefetchDataSource(DataSource.Factory { ByteArrayDataSource(payload) }),
                spec,
                ByteArray(512),
                null,
            ).cache()
            val sha256 = audioCache.exportToFileWithSha256(key, exported)
            assertNotNull("exportToFileWithSha256 should succeed for complete entry", sha256)
            assertEquals(OfflineStore.sha256Hex(payload), sha256)
            assertEquals(payload.size.toLong(), exported.length())
        } finally {
            audioCache.discard(key)
            exported.delete()
        }
    }
}
