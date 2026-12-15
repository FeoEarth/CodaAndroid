package org.feoearth.coda

import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cross-feature regression contracts for the installable optimized variant and the search/queue/
 * playback path. These tests use source/config checks and caller-supplied timestamps; they do not
 * measure device frame time, startup time, touch latency, CPU/GPU use, or audio output latency.
 */
class PerformanceIntegrationRegressionTest {
    private fun projectFile(path: String) = File(System.getProperty("coda.projectDir", "."), path)

    @Before fun resetPlaybackRecorder() {
        // A plain JVM test has no Application to load the standard-mode preference.
        CodaLogger.setMode(LogMode.STANDARD)
        PlaybackPerformance.reset()
    }
    @After fun clearPlaybackRecorder() = CodaLogger.setMode(LogMode.OFF)

    @Test
    fun optimizedVariantKeepsInstallIdentityAndRequiresAnIndependentCertificate() {
        val build = projectFile("app/build.gradle.kts").readText()
        val optimized = build.substringAfter("create(\"optimized\") {").substringBefore("\n        }\n    }")

        assertTrue("optimized inherits release R8/resource-shrink settings", optimized.contains("initWith(getByName(\"release\"))"))
        assertTrue(optimized.contains("matchingFallbacks += listOf(\"release\")"))
        assertTrue(optimized.contains("isDebuggable = false"))
        assertTrue(optimized.contains("isMinifyEnabled = true"))
        assertTrue(optimized.contains("isShrinkResources = true"))
        assertTrue("optimized uses its own signing configuration", optimized.contains("signingConfig = signingConfigs.getByName(\"optimized\")"))
        assertFalse("optimized must not create a separate app installation", optimized.contains("applicationIdSuffix"))
        assertFalse("optimized must not alter the installed version identity", optimized.contains("versionNameSuffix"))
        assertTrue(build.contains("applicationId = \"org.feoearth.coda\""))
        val defaults = build.substringAfter("defaultConfig {").substringBefore("buildTypes {")
        assertTrue(defaults.lineSequence().any { it.trim() == "versionCode = ${BuildConfig.VERSION_CODE}" })
        assertTrue(defaults.lineSequence().any { it.trim() == "versionName = \"${BuildConfig.VERSION_NAME}\"" })
        assertFalse("optimized must inherit the application version code", optimized.contains("versionCode"))
        assertFalse("optimized must inherit the application version name", optimized.contains("versionName ="))
        assertTrue("optimized packaging is gated by the strict signing check", build.contains("dependsOn(verifyOptimizedSigning)"))
        assertFalse(optimized.contains("getByName(\"debug\")"))
        assertTrue(build.contains("keys.isKeyEntry(alias)"))
        assertTrue(build.contains("if (!digest.equals(expected, ignoreCase = true))"))
        assertTrue(build.contains("gradleProperty(\"coda.optimized.sha256\")"))
        assertFalse(projectFile("gradle.properties").readText().contains("coda.optimized."))
    }

    @Test
    fun baselineProfileAndComposeDiagnosticsRemainConfigured() {
        val build = projectFile("app/build.gradle.kts").readText()
        val baseline = projectFile("app/src/main/baseline-prof.txt").readText()
        val stability = projectFile("app/compose_stability.conf").readText()

        assertTrue(build.contains("androidx.profileinstaller:profileinstaller:"))
        assertTrue(baseline.contains("MainActivity;->onCreate"))
        assertTrue(baseline.contains("CodaModel;->onFirstFrame"))
        assertTrue(build.contains("org.jetbrains.kotlin.plugin.compose"))
        assertTrue(build.contains("stabilityConfigurationFiles.add"))
        assertTrue(build.contains("coda.composeMetricsDir"))
        assertTrue(stability.contains("org.feoearth.coda.CodaModel"))
        assertTrue(build.contains("proguard-android-optimize.txt"))
    }

