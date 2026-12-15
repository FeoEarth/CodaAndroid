package org.feoearth.coda

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Dynamic lookahead: the queue prefetcher re-evaluates its window while the current track plays, so
 * a lookup that failed, was cancelled or never ran is retried — without ever paying for a second
 * request for a window the scheduler already covers, without spending a retry on anything that was
 * not a real failed request, and without asking a failing source on every tick.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueuePrefetcherDynamicLookupTest {
    private val track = Track("qq:dynamic-lookup", "Dynamic", "Artist", duration = 180_000L)
    private val other = Track("qq:dynamic-other", "Other", "Artist", duration = 180_000L)
    private val preference = PlaybackPreference(
        AudioQuality.Standard, highest = false, sourceMode = PlaybackSourceMode.Official,
    )
    private val request = QueuePrefetchRequest("qq:current", listOf(track), preference)
    private val otherRequest = QueuePrefetchRequest("qq:current", listOf(other), preference)
    private val network = DownloadNetworkState(connected = true, metered = false)

    @After
    fun resetAudioCache() {
        StreamingAudioCache.resetForTests()
    }

    @Test
    fun aCoveredWindowIsNeverRequestedAgainByProgressTicks() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.incrementAndGet() }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            prefetcher.update(request)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            assertEquals(1, calls.get())
            // Progress ticks keep arriving for the rest of the track; coverage makes them free.
            repeat(10) {
                prefetcher.refreshSourceLookups(request, remainingMs = 120_000L)
                delay(20)
            }
            assertEquals(1, calls.get())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aWindowThatNeedsNoQueryNeverSpendsAFailureBudget() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.incrementAndGet() }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler, offlineDownloadOverride = { _, _ -> true })
        try {
            prefetcher.update(request)
            repeat(10) {
                prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
                delay(20)
            }
            assertEquals("A window that needs no query must never pay for one", 0, calls.get())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun lookaheadSkipsCurrentTrackAndPendingDownloadsUntilReleased() = runBlocking {
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.add(it) })
        val prefetcher = prefetcher(scope, scheduler)
        val window = request.copy(currentTrackId = other.id, upcoming = listOf(other, track))
        try {
            prefetcher.update(window.copy(pendingDownloadTrackIds = setOf(track.id)))
            delay(200)
            assertTrue(calls.isEmpty())
            prefetcher.refreshSourceLookups(window, remainingMs = 5_000L)
            withTimeout(5_000) { while (calls.isEmpty()) delay(5) }
            assertEquals(listOf(track.id), calls.toList())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun byteWarmingCannotBypassStartupGraceAndResolveAStaleWindow() = runBlocking {
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.add(it) })
        val prefetcher = prefetcher(scope, scheduler, sourceLookupDelayMs = 60_000L, allowBytes = true)
        try {
            prefetcher.update(request.copy(currentRemainingMs = 180_000L))
            delay(200)
            assertTrue(calls.isEmpty())
            prefetcher.update(otherRequest.copy(currentRemainingMs = 5_000L))
            withTimeout(5_000) { while (calls.isEmpty()) delay(5) }
            assertEquals(listOf(other.id), calls.toList())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun anInFlightLookupIsNeverPaidForTwice() = runBlocking {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing {
            calls.incrementAndGet()
            started.complete(Unit)
            runBlocking { release.await() }
        }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            prefetcher.update(request.copy(currentRemainingMs = 5_000L))
            withTimeout(5_000) { started.await() }
            // Progress ticks keep arriving while the request is still running.
            repeat(5) {
                prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
                delay(20)
            }
            release.complete(Unit)
            delay(300)
            assertEquals("An in-flight lookup must never be paid for twice", 1, calls.get())
        } finally {
            release.complete(Unit)
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aFailedWindowIsRetriedAndThenLeftAlone() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing {
            calls.incrementAndGet()
            throw TrackUnavailable("temporary lookup failure")
        }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            prefetcher.update(request)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            // Every tick may retry once the previous attempt settled, but only a bounded number of
            // times for one window: a source that keeps failing must not be asked on every tick.
            repeat(20) {
                prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
                delay(30)
            }
            val attempts = calls.get()
            assertTrue("expected retries beyond the first attempt, got $attempts", attempts > 1)
            assertTrue("expected a bounded number of attempts, got $attempts", attempts <= 4)
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun anExpiredResourceIsRefreshedWithoutSpendingTheFailureBudget() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // Every resolution carries a signature that only outlives the scheduler margin by a moment,
        // so a normal expiry — not a failure — is what makes the window need a new address.
        val scheduler = PlaybackResolutionScheduler(customRouting { origin, requested ->
            calls.incrementAndGet()
            ResolvedPlayback(
                origin,
                OfficialAudio(
                    url = URI("https://audio.example/dynamic.mp3?exp=${(System.currentTimeMillis() + 30_500L) / 1_000L}"),
                    quality = AudioQuality.Standard,
                    durationMs = origin.track.duration,
                    verification = AudioVerification.Verified,
                ),
                preference = requested,
            )
        }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            prefetcher.update(request)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            repeat(8) {
                prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
                delay(400)
            }
            assertTrue(
                "An expired address is a normal refresh and must not run out of retries, got ${calls.get()}",
                calls.get() > 4,
            )
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aLongTrackDoesNotResolveTheNextResourceTooEarly() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.incrementAndGet() }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            // Ten minutes of the current track are left: a short-lived address fetched now would
            // already be stale by the time the next track needs it.
            prefetcher.update(request.copy(currentRemainingMs = 600_000L))
            repeat(5) {
                prefetcher.refreshSourceLookups(request, remainingMs = 600_000L)
                delay(20)
            }
            // The old 32-second lookahead would already have started another race here,
            // even though a fast response cannot stay cached through the transition.
            prefetcher.refreshSourceLookups(request, remainingMs = PlaybackResolutionScheduler.MAX_REUSE_MS + 1_000L)
            delay(200)
            assertEquals("A long track must not pay for the next address too early", 0, calls.get())
            prefetcher.refreshSourceLookups(request, remainingMs = 20_000L)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            assertEquals(1, calls.get())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aWindowNeededSoonSkipsTheStartOfTrackGrace() = runBlocking {
        val calls = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.incrementAndGet() }, { emptyList() }, Job(), Dispatchers.IO)
        // The start-of-track grace is far longer than this test may wait.
        val prefetcher = prefetcher(scope, scheduler, sourceLookupDelayMs = 120_000L)
        try {
            prefetcher.update(request)
            delay(100)
            assertEquals(0, calls.get())
            // The current track is about to end, so the window is needed now.
            prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            assertEquals(1, calls.get())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aQueueChangeDropsTheWindowThatIsNoLongerNext() = runBlocking {
        val requested = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { requested += it }, { emptyList() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            // The first window is due in half a second, but the queue moves on before it runs.
            prefetcher.update(request.copy(currentRemainingMs = 22_500L))
            delay(50)
            prefetcher.update(otherRequest.copy(currentRemainingMs = 5_000L))
            withTimeout(5_000) { while (requested.isEmpty()) delay(5) }
            delay(1_500)
            assertEquals("Only the window that is still next may be looked up", listOf(other.id), requested)
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    @Test
    fun aSourceConfigurationChangeReplansTheWindow() = runBlocking {
        val calls = AtomicInteger()
        val sources = AtomicReference(listOf(source("source-a", "1")))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scheduler = PlaybackResolutionScheduler(routing { calls.incrementAndGet() }, { sources.get() }, Job(), Dispatchers.IO)
        val prefetcher = prefetcher(scope, scheduler)
        try {
            prefetcher.update(request)
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            assertEquals(1, calls.get())
            // A covered window stays free however many ticks arrive.
            repeat(5) {
                prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
                delay(20)
            }
            assertEquals(1, calls.get())
            // The source itself changed, so the prepared address no longer answers for it.
            sources.set(listOf(source("source-a", "2")))
            prefetcher.refreshSourceLookups(request, remainingMs = 5_000L)
            withTimeout(5_000) { while (calls.get() < 2) delay(5) }
            assertEquals(2, calls.get())
        } finally {
            prefetcher.cancel()
            scheduler.close()
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun source(id: String, version: String) = CustomAudioSource(
        id = id, name = id, importedFrom = null, enabled = true, version = version,
        capabilities = mapOf("tx" to listOf("flac24bit")),
    )

    private fun routing(resolve: (String) -> Unit) = customRouting { origin, requested ->
        resolve(origin.track.id)
        ResolvedPlayback(
            origin,
            OfficialAudio(
                url = URI("https://audio.example/dynamic.mp3"),
                quality = AudioQuality.Standard,
                durationMs = origin.track.duration,
                verification = AudioVerification.Verified,
            ),
            preference = requested,
        )
    }

    private fun customRouting(resolve: (PlaybackOrigin, PlaybackPreference) -> ResolvedPlayback) =
        fixtureRouting({ listOf(MusicProvider.QQ) }, { true }) { origin, requested, _ -> resolve(origin, requested) }

    private fun prefetcher(
        scope: CoroutineScope,
        scheduler: PlaybackResolutionScheduler,
        sourceLookupDelayMs: Long = 0L,
        offlineDownloadOverride: ((Track, PlaybackPreference) -> Boolean)? = null,
        allowBytes: Boolean = false,
    ): QueuePrefetcher {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("dynamic-lookup", Context.MODE_PRIVATE)
        preferences.edit().putBoolean("alternate-streams", true).commit()
        return QueuePrefetcher(
            context = context,
            scope = scope,
            preferences = preferences,
            audioCache = StreamingAudioCache.obtain(context),
            qishuiAudio = QishuiAudioCache(context.cacheDir),
            upstreamFactory = object : DataSource.Factory {
                override fun createDataSource(): DataSource = object : DataSource {
                    override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit
                    override fun open(dataSpec: DataSpec): Long = throw java.io.IOException("no bytes in this test")
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
                    override fun getUri(): android.net.Uri? = null
                    override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
                    override fun close() = Unit
                }
            },
            routing = routing { },
            prefetchAllowedOverride = { allowBytes },
            offlineDownloadOverride = offlineDownloadOverride ?: { _, _ -> false },
            scheduler = scheduler,
            networkStateOverride = { network },
            sourceLookupDelayMs = sourceLookupDelayMs,
            lookupRetryBaseMs = 0L,
        )
    }
}
