// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.URI
import java.util.Collections
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LxRequestSchedulerTest {
    @Test fun concurrentWorkNeverExceedsConfiguredLimit() {
        val scheduler = LxPriorityRequestScheduler(2)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(6)
        val failure = AtomicReference<Throwable?>()
        val tasks = (0 until 6).map {
            scheduler.submit(LxRequestPriority.Measure, {
                val now = active.incrementAndGet()
                maximum.updateAndGet { old -> maxOf(old, now) }
                entered.countDown()
                try {
                    release.await(3, TimeUnit.SECONDS)
                } finally {
                    active.decrementAndGet()
                }
                it
            }) { result ->
                result.exceptionOrNull()?.let { error -> failure.compareAndSet(null, error) }
                completed.countDown()
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(2, maximum.get())
        } finally {
            release.countDown()
        }
        assertTrue(completed.await(3, TimeUnit.SECONDS))
        tasks.forEach { it.get(1, TimeUnit.SECONDS) }
        assertEquals(null, failure.get())
        assertEquals(2, maximum.get())
    }

    @Test fun playbackWinsBeforeQueuedMeasurementAndBackgroundRequests() {
        val scheduler = LxPriorityRequestScheduler(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val holder = scheduler.submit(LxRequestPriority.Initialize, {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            "holder"
        })
        val probe = scheduler.submit(LxRequestPriority.Probe, { order += "probe"; "probe" })
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            waitForQueue(scheduler, 1)
            val playback = scheduler.submit(LxRequestPriority.Playback, { order += "playback"; "playback" })
            waitForQueue(scheduler, 2)
            release.countDown()
            holder.get(2, TimeUnit.SECONDS)
            assertEquals("playback", playback.get(2, TimeUnit.SECONDS))
            assertEquals("probe", probe.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("playback", "probe"), order.toList())
        } finally {
            release.countDown()
        }
    }

    @Test fun aLaterPlaybackSubscriberPromotesItsSharedQueuedTask() {
        val scheduler = LxPriorityRequestScheduler(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val holder = scheduler.submit(LxRequestPriority.Initialize, {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            "holder"
        })
        val measured = scheduler.submit(LxRequestPriority.Measure, { order += "shared"; "shared" })
        val probe = scheduler.submit(LxRequestPriority.Probe, { order += "probe"; "probe" })
        val priority = LxRequestPriorityState(LxRequestPriority.Measure, scheduler::promote)
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            waitForQueue(scheduler, 2)
            priority.register(measured)
            priority.promote(LxRequestPriority.Playback)
            release.countDown()
            holder.get(2, TimeUnit.SECONDS)
            assertEquals("shared", measured.get(2, TimeUnit.SECONDS))
            assertEquals("probe", probe.get(2, TimeUnit.SECONDS))
            assertEquals(listOf("shared", "probe"), order.toList())
        } finally {
            release.countDown()
        }
    }

    @Test fun cancellingAQueuedRequestRemovesItWithoutBlockingTheNextOne() {
        val scheduler = LxPriorityRequestScheduler(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val ran = AtomicInteger()
        val holder = scheduler.submit(LxRequestPriority.Playback, {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            "holder"
        })
        val queued = scheduler.submit(LxRequestPriority.Probe, { ran.incrementAndGet() })
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            waitForQueue(scheduler, 1)
            assertTrue(scheduler.cancel(queued))
            assertTrue(queued.isCancelled)
            assertEquals(0, scheduler.queuedCount())
        } finally {
            release.countDown()
        }
        holder.get(2, TimeUnit.SECONDS)
        try {
            queued.get(1, TimeUnit.SECONDS)
        } catch (_: CancellationException) {
        }
        assertEquals(0, ran.get())
    }

    @Test fun cancellingOneSharedSubscriberLeavesTheOtherRequestAlive() {
        val scheduler = LxPriorityRequestScheduler(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val callbacks = CountDownLatch(2)
        val calls = AtomicInteger()
        val producerCancels = AtomicInteger()
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        val block: () -> String = {
            calls.incrementAndGet()
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            "shared"
        }
        val first = scheduler.submitCoalesced("same-request", LxRequestPriority.Probe,
            deadlineNs, onNoSubscribers = { producerCancels.incrementAndGet() },
            block = block) { callbacks.countDown() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val second = scheduler.submitCoalesced("same-request", LxRequestPriority.Playback,
                deadlineNs, onNoSubscribers = { producerCancels.incrementAndGet() },
                block = { error("joined request must not run twice") }) {
                callbacks.countDown()
            }
            assertTrue(first.cancel(true))
            assertTrue(first.isCancelled)
            assertEquals(0, producerCancels.get())
            release.countDown()
            assertEquals("shared", second.get(2, TimeUnit.SECONDS))
            assertTrue(callbacks.await(2, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
            assertEquals(0, producerCancels.get())
        } finally {
            release.countDown()
        }
    }

    @Test fun simultaneousSubscribersMergeAcrossControlledStressRounds() {
        val scheduler = LxPriorityRequestScheduler(4)
        val workerCount = 8
        val callers = Executors.newFixedThreadPool(workerCount)
        try {
            repeat(50) { round ->
                val key = "controlled-stress-$round-${System.nanoTime()}"
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                val ready = CountDownLatch(workerCount)
                val start = CountDownLatch(1)
                val producerEntered = CountDownLatch(1)
                val releaseProducer = CountDownLatch(1)
                val transportRequests = AtomicInteger()
                val subscribers = (0 until workerCount).map {
                    callers.submit<String> {
                        ready.countDown()
                        assertTrue(start.await(3, TimeUnit.SECONDS))
                        scheduler.submitCoalesced(key, LxRequestPriority.Playback, deadline, maxAttempts = 1, block = {
                            transportRequests.incrementAndGet()
                            producerEntered.countDown()
                            assertTrue(releaseProducer.await(5, TimeUnit.SECONDS))
                            "shared"
                        }).get(5, TimeUnit.SECONDS)
                    }
                }
                try {
                    assertTrue("round $round callers did not reach the barrier", ready.await(3, TimeUnit.SECONDS))
                    start.countDown()
                    assertTrue("round $round execution did not start", producerEntered.await(3, TimeUnit.SECONDS))
                    val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                    while (scheduler.inFlightSubscriberCount(key, deadline, 1) < workerCount && System.nanoTime() < waitUntil) {
                        Thread.yield()
                    }
                    assertEquals("round $round all subscribers must join before producer release",
                        workerCount, scheduler.inFlightSubscriberCount(key, deadline, 1))
                    releaseProducer.countDown()
                    subscribers.forEach { assertEquals("shared", it.get(5, TimeUnit.SECONDS)) }
                    assertEquals("round $round actual transport work", 1, transportRequests.get())
                } finally {
                    releaseProducer.countDown()
                }
            }
        } finally {
            callers.shutdownNow()
        }
    }

    @Test fun identicalKeysWithDifferentDeadlinesOrRetryBudgetsDoNotShareExecutions() {
        val scheduler = LxPriorityRequestScheduler(3)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        val first = scheduler.submitCoalesced("same-key", LxRequestPriority.Playback, deadlineNs,
            maxAttempts = 1, block = {
                calls.incrementAndGet()
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                "first"
            })
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val differentDeadline = scheduler.submitCoalesced("same-key", LxRequestPriority.Playback,
                deadlineNs + 1L, maxAttempts = 1, block = { calls.incrementAndGet(); "deadline" })
            val differentBudget = scheduler.submitCoalesced("same-key", LxRequestPriority.Playback,
                deadlineNs, maxAttempts = 2, block = { calls.incrementAndGet(); "budget" })
            assertEquals("deadline", differentDeadline.get(2, TimeUnit.SECONDS))
            assertEquals("budget", differentBudget.get(2, TimeUnit.SECONDS))
            release.countDown()
            assertEquals("first", first.get(2, TimeUnit.SECONDS))
            assertEquals(3, calls.get())
        } finally {
            release.countDown()
        }
    }

    @Test fun theLastCancelledSubscriberStopsItsRunningProducer() {
        val scheduler = LxPriorityRequestScheduler(1)
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val request = scheduler.submitCoalesced("cancel-running", LxRequestPriority.Playback,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(3), onNoSubscribers = { stopped.countDown() }, block = {
                entered.countDown()
                try {
                    CountDownLatch(1).await(3, TimeUnit.SECONDS)
                    "unexpected"
                } catch (error: InterruptedException) {
                    interrupted.countDown()
                    throw error
                }
            })
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue(request.cancel(true))
        assertTrue(stopped.await(2, TimeUnit.SECONDS))
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertTrue(request.isCancelled)
    }

    @Test fun retryBackoffDoesNotOccupyAWorkerAndTemporaryNetworkFailuresRecover() {
        val scheduler = LxPriorityRequestScheduler(1)
        val firstAttempt = CountDownLatch(1)
        val order = Collections.synchronizedList(mutableListOf<String>())
        val attempts = AtomicInteger()
        val retry = scheduler.submitCoalesced("transient", LxRequestPriority.Probe,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(3), block = {
                val attempt = attempts.incrementAndGet()
                order += "retry$attempt"
                if (attempt == 1) {
                    firstAttempt.countDown()
                    throw ConnectException("temporary connection failure")
                }
                "recovered"
            })
        assertTrue(firstAttempt.await(2, TimeUnit.SECONDS))
        val playback = scheduler.submit(LxRequestPriority.Playback, { order += "playback"; "playback" })
        assertEquals("playback", playback.get(1, TimeUnit.SECONDS))
        assertEquals("recovered", retry.get(2, TimeUnit.SECONDS))
        assertEquals(listOf("retry1", "playback", "retry2"), order.toList())
    }

    @Test fun deterministicFailuresAreNotRetried() {
        val scheduler = LxPriorityRequestScheduler(1)
        val attempts = AtomicInteger()
        val request = scheduler.submitCoalesced("deterministic", LxRequestPriority.Playback,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(2), block = {
                attempts.incrementAndGet()
                throw IllegalArgumentException("invalid request parameters")
            })
        try {
            request.get(1, TimeUnit.SECONDS)
            throw AssertionError("expected deterministic failure")
        } catch (error: ExecutionException) {
            assertTrue(error.cause is IllegalArgumentException)
        }
        assertEquals(1, attempts.get())
    }

    @Test fun transientNetworkClassificationIncludesWrappedIoAndTimeoutButExcludesCancellation() {
        assertTrue(LxPriorityRequestScheduler.isTransientNetworkFailure(
            java.io.IOException("wrapped", ConnectException("connection reset")),
        ))
        assertTrue(LxPriorityRequestScheduler.isTransientNetworkFailure(java.io.InterruptedIOException("timeout")))
        assertFalse(LxPriorityRequestScheduler.isTransientNetworkFailure(java.io.InterruptedIOException("interrupted")))
        assertFalse(LxPriorityRequestScheduler.isTransientNetworkFailure(java.net.SocketException("Socket closed")))
        assertFalse(LxPriorityRequestScheduler.isTransientNetworkFailure(CancellationException("cancelled")))
    }

    @Test fun longRetryAfterWaitDoesNotHoldAWorkerAndIsCancelledWithItsLastSubscriber() {
        val uri = URI("https://long-hold.example/meta")
        LxServiceCooldown.clear()
        LxServiceCooldown.note(uri, 429, "3600")
        val scheduler = LxPriorityRequestScheduler(1)
        val preflights = AtomicInteger()
        val waiting = scheduler.submitCoalesced("long-hold", LxRequestPriority.Playback,
            Long.MAX_VALUE, block = {
                preflights.incrementAndGet()
                LxServiceCooldown.block(uri, schedulerManaged = true)
                "unexpected"
            })
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (preflights.get() == 0 && System.nanoTime() < until) Thread.yield()
            assertEquals(1, preflights.get())
            assertTrue(LxServiceCooldown.remainingMs("https://long-hold.example:443") > 3_599_000L)
            assertEquals("available", scheduler.submit(LxRequestPriority.Playback, { "available" }).get(1, TimeUnit.SECONDS))
            assertTrue(waiting.cancel(true))
            Thread.sleep(50)
            assertEquals(1, preflights.get())
        } finally {
            waiting.cancel(true)
            LxServiceCooldown.clear()
        }
    }

    @Test fun concurrentRequestsWaitForTheSharedCooldownThenResume() {
        val uri = URI("https://concurrent-hold.example/meta")
        LxServiceCooldown.clear()
        LxServiceCooldown.note(uri, 429, "1")
        val scheduler = LxPriorityRequestScheduler(3)
        val preflights = AtomicInteger()
        val networkAttempts = AtomicInteger()
        val allPreflight = CountDownLatch(3)
        val tasks = (0 until 3).map { index ->
            scheduler.submitCoalesced("cooldown-$index", LxRequestPriority.Probe,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(4), block = {
                    preflights.incrementAndGet()
                    allPreflight.countDown()
                    LxServiceCooldown.block(uri, schedulerManaged = true)
                    networkAttempts.incrementAndGet()
                })
        }
        try {
            assertTrue(allPreflight.await(2, TimeUnit.SECONDS))
            assertEquals(0, networkAttempts.get())
            tasks.forEach { it.get(4, TimeUnit.SECONDS) }
            assertEquals(3, networkAttempts.get())
        } finally {
            tasks.forEach { it.cancel(true) }
            LxServiceCooldown.clear()
        }
    }

    private fun waitForQueue(scheduler: LxPriorityRequestScheduler, size: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (scheduler.queuedCount() < size && System.nanoTime() < deadline) Thread.yield()
        assertEquals(size, scheduler.queuedCount())
    }
}