    @Test
    fun searchQueueAndPlaybackKeepTrackIdentityAndOnlyCountObservedOutput() = runBlocking {
        val first = Track("search-a", "第一首", "測試歌手")
        val second = Track("search-b", "第二首", "測試歌手")
        val search = AggregateSearch(
            scope = this,
            order = { listOf(MusicProvider.Netease) },
            fetch = { _, _, _, _ -> CatalogResults(tracks = listOf(first, second)) },
            grace = 0,
        )
        try {
            search.search("測試歌單", CatalogKind.Songs)
            withTimeout(2_000) {
                while (search.result("測試歌單", CatalogKind.Songs).data == null) delay(1)
            }
            val searched = requireNotNull(search.result("測試歌單", CatalogKind.Songs).data).tracks
            assertEquals(listOf("search-a", "search-b"), searched.map(Track::id))

            val queue = PlaybackQueue(
                generation = 3,
                slots = listOf(QueueSlot("slot-a", searched[0]), QueueSlot("slot-b", searched[1])),
                currentId = "slot-a",
            )
            val pendingMove = requireNotNull(queue.move(0, 1))
            val reordered = queue.updated(queue.preview(0, 1), current = "slot-a")
            assertEquals(listOf("slot-b", "slot-a"), reordered.slots.map(QueueSlot::id))
            assertEquals("slot-a", reordered.currentId)
            assertNull("a queued reorder from the old generation must not replay after mutation", reordered.indicesFor(pendingMove))

            PlaybackPerformance.startItem(searched[0].id, atMs = 100)
            PlaybackPerformance.onPlayRequested(atMs = 110)
            PlaybackPerformance.onSourceResolved(searched[0].id, atMs = 120)
            PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 120)
            PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 150)
            PlaybackPerformance.onPlaying(true, atMs = 160)
            assertNull("player-ready/playing is not evidence of rendered audio", PlaybackPerformance.snapshot().firstAudioMs)
            assertTrue(PlaybackPerformance.onAudioOutput(atMs = 175))

            PlaybackPerformance.startItem(searched[1].id, atMs = 200)
            PlaybackPerformance.onState(PlaybackPerformance.BufferState.Buffering, atMs = 200)
            PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = 220)
            PlaybackPerformance.onPlaying(true, atMs = 225)
            PlaybackPerformance.onAudioOutput(atMs = 235)
            val snapshot = PlaybackPerformance.snapshot()
            assertEquals(2, snapshot.items)
            assertEquals("search-b", searched[1].id)
            assertEquals(anonymousSourceLabel(searched[1].id), snapshot.itemId)
            assertEquals(searched.map { anonymousSourceLabel(it.id) }, snapshot.samples.map { it.id })
            assertTrue(snapshot.samples.none { sample -> searched.any { it.id == sample.id } })
            assertEquals(35L, snapshot.firstAudioMs)
            assertEquals(35L, snapshot.trackSwitchMs)
            assertEquals(listOf(65L, 35L), snapshot.samples.map { it.firstOutputMs })
        } finally {
            search.clear()
        }
    }

    @Test
    fun longPlaybackSessionRetainsBoundedSamplesAndSummarizesOnlyObservedOutputs() {
        repeat(300) { index ->
            val start = index * 10L
            PlaybackPerformance.startItem("track-$index", atMs = start)
            PlaybackPerformance.onState(PlaybackPerformance.BufferState.Ready, atMs = start + 1)
            PlaybackPerformance.onPlaying(true, atMs = start + 1)
            PlaybackPerformance.onAudioOutput(atMs = start + 2 + index % 5)
        }

        val snapshot = PlaybackPerformance.snapshot()
        assertEquals(300, snapshot.items)
        assertEquals("128 closed samples plus the current item are retained", 129, snapshot.samples.size)
        assertTrue(snapshot.samples.all { it.firstOutputMs != null })
        assertNotNull(snapshot.firstAudioP50Ms)
        assertNotNull(snapshot.firstAudioP95Ms)
        assertEquals(4L, snapshot.firstAudioP50Ms)
        assertEquals(6L, snapshot.firstAudioP95Ms)
    }
}
