// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LxPlaybackCacheTest {
    @Test fun sourceInvalidationPreventsAnInflightResultFromBeingReinserted() {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val source = "source-generation-${System.nanoTime()}"
        val stale = audio("stale")
        val fresh = audio("fresh")
        try {
            val producer = pool.submit<OfficialAudio> {
                LxPlaybackCache.share("$source|song|wy|128k", source) {
                    entered.countDown()
                    assertTrue(release.await(3, TimeUnit.SECONDS))
                    stale
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            LxPlaybackCache.invalidateSource(source)
            assertEquals(fresh, LxPlaybackCache.share("$source|song|wy|128k", source) { fresh })
            release.countDown()
            assertThrows(java.util.concurrent.ExecutionException::class.java) { producer.get(3, TimeUnit.SECONDS) }
            assertEquals(fresh, LxPlaybackCache.share("$source|song|wy|128k", source) { error("fresh entry was overwritten") })
        } finally {
            release.countDown()
            pool.shutdownNow()
            LxPlaybackCache.clear()
        }
    }

    @Test fun firstResolutionAndReadyCacheHitKeepTheSameResourceIdentity() {
        LxPlaybackCache.clear()
        val source = "resource-identity-${System.nanoTime()}"
        val key = "request-key-${System.nanoTime()}"
        val resolved = audio("same-resource")
        try {
            fun withStableId(value: OfficialAudio) = value.copy(
                fileId = value.fileId ?: customPlaybackResourceId(value.url),
            )
            val first = withStableId(LxPlaybackCache.share(key, source) { resolved })
            val hit = withStableId(LxPlaybackCache.share(key, source) { error("ready cache should hit") })
            assertEquals(first.url, hit.url)
            assertEquals(first.fileId, hit.fileId)
            assertTrue(first.fileId?.startsWith("lx:") == true)
        } finally {
            LxPlaybackCache.clear()
        }
    }

    @Test fun concurrentSubscribersMergeAcrossControlledStressRounds() {
        LxPlaybackCache.clear()
        val workerCount = 8
        val pool = Executors.newFixedThreadPool(workerCount)
        try {
            repeat(50) { round ->
                val key = "controlled-stress-$round-${System.nanoTime()}"
                val source = "controlled-stress-source-$round"
                val ready = CountDownLatch(workerCount)
                val start = CountDownLatch(1)
                val producerEntered = CountDownLatch(1)
                val releaseProducer = CountDownLatch(1)
                val loads = AtomicInteger()
                val expected = audio("controlled-stress-$round")
                val subscribers = (0 until workerCount).map {
                    pool.submit<OfficialAudio> {
                        ready.countDown()
                        assertTrue(start.await(3, TimeUnit.SECONDS))
                        LxPlaybackCache.share(key, source) {
                            loads.incrementAndGet()
                            producerEntered.countDown()
                            assertTrue(releaseProducer.await(5, TimeUnit.SECONDS))
                            expected
                        }
                    }
                }
                try {
                    assertTrue("round $round callers did not reach the barrier", ready.await(3, TimeUnit.SECONDS))
                    start.countDown()
                    assertTrue("round $round producer did not start", producerEntered.await(3, TimeUnit.SECONDS))
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (LxPlaybackCache.inFlightSubscriberCount(key) < workerCount && System.nanoTime() < deadline) {
                        Thread.yield()
                    }
                    assertEquals("round $round all subscribers must join before producer release",
                        workerCount, LxPlaybackCache.inFlightSubscriberCount(key))
                    releaseProducer.countDown()
                    subscribers.forEach { assertEquals(expected, it.get(5, TimeUnit.SECONDS)) }
                    assertEquals("round $round parser/load executions", 1, loads.get())
                } finally {
                    releaseProducer.countDown()
                }
            }
        } finally {
            pool.shutdownNow()
            LxPlaybackCache.clear()
        }
    }

    @Test fun cancellingOneSubscriberDoesNotCancelTheSharedProducerOrOtherResults() {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancellationHooks = AtomicInteger()
        val source = "subscriber-${System.nanoTime()}"
        val audio = audio("shared")
        val loads = AtomicInteger()
        val leaderResult = AtomicReference<OfficialAudio?>()
        val leaderFailure = AtomicReference<Throwable?>()
        val followerFailure = AtomicReference<Throwable?>()
        val leader = Thread {
            try {
                leaderResult.set(LxPlaybackCache.share(source, source) {
                    loads.incrementAndGet()
                    val unregister = LxRequestCancellation.track { cancellationHooks.incrementAndGet() }
                    try {
                        entered.countDown()
                        assertTrue(release.await(3, TimeUnit.SECONDS))
                        audio
                    } finally {
                        unregister()
                    }
                })
            } catch (error: Throwable) { leaderFailure.set(error) }
        }
        val follower = Thread {
            try { LxPlaybackCache.share(source, source) { error("follower must join existing work") } }
            catch (error: Throwable) { followerFailure.set(error) }
        }
        try {
            leader.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            follower.start()
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (follower.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < waitUntil) Thread.yield()
            assertTrue(follower.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
            follower.interrupt()
            follower.join(2_000)
            assertTrue(followerFailure.get() is LxQueryCancelled)
            assertEquals(0, cancellationHooks.get())
            release.countDown()
            leader.join(3_000)
            assertEquals(audio, leaderResult.get())
            assertEquals(null, leaderFailure.get())
            assertEquals(1, loads.get())
            assertEquals(audio, LxPlaybackCache.share(source, source) { error("completed result was not cached") })
        } finally {
            release.countDown()
            leader.join(1_000)
            follower.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun aPlaybackFollowerPromotesTheSharedProducerPriority() {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val key = "priority-upgrade-${System.nanoTime()}"
        val producerPriority = AtomicReference<LxRequestPriority?>()
        val audio = audio("priority-upgrade")
        val leaderFailure = AtomicReference<Throwable?>()
        val followerFailure = AtomicReference<Throwable?>()
        val leader = Thread {
            try {
                LxPlaybackCache.share(key, key, LxRequestPriority.Probe, producerPriority::set) {
                    entered.countDown()
                    assertTrue(release.await(3, TimeUnit.SECONDS))
                    audio
                }
            } catch (error: Throwable) { leaderFailure.set(error) }
        }
        val follower = Thread {
            try {
                LxPlaybackCache.share(key, key, LxRequestPriority.Playback, {}) {
                    error("follower must join existing producer")
                }
            } catch (error: Throwable) { followerFailure.set(error) }
        }
        try {
            leader.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            follower.start()
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (follower.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < waitUntil) Thread.yield()
            assertTrue(follower.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
            assertEquals(LxRequestPriority.Playback, producerPriority.get())
            release.countDown()
            leader.join(3_000)
            follower.join(3_000)
            assertEquals(null, leaderFailure.get())
            assertEquals(null, followerFailure.get())
        } finally {
            release.countDown()
            leader.join(1_000)
            follower.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun cancellingTheFirstSubscriberDoesNotCancelTheSharedProducer() {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val key = "first-subscriber-${System.nanoTime()}"
        val audio = audio("first-subscriber-shared")
        val loads = AtomicInteger()
        val leaderFailure = AtomicReference<Throwable?>()
        val followerResult = AtomicReference<OfficialAudio?>()
        val followerFailure = AtomicReference<Throwable?>()
        val leader = Thread {
            try {
                LxPlaybackCache.share(key, key) {
                    loads.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(3, TimeUnit.SECONDS))
                    audio
                }
            } catch (error: Throwable) { leaderFailure.set(error) }
        }
        val follower = Thread {
            try { followerResult.set(LxPlaybackCache.share(key, key) { error("follower must join producer") }) }
            catch (error: Throwable) { followerFailure.set(error) }
        }
        try {
            leader.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            follower.start()
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (follower.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < waitUntil) Thread.yield()
            assertTrue(follower.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
            leader.interrupt()
            leader.join(2_000)
            assertTrue(leaderFailure.get() is LxQueryCancelled)
            release.countDown()
            follower.join(3_000)
            assertEquals(audio, followerResult.get())
            assertEquals(null, followerFailure.get())
            assertEquals(1, loads.get())
        } finally {
            release.countDown()
            leader.join(1_000)
            follower.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun cancellingTheLastSubscriberStopsTheProducerAndAllowsAFreshRequest() {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val networkCancelled = CountDownLatch(1)
        val key = "last-subscriber-${System.nanoTime()}"
        val firstFailure = AtomicReference<Throwable?>()
        val loads = AtomicInteger()
        val first = Thread {
            try {
                LxPlaybackCache.share(key, key) {
                    loads.incrementAndGet()
                    val unregister = LxRequestCancellation.track(networkCancelled::countDown)
                    try {
                        entered.countDown()
                        CountDownLatch(1).await(5, TimeUnit.SECONDS)
                    } catch (cancelled: InterruptedException) {
                        interrupted.countDown()
                        throw cancelled
                    } finally {
                        unregister()
                    }
                    audio("must-not-finish")
                }
            } catch (error: Throwable) {
                firstFailure.set(error)
            }
        }
        try {
            first.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            first.interrupt()
            first.join(2_000)
            assertTrue(!first.isAlive)
            assertTrue(firstFailure.get() is LxQueryCancelled)
            assertTrue("network cancellation hook did not run", networkCancelled.await(2, TimeUnit.SECONDS))
            assertTrue("producer was not interrupted after its last subscriber left",
                interrupted.await(2, TimeUnit.SECONDS))

            val fresh = audio("fresh-after-cancel")
            assertEquals(fresh, LxPlaybackCache.share(key, key) {
                loads.incrementAndGet()
                fresh
            })
            assertEquals(2, loads.get())
        } finally {
            first.interrupt()
            first.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    @Test fun sourceInvalidationWakesSubscribersImmediately() {
        assertInvalidationWakesSubscribers(LxPlaybackCache::invalidateSource)
    }

    @Test fun clearingTheCacheWakesSubscribersImmediately() {
        assertInvalidationWakesSubscribers { LxPlaybackCache.clear() }
    }

    @Test fun readyEntriesExpireAndLeastRecentlyUsedEntriesAreEvicted() {
        val previousClock = LxPlaybackCache.clockMs
        var now = 1_000L
        LxPlaybackCache.clockMs = { now }
        LxPlaybackCache.clear()
        try {
            val loads = AtomicInteger()
            LxPlaybackCache.share("ttl") { loads.incrementAndGet(); audio("ttl-1") }
            now += 30_001
            LxPlaybackCache.share("ttl") { loads.incrementAndGet(); audio("ttl-2") }
            assertEquals(2, loads.get())

            val oldestKey = "capacity-oldest"
            LxPlaybackCache.share(oldestKey) { audio("oldest") }
            repeat(64) { index -> LxPlaybackCache.share("capacity-$index") { audio("entry-$index") } }
            val replacement = audio("replacement")
            assertEquals(replacement, LxPlaybackCache.share(oldestKey) { replacement })
        } finally {
            LxPlaybackCache.clear()
            LxPlaybackCache.clockMs = previousClock
        }
    }

    @Test fun expiredSignedUrlsAreNotReusedFromTheReadyCache() {
        LxPlaybackCache.clear()
        try {
            val key = "expired-${System.nanoTime()}"
            val old = OfficialAudio(URI("https://cdn.example/song?expires=1"), AudioQuality.Standard, verification = AudioVerification.Verified)
            val fresh = audio("new-url")
            assertEquals(old, LxPlaybackCache.share(key) { old })
            assertEquals(fresh, LxPlaybackCache.share(key) { fresh })
        } finally {
            LxPlaybackCache.clear()
        }
    }

    private fun assertInvalidationWakesSubscribers(invalidate: (String) -> Unit) {
        LxPlaybackCache.clear()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val source = "invalidate-${System.nanoTime()}"
        val leaderFailure = AtomicReference<Throwable?>()
        val followerFailure = AtomicReference<Throwable?>()
        val leader = Thread {
            try {
                LxPlaybackCache.share(source, source) {
                    entered.countDown()
                    assertTrue(release.await(3, TimeUnit.SECONDS))
                    audio("stale-invalidate")
                }
            } catch (error: Throwable) { leaderFailure.set(error) }
        }
        val follower = Thread {
            try { LxPlaybackCache.share(source, source) { error("follower must join the producer") } }
            catch (error: Throwable) { followerFailure.set(error) }
        }
        try {
            leader.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            follower.start()
            val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (follower.state !in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING) && System.nanoTime() < waitUntil) Thread.yield()
            assertTrue(follower.state in setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING))
            invalidate(source)
            follower.join(1_000)
            assertTrue(!follower.isAlive)
            assertTrue(followerFailure.get() is java.io.IOException)
            release.countDown()
            leader.join(2_000)
            assertTrue(!leader.isAlive)
            assertTrue(leaderFailure.get() is java.io.IOException)
        } finally {
            release.countDown()
            leader.join(1_000)
            follower.join(1_000)
            LxPlaybackCache.clear()
        }
    }

    private fun audio(path: String) = OfficialAudio(URI("https://cdn.example/$path.mp3"), AudioQuality.Standard,
        verification = AudioVerification.Verified, durationMs = 180_000)
}
