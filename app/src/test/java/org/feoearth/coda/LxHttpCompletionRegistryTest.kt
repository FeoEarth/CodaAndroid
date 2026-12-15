// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class LxHttpCompletionRegistryTest {
    private data class Completion(val id: String, val value: String)

    @Test fun callbackBeforeFutureRegistrationIsNotDroppedByACompetingPump() {
        val registry = LxHttpCompletionRegistry<Completion> { it.id }
        val scheduledFuture = CompletableFuture.completedFuture(Unit)
        val consumed = AtomicReference<Pair<Completion, Future<*>>?>()
        val poller = AtomicReference<Thread?>()
        val pollStarted = CountDownLatch(1)
        val submitter: ExecutorService = Executors.newSingleThreadExecutor()

        try {
            val submitted = submitter.submit<Future<*>> {
                registry.submit("request-1") { complete ->
                    // A fast/rejected/coalesced request can report completion before submit returns.
                    complete(Completion("request-1", "response"))
                    val competingPump = Thread {
                        pollStarted.countDown()
                        consumed.set(registry.take())
                    }.apply {
                        isDaemon = true
                        name = "lx-completion-regression-pump"
                    }
                    poller.set(competingPump)
                    competingPump.start()

                    assertTrue(pollStarted.await(1, TimeUnit.SECONDS))
                    awaitBlocked(competingPump)
                    scheduledFuture
                }
            }.get(2, TimeUnit.SECONDS)

            poller.get()?.join(1_000)
            assertFalse("competing pump should finish after registration", poller.get()?.isAlive == true)
            val result = consumed.get()
            assertNotNull("completion should remain available to the pump", result)
            assertEquals("response", result!!.first.value)
            assertSame(submitted, result.second)
        } finally {
            submitter.shutdownNow()
        }
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (thread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals("pump must contend with submit-and-register critical section", Thread.State.BLOCKED, thread.state)
    }
}
