// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.URI
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The lookahead window for a resource playback can read piecewise.
 *
 * Such a resource needs no download to start playing, but the window still downloads it once so a
 * later replay is free. That download is real network traffic, so it has to stay inside the bytes
 * the window granted and stop with the window — a Hi-Res file is far larger than a prefetch window.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@OptIn(UnstableApi::class)
class QueuePrefetcherQishuiStreamTest {
    @Before
    fun resetAudioCacheBeforeTest() {
        StreamingAudioCache.resetForTests()
    }

    @After
    fun resetAudioCacheAfterTest() {
        StreamingAudioCache.resetForTests()
    }

    @Test
    fun aStreamableResourceLargerThanTheWindowStopsTheWindowWithoutDownloading() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val suffix = UUID.randomUUID()
        val first = Track("qishui:stream-window-first-$suffix", "First", "Test artist", duration = 2_000L)
        val second = Track("qishui:stream-window-second-$suffix", "Second", "Test artist", duration = 2_000L)
        val preference = PlaybackPreference(AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.Automatic)
        val requestPreferences = context.getSharedPreferences("prefetch-stream-$suffix", Context.MODE_PRIVATE)
        requestPreferences.edit().putBoolean("alternate-streams", true).commit()

        val resolved = CopyOnWriteArrayList<String>()
        val firstResolved = CompletableDeferred<Unit>()
        val secondResolved = CompletableDeferred<Unit>()
        val routing = fixtureRouting(
            platformOrder = { listOf(MusicProvider.Qishui) },
            usable = { true },
            customSources = { emptyList() },
        ) { origin, requested, _ ->
            val track = origin.track
            resolved += track.id
            (if (track.id == first.id) firstResolved else secondResolved).complete(Unit)
            ResolvedPlayback(
                origin = origin.copy(verifiedQuality = AudioQuality.HiRes),
                audio = OfficialAudio(
                    url = URI("$QISHUI_STREAM_SCHEME://stream/${track.id}"),
                    quality = AudioQuality.HiRes,
                    bytes = 96L * 1024 * 1024,
                    verification = AudioVerification.Verified,
                    fileId = "fixture-${track.id}",
                    durationMs = track.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                ),
                preference = requested,
            )
        }

        val upstream = RecordingUpstream(ByteArray(0))
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val prefetcher = QueuePrefetcher(
            context = context,
            scope = workerScope,
            preferences = requestPreferences,
            audioCache = StreamingAudioCache.obtain(context),
            qishuiAudio = QishuiAudioCache(context.cacheDir),
            upstreamFactory = upstream,
            routing = routing,
            limits = QueuePrefetchLimits(maxTracks = 2, maxWindowBytes = 32L * 1024 * 1024),
            prefetchAllowedOverride = { true },
            offlineDownloadOverride = { _, _ -> false },
        )
        try {
            prefetcher.update(
                QueuePrefetchRequest(
                    currentTrackId = "current-$suffix",
                    upcoming = listOf(first, second),
                    preference = preference,
                ),
            )

            withTimeout(20_000) { firstResolved.await() }
            assertNull(
                "a resource the window cannot afford must stop the window instead of downloading",
                withTimeoutOrNull(2_000) { secondResolved.await() },
            )
            assertEquals(listOf(first.id), resolved.toList())
            assertTrue("a streamable resource must never be fetched through the byte prefetcher", upstream.opens.isEmpty())
        } finally {
            prefetcher.cancel()
            workerScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }
}
