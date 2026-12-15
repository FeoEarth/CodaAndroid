// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.util.UnstableApi
import java.net.URI
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixPrefetchTest {
    @Test fun originalDefaultsLegacyOptionsAndIndependentVolume() {
        val app = RuntimeEnvironment.getApplication()
        val prefs = app.getSharedPreferences("mix-migration", 0)
        assertEquals(MixOptions(MixMethod.Smart, 8, 4, true, 5.0, true, true, 42,
            MixFallback.Crossfade, MixCurve.Power, 8, 90), MixOptions.read(prefs))
        prefs.edit().putBoolean(MIX_ENABLED, true).putBoolean(MIX_NORMALIZE, true)
            .putBoolean("automix.transitions", false).putBoolean("automix.order.active", true)
            .putInt("automix.limit", 7).putInt(MIX_CONFIDENCE, 55).putInt(MIX_BARS, 2)
            .putInt(MIX_EARLY, 1).putInt(MIX_PRELOAD, 189).putInt(MIX_DURATION, 1).commit()
        MixOptions.migrate(prefs)
        assertFalse(prefs.contains("automix.order.active"))
        assertFalse(prefs.contains("automix.limit"))
        assertFalse(prefs.getBoolean(MIX_ENABLED, true))
        assertTrue(prefs.getBoolean(MIX_NORMALIZE, false))
        assertEquals(MixOptions(maxPercent = 7.0, confidence = 56, preload = 180, fixedDuration = 3),
            MixOptions.read(prefs))
        prefs.edit().also { editor -> MixOptions.keys.forEach(editor::remove) }.commit()
        assertEquals(MixOptions(), MixOptions.read(prefs))
        assertTrue(prefs.getBoolean(MIX_NORMALIZE, false))
    }

    @Test fun oversizedVerifiedNextGetsOneBoundedPrefixAndNeverBecomesACompleteHit() = runBlocking {
        StreamingAudioCache.resetForTests()
        val context = RuntimeEnvironment.getApplication()
        val prefs = Library(context).preferences
        prefs.edit().clear().putBoolean(MIX_ENABLED, true).putBoolean(MIX_ONLINE, true)
            .putBoolean("automatic-audio-cache", false).putInt("audio-cache-megabytes", 100)
            .putBoolean("enable-audio-cache", true).commit()
        val cache = StreamingAudioCache.obtain(context).also { it.clear() }
        assertEquals(100_000_000L, cache.effectiveBudgetBytes())
        val next = Track("912345", "Hi-Res", "Test", duration = 240_000L)
        val request = QueuePrefetchRequest("current", listOf(next),
            PlaybackPreference(AudioQuality.HiRes, false, sourceMode = PlaybackSourceMode.Official))
        val routing = fixtureRouting(platformOrder = { listOf(MusicProvider.Netease) }, usable = { true }) { origin, pref, _ ->
            ResolvedPlayback(origin, OfficialAudio(URI("https://fixture.invalid/music.flac"),
                AudioQuality.HiRes, bytes = 96L * 1024 * 1024, verification = AudioVerification.Verified,
                fileId = "hires", durationMs = next.duration, durationEvidence = AudioHeader.DurationEvidence.Actual),
                preference = pref)
        }
        val size = 4 * 1024 * 1024
        val upstream = RecordingUpstream(ByteArray(size + 1))
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefetcher = QueuePrefetcher(context, worker, prefs, cache, QishuiAudioCache(context.cacheDir),
            upstream, routing, prefetchAllowedOverride = { true }, offlineDownloadOverride = { _, _ -> false })
        try {
            MixMonitor.enabled = true
            prefetcher.update(request)
            val key = withTimeout(8000) {
                while (upstream.opens.isEmpty() || upstream.bytesRead < size) delay(10)
                val key = requireNotNull(upstream.opens.single().key)
                while (cache.prefixBytes(key) < size) delay(10)
                key
            }
            assertEquals(size.toLong(), upstream.opens.single().length)
            assertEquals(size.toLong(), upstream.bytesRead)
            assertFalse(cache.isCompletelyCached(key))
            assertNull(cache.analysisBytes(key))
        } finally {
            MixMonitor.enabled = false
            prefetcher.cancel()
            worker.coroutineContext[Job]?.cancelAndJoin()
            StreamingAudioCache.resetForTests()
        }
    }
}
