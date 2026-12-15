package org.feoearth.coda

import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackResolutionSchedulerTest {
    private val track = Track("1", "Song", "Artist", duration = 180_000)
    private val preference = PlaybackPreference(AudioQuality.Standard, highest = false, sourceMode = PlaybackSourceMode.Official)

    private fun audio(id: String = "1") = OfficialAudio(URI("https://audio.example/$id.mp3"), AudioQuality.Standard, durationMs = 180_000, verification = AudioVerification.Verified)

    @Test fun playbackReevaluatesAnEmptyPrefetchWithoutDuplicatingAudioRequests() = runBlocking {
        val catalog = MusicProvider.of("catalog-only")
        val original = track.copy(id = "catalog-only:1", album = "Album", sourceId = catalog.sourceId)
        val provider = MusicProvider.QQ
        val match = original.copy(id = "qq:2", sourceId = provider.sourceId)
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val routing = PlaybackRouting({ listOf(provider) }, { it == provider }, versions = PlaybackVersionIndex(),
            lacksAudio = { it == catalog }, lookup = { _, _ -> listOf(match) }, permits = { _, permission ->
                if (permission == "prefetch") {
                    entered.complete(Unit)
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    false
                } else true
            }) { origin, _, _ ->
            calls.incrementAndGet()
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.IO)
        try {
            val prefetch = async { runCatching {
                scheduler.resolve(original, preference, true, priority = ResolutionPriority.Prefetch)
            } }
            withTimeout(3_000) { entered.await() }
            val playback = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                scheduler.resolve(original, preference, true, priority = ResolutionPriority.Playback)
            }
            release.countDown()
            assertEquals(PlaybackRouteIssue.PrefetchRestricted,
                (prefetch.await().exceptionOrNull() as PlaybackResolutionFailure).routeIssue)
            assertEquals(provider, playback.await().origin.track.playbackProvider)
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            scheduler.close()
        }
    }

    @Test fun cancelledWaiterLeavesOneAtomicHandoff() = runBlocking {
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val abandoned = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch) }
            withTimeout(2_000) { while (calls.get() == 0) delay(1) }
            abandoned.cancel()
            val playback = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback) }
            gate.complete(Unit)
            val resolved = playback.await()
            assertEquals(1, calls.get())
            assertSame(resolved, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertEquals(1, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun completedLookupIsReusableByLaterPlaybackTakeovers() = runBlocking {
        // 先完成再接管: the lookup commits before any playback waiter arrives, so playback
        // takes the direct-cache-hit path; it must behave like joining in flight.
        val calls = AtomicInteger()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val prefetched = scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch)
            assertSame(prefetched, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertSame(prefetched, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertEquals(1, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun prefetchPriorityReachesOfficialResolverAndPromotesWhenPlaybackJoins() = runBlocking {
        val calls = AtomicInteger()
        val routeStarted = CountDownLatch(1)
        val gate = CompletableDeferred<Unit>()
        val priority = AtomicReference<LxRequestPriorityState?>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            priority.set(origin.sharedRequestPriority)
            routeStarted.countDown()
            runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val prefetch = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch) }
            withTimeout(2_000) { while (routeStarted.count > 0) delay(1) }
            assertEquals(LxRequestPriority.Probe, priority.get()?.current())

            val playback = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback) }
            withTimeout(2_000) { while (priority.get()?.current() != LxRequestPriority.Playback) delay(1) }
            gate.complete(Unit)

            assertSame(prefetch.await(), playback.await())
            assertEquals("the promoted playback joins the existing source query", 1, calls.get())
        } finally {
            gate.complete(Unit)
            scheduler.close()
        }
    }

    @Test fun multipleWaitersShareOneHandoffAndCache() = runBlocking {
        // 先接管再完成 with several waiters: Unconfined async joins each waiter eagerly,
        // so all three are registered before the gate opens.
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val prefetch = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch) }
            withTimeout(2_000) { while (calls.get() == 0) delay(1) }
            val first = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback) }
            val second = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback) }
            gate.complete(Unit)
            val resolved = first.await()
            assertSame(resolved, prefetch.await())
            assertSame(resolved, second.await())
            assertSame(resolved, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertEquals(1, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun cancelledWaiterThenCompletedLookupIsTakenOverFromCache() = runBlocking {
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val abandoned = async { scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch) }
            withTimeout(2_000) { while (calls.get() == 0) delay(1) }
            abandoned.cancel()
            gate.complete(Unit)
            // Whichever side of the commit this takeover lands on, the next one must reuse it.
            val resolved = scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback)
            assertSame(resolved, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertEquals(1, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun failedResourceIsPreciselyInvalidatedAndNotReused() = runBlocking {
        val calls = AtomicInteger()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            ResolvedPlayback(origin, audio(calls.incrementAndGet().toString()))
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val failed = scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback)
            assertTrue(scheduler.invalidate(track, preference, true, failed = failed))
            val replacement = scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback)
            assertNotSame(failed, replacement)
            assertEquals(2, calls.get())
            // A late failure report for the old instance must not evict its replacement,
            // and recovery must keep reusing the replacement instead of re-querying.
            assertFalse(scheduler.invalidate(track, preference, true, failed = failed))
            assertSame(replacement, scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback))
            assertEquals(2, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun aggregateModeUsesAnIsolatedLookupKey() = runBlocking {
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            scheduler.resolve(track, preference, true, aggregate = true, priority = ResolutionPriority.Prefetch)
            assertTrue(scheduler.covers(track, preference, true, aggregate = true))
            assertFalse(scheduler.covers(track, preference, true, aggregate = false))
        } finally { scheduler.close() }
    }

    @Test fun playbackPromotesSharedUnderlyingPriority() = runBlocking {
        val source = CustomAudioSource("script", "Source", null, true)
        val priority = AtomicReference<LxRequestPriorityState>()
        val initial = AtomicReference<LxRequestPriority>()
        val gate = CompletableDeferred<Unit>()
        val customPreference = preference.copy(sourceMode = PlaybackSourceMode.ThirdParty)
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }, customSources = { listOf(source) }) { origin, _, _ ->
            initial.set(origin.requestPriority)
            priority.set(origin.sharedRequestPriority)
            runBlocking { gate.await() }
            ResolvedPlayback(origin, OfficialAudio(
                URI("https://audio.example/custom.mp3"), AudioQuality.Standard, durationMs = track.duration,
                sourceId = "script", sourcePlatform = "wy", matchedTrackId = "matched", sourceRevision = "1", verification = AudioVerification.Verified
            ))
        }
        val scheduler = PlaybackResolutionScheduler(routing, { listOf(source) }, Job(), Dispatchers.Unconfined)
        try {
            async { scheduler.resolve(track, customPreference, true, priority = ResolutionPriority.Prefetch) }
            while (priority.get() == null) delay(1)
            assertEquals(LxRequestPriority.Probe, initial.get())
            val playback = async { scheduler.resolve(track, customPreference, true, priority = ResolutionPriority.Playback) }
            while (priority.get()?.current() != LxRequestPriority.Playback) delay(1)
            assertEquals(LxRequestPriority.Playback, priority.get().current())
            gate.complete(Unit)
            assertTrue(playback.await().audio.verified)
        } finally { scheduler.close() }
    }

    @Test fun staleCancellationHookDoesNotBlockPlaybackTakeoverOrRepeatLookup() = runBlocking {
        val calls = AtomicInteger()
        val routeStarted = CountDownLatch(1)
        val gate = CompletableDeferred<Unit>()
        val staleCheck = CountDownLatch(1)
        val allowCancel = CountDownLatch(1)
        val priority = AtomicReference<LxRequestPriorityState>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            priority.set(origin.sharedRequestPriority)
            routeStarted.countDown()
            runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        lateinit var scheduler: PlaybackResolutionScheduler
        scheduler = PlaybackResolutionScheduler(
            routing, { emptyList() }, Job(), Dispatchers.IO,
            staleDelayMs = 0,
            beforeStaleCancel = {
                staleCheck.countDown()
                assertTrue("stale hooks must not run under the scheduler monitor", !Thread.holdsLock(scheduler))
                assertTrue(allowCancel.await(5, TimeUnit.SECONDS))
            },
        )
        val playbackResult = CompletableDeferred<ResolvedPlayback>()
        var playbackThread: Thread? = null
        try {
            val abandoned = async(Dispatchers.IO) {
                scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch)
            }
            assertTrue(routeStarted.await(2, TimeUnit.SECONDS))
            abandoned.cancel()
            assertTrue(staleCheck.await(2, TimeUnit.SECONDS))

            val attempting = CountDownLatch(1)
            val thread = thread(name = "playback-takeover-race") {
                attempting.countDown()
                try {
                    playbackResult.complete(runBlocking {
                        scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback)
                    })
                } catch (error: Throwable) {
                    playbackResult.completeExceptionally(error)
                }
            }
            playbackThread = thread
            assertTrue(attempting.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { while (priority.get()?.current() != LxRequestPriority.Playback) delay(1) }
            assertEquals("Playback must join and promote the existing query", 1, calls.get())
            allowCancel.countDown()
            gate.complete(Unit)
            assertTrue(withTimeout(2_000) { playbackResult.await() }.audio.verified)
            assertEquals("Taking over an in-flight lookup must not issue a second request", 1, calls.get())
        } finally {
            allowCancel.countDown()
            gate.complete(Unit)
            playbackResult.cancel()
            scheduler.close()
            playbackThread?.join(2_000)
        }
    }

    @Test fun failedPrefetchIsRetriedByPlayback() = runBlocking {
        val calls = AtomicInteger()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            if (calls.incrementAndGet() == 1) throw TrackUnavailable("temporary lookup failure")
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.IO)
        try {
            assertTrue(runCatching {
                scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch)
            }.exceptionOrNull() is PlaybackResolutionFailure)
            assertFalse(scheduler.covers(track, preference, true))
            assertTrue(scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback).audio.verified)
            assertEquals(2, calls.get())
        } finally { scheduler.close() }
    }

    @Test fun cancelledLookupCanBeExecutedAgain() = runBlocking {
        val calls = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            if (calls.incrementAndGet() == 1) runBlocking { gate.await() }
            ResolvedPlayback(origin, audio())
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.IO)
        try {
            val abandoned = async(Dispatchers.IO) {
                scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch)
            }
            withTimeout(2_000) { while (calls.get() == 0) delay(1) }
            abandoned.cancel()
            delay(800)
            val replacement = async(Dispatchers.IO) {
                scheduler.resolve(track, preference, true, priority = ResolutionPriority.Playback)
            }
            withTimeout(2_000) { while (calls.get() < 2) delay(1) }
            gate.complete(Unit)
            assertTrue(replacement.await().audio.verified)
            assertEquals(2, calls.get())
        } finally {
            gate.complete(Unit)
            scheduler.close()
        }
    }

    @Test fun aggregateSourceAndBytePrefetchShareResource() = runBlocking {
        val calls = AtomicInteger()
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            calls.incrementAndGet()
            ResolvedPlayback(origin, audio())
        }
        val request = QueuePrefetchRequest("current", listOf(track), preference, aggregateIntents = listOf(true))
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val source = scheduler.resolve(track, preference, true,
                aggregate = request.aggregateFor(track), priority = ResolutionPriority.Prefetch)
            val bytes = scheduler.resolve(track, preference, true,
                aggregate = request.aggregateFor(track), priority = ResolutionPriority.Prefetch)
            assertSame(source, bytes)
            assertEquals(1, calls.get())
            assertFalse(request.sameWindowAs(request.copy(aggregateIntents = listOf(false))))
        } finally { scheduler.close() }
    }

    @Test fun declaredExpiryBoundsCache() = runBlocking {
        val routing = fixtureRouting({ listOf(MusicProvider.Netease) }, { true }) { origin, _, _ ->
            ResolvedPlayback(origin, audio().copy(expiresAtMs = System.currentTimeMillis() - 1))
        }
        val scheduler = PlaybackResolutionScheduler(routing, { emptyList() }, Job(), Dispatchers.Unconfined)
        try {
            val resolved = scheduler.resolve(track, preference, true, priority = ResolutionPriority.Prefetch)
            assertFalse(resolved.reusable())
            assertFalse(scheduler.covers(track, preference, true))
        } finally { scheduler.close() }
    }

    /** An uninspected resource of a source that already proved its claim for this tier. */
    private fun declaredAudio(matchedTrackId: String) = OfficialAudio(
        url = URI("https://audio.example/declared.flac"), quality = AudioQuality.HiRes,
        declaredQuality = AudioQuality.HiRes, verification = AudioVerification.Declared,
        sourceId = "script", sourcePlatform = "tx", matchedTrackId = matchedTrackId, sourceRevision = "1",
        requestedToken = "flac24bit", requestedQuality = AudioQuality.HiRes,
        resourceIdentity = "declared-resource",
    )

    /** What the player read from the media; the raw format keeps the entry reusable without a codec. */
    private fun mediaEvidence(durationMs: Long) = PlaybackMediaEvidence(
        quality = AudioQuality.HiRes, mime = "audio/raw", sampleRate = 96_000, bitsPerSample = 24,
        channels = 2, bitrate = 1_200_000, measuredDurationMs = durationMs,
    )

    @Test fun aConfirmationOnlyReachesTheEntryOfTheRequestThatProducedIt() = runBlocking {
        AudioClaimTrust.reset()
        repeat(3) { index ->
            AudioClaimTrust.observe("script", AudioQuality.HiRes, AudioQuality.HiRes, "1", "tx", evidence = "recording-$index")
        }
        val source = CustomAudioSource("script", "Source", null, true)
        val declaredTrack = Track("qq:declared-confirm", "Song", "Artist", duration = 180_000)
        val declaredPreference = PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
        )
        val calls = AtomicInteger()
        val routing = fixtureRouting(
            { listOf(MusicProvider.QQ) }, { true }, customSources = { listOf(source) },
        ) { origin, requested, _ ->
            calls.incrementAndGet()
            ResolvedPlayback(origin, declaredAudio(declaredTrack.id), preference = requested)
        }
        val scheduler = PlaybackResolutionScheduler(routing, { listOf(source) }, Job(), Dispatchers.Unconfined)
        try {
            val request = ResolutionRequest(
                declaredTrack, declaredPreference, alternates = true, aggregate = false,
                verification = AudioVerificationPolicy.Fast,
            )
            val observed = scheduler.resolve(
                declaredTrack, declaredPreference, true, priority = ResolutionPriority.Playback,
                verification = AudioVerificationPolicy.Fast,
            )
            assertFalse("The entry starts uninspected", observed.audio.verified)
            val confirmed = observed.copy(
                audio = requireNotNull(observed.audio.confirmedBy(mediaEvidence(declaredTrack.duration))),
            )

            assertFalse("Without the request that produced it nothing may be written back",
                scheduler.confirm(observed, confirmed, null))
            assertFalse("Another request configuration has its own entry",
                scheduler.confirm(observed, confirmed, request.copy(alternates = false)))
            assertFalse(scheduler.confirm(observed, confirmed, request.copy(aggregate = true)))
            assertFalse(scheduler.confirm(observed, confirmed, request.copy(verification = AudioVerificationPolicy.Strict)))
            assertFalse(scheduler.confirm(observed, confirmed,
                request.copy(preference = declaredPreference.copy(quality = AudioQuality.Lossless))))
            // A song id and an address alone never justify replacing a resource.
            assertFalse(scheduler.confirm(
                observed.copy(audio = observed.audio.copy(resourceIdentity = "another-resource")), confirmed, request))
            assertFalse(scheduler.confirm(
                observed.copy(audio = observed.audio.copy(requestedToken = "flac")), confirmed, request))
            assertFalse(scheduler.confirm(
                observed.copy(audio = observed.audio.copy(sourceId = "another-script")), confirmed, request))
            assertFalse(scheduler.confirm(
                observed.copy(accountRevision = PlaybackAccount("another-account", "another-fingerprint")),
                confirmed, request))
            assertFalse("None of those may have touched the entry", scheduler.resolve(
                declaredTrack, declaredPreference, true, priority = ResolutionPriority.Playback,
                verification = AudioVerificationPolicy.Fast,
            ).audio.verified)
            assertEquals(1, calls.get())

            assertTrue("The request that produced the entry receives the confirmation",
                scheduler.confirm(observed, confirmed, request))
            val reused = scheduler.resolve(
                declaredTrack, declaredPreference, true, priority = ResolutionPriority.Playback,
                verification = AudioVerificationPolicy.Fast,
            )
            assertTrue("Only the confirmed media is written onto that entry", reused.audio.verified)
            assertEquals("A confirmed entry costs no other source request", 1, calls.get())
        } finally {
            scheduler.close()
            AudioClaimTrust.reset()
        }
    }

    @Test fun anInspectedEntryIsNeverRewrittenByAConfirmation() = runBlocking {
        val source = CustomAudioSource("script", "Source", null, true)
        val declaredTrack = Track("qq:inspected-confirm", "Song", "Artist", duration = 180_000)
        val declaredPreference = PlaybackPreference(
            AudioQuality.HiRes, highest = false, sourceMode = PlaybackSourceMode.ThirdParty,
        )
        val calls = AtomicInteger()
        val routing = fixtureRouting(
            { listOf(MusicProvider.QQ) }, { true }, customSources = { listOf(source) },
        ) { origin, requested, _ ->
            calls.incrementAndGet()
            ResolvedPlayback(
                origin,
                declaredAudio(declaredTrack.id).copy(
                    verification = AudioVerification.Verified, durationMs = declaredTrack.duration,
                    durationEvidence = AudioHeader.DurationEvidence.Actual,
                ),
                preference = requested,
            )
        }
        val scheduler = PlaybackResolutionScheduler(routing, { listOf(source) }, Job(), Dispatchers.Unconfined)
        try {
            val observed = scheduler.resolve(
                declaredTrack, declaredPreference, true, priority = ResolutionPriority.Playback,
                verification = AudioVerificationPolicy.Strict,
            )
            assertTrue(observed.audio.verified)
            val request = ResolutionRequest(
                declaredTrack, declaredPreference, alternates = true, aggregate = false,
                verification = AudioVerificationPolicy.Strict,
            )
            assertFalse("An entry that was already inspected is never rewritten", scheduler.confirm(
                observed, observed.copy(audio = observed.audio.copy(quality = AudioQuality.Standard)), request,
            ))
            val reused = scheduler.resolve(
                declaredTrack, declaredPreference, true, priority = ResolutionPriority.Playback,
                verification = AudioVerificationPolicy.Strict,
            )
            assertEquals(AudioQuality.HiRes, reused.audio.quality)
            assertEquals(1, calls.get())
        } finally { scheduler.close() }
    }
}
