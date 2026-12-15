// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class LxSessionLoaderTest {
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("flight", Context.MODE_PRIVATE)
        .also { it.edit().clear().commit() }
    private val state = LxRuntimeGate()
    private val pool = LxRuntimePool { error("Unexpected JS or network work") }
    private val callers = Executors.newFixedThreadPool(6)
    private val attempts = AtomicInteger()
    private val result = LxLoad(mapOf("wy" to listOf("128k")), true, null)
    private val loaders = mutableListOf<LxSessionLoader>()

    private fun loader(ms: Long = 4_000, storage: SharedPreferences = prefs) =
        LxSessionLoader(Any(), state, LxAttemptJournal(storage), { emptyList() }, {}, {}, ms).also(loaders::add)

    private fun LxSessionLoader.start(
        id: String = "one", priority: LxRequestPriority = LxRequestPriority.Probe,
        work: () -> Unit = {},
    ) = requireNotNull(start(id, "fingerprint", false, priority,
        create = { LxScriptHost(pool) },
        load = { _, _ -> attempts.incrementAndGet(); work(); result },
        commit = { _, _ -> true },
    ))

    @After fun close() {
        loaders.forEach { it.close() }
        callers.shutdownNow()
    }

    @Test fun interruptionOfFirstWaiterAndCancellationOfProbeCannotCancelDownloadOrPlay() {
        val loader = loader()
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val first = AtomicReference<Thread>()
        val failure = callers.submit<Throwable?> {
            first.set(Thread.currentThread())
            val ticket = loader.start {
                assertNull(LxRequestCancellation.current())
                started.countDown()
                finish.await()
            }
            runCatching { loader.awaitShared(ticket) }.exceptionOrNull().also {
                assertTrue(Thread.currentThread().isInterrupted)
            }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        val probe = LxRequestCancellation()
        val subscription = loader.start()
        val cancelled = callers.submit<Throwable?> {
            LxRequestCancellation.with(probe) {
                runCatching { loader.awaitShared(subscription) }.exceptionOrNull()
            }
        }
        val download = loader.start(priority = LxRequestPriority.Download)
        val play = loader.start(priority = LxRequestPriority.Playback)
        assertSame(subscription, play)
        assertSame(download, play)
        assertEquals(LxRequestPriority.Playback, play.priority.current())
        first.get().interrupt()
        probe.cancel()
        assertTrue(failure.get(1, TimeUnit.SECONDS) is LxQueryCancelled)
        assertTrue(cancelled.get(1, TimeUnit.SECONDS) is LxQueryCancelled)
        assertFalse(play.result.isDone)
        finish.countDown()
        assertSame(loader.awaitShared(download), loader.awaitShared(play))
        assertEquals(1, attempts.get())
        assertEquals(LxRuntimeGate.Phase.Ready, state.phase("one"))
    }

    @Test fun deadlineSettlesEvenWhenTheProducerIgnoresInterruptionAndCannotOverwriteReload() {
        val loader = loader(ms = 900)
        val stale = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val first = loader.start {
            while (stale.count > 0) try { stale.await() } catch (_: InterruptedException) { }
            returned.countDown()
        }
        try {
            val join = loader.start()
            assertThrows(LxRequestTimeout::class.java) { loader.awaitShared(join) }
            assertTrue(first.result.isCompletedExceptionally)
            assertEquals(LxRuntimeGate.Phase.Failed, state.phase("one"))
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (!prefs.getStringSet("lx-attempts", emptySet()).isNullOrEmpty() && System.nanoTime() < end) {
                Thread.sleep(5)
            }
            assertTrue(prefs.getStringSet("lx-attempts", emptySet()).isNullOrEmpty())
            state.clearIsolation("one")
            val current = requireNotNull(loader.awaitShared(loader.start()))
            stale.countDown()
            assertTrue(returned.await(1, TimeUnit.SECONDS))
            // The simulated loader does not evaluate JS. Verify the host by its
            // actual fingerprint, even after the abandoned task returns.
            assertSame(current, loader.live("one", current.fingerprint))
            assertEquals(LxRuntimeGate.Phase.Ready, state.phase("one"))
            assertFalse(current.broken)
            assertEquals(2, attempts.get())
        } finally {
            stale.countDown()
        }
    }

    @Test fun failedLeaseCleanupCannotStrandTheReplacement() {
        val loader = loader()
        val old = requireNotNull(loader.start("one", "old", false, LxRequestPriority.Playback,
            create = { LxScriptHost(pool, onBroken = { throw IOException("release callback") }) },
            load = { _, _ -> result }, commit = { _, _ -> true }))
        val retired = requireNotNull(loader.awaitShared(old))
        val replacement = loader.start()
        assertNotNull(loader.awaitShared(replacement))
        assertTrue(retired.broken)
        assertEquals(LxRuntimeGate.Phase.Ready, state.phase("one"))
        assertEquals(replacement.generation, state.generation("one"))
    }

    @Test fun commitAndMarkerFailuresCannotOrphanAnOpening() {
        val firstEnd = CountDownLatch(1)
        val ends = CountDownLatch(2)
        val writes = AtomicInteger()
        val storage = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by prefs.edit() {
                override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = this
                override fun commit(): Boolean {
                    if (writes.incrementAndGet() == 1) throw IllegalStateException("preference failure")
                    return false
                }
                override fun apply() { firstEnd.countDown(); ends.countDown(); throw IllegalStateException("cleanup failure") }
            }
        }
        val loader = loader(storage = storage)
        val broken = requireNotNull(loader.start("one", "fingerprint", false, LxRequestPriority.Probe,
            create = { LxScriptHost(pool) }, load = { _, _ -> result },
            commit = { _, _ -> throw IOException("capability write") }))
        assertThrows(IOException::class.java) { loader.awaitShared(broken) }
        assertTrue(broken.result.isDone)
        assertTrue(firstEnd.await(2, TimeUnit.SECONDS))
        assertEquals(LxRuntimeGate.Phase.Failed, state.phase("one"))
        assertNotNull(loader.awaitShared(loader.start()))
        assertEquals(LxRuntimeGate.Phase.Ready, state.phase("one"))
        assertTrue(ends.await(2, TimeUnit.SECONDS))
        assertEquals(2, writes.get())
    }

    @Test fun parallelSourcesAreIndependentAndShutdownCompletesEveryFlight() {
        val loader = loader()
        val entered = CountDownLatch(LxRuntimePool.MAX_RUNTIMES)
        val hold = CountDownLatch(1)
        val work = List(6) { n -> loader.start("id$n") { entered.countDown(); hold.await() } }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        loader.release("id0")
        assertThrows(LxQueryCancelled::class.java) { loader.awaitShared(work.first()) }
        assertFalse(work[1].result.isDone)
        loader.close()
        hold.countDown()
        work.forEach {
            assertTrue(it.result.isDone)
            assertNotEquals(LxRuntimeGate.Phase.Loading, state.phase(it.id))
        }
        assertThrows(LxDisconnected::class.java) { loader.start() }
    }

    @Test fun oldCleanupCannotEraseReplacementAndHardExitRecoveryIsBounded() {
        val journal = LxAttemptJournal(prefs)
        journal.begin("one", 1) { true }
        journal.begin("one", 2) { true }
        journal.end("one", 1)
        assertEquals(setOf("one"), prefs.getStringSet("lx-attempts", emptySet()))
        val restored = LxAttemptJournal(prefs)
        assertTrue(restored.recover().isEmpty())
        restored.begin("one", 1) { true }
        assertEquals(setOf("one"), LxAttemptJournal(prefs).recover())
        assertTrue(prefs.getStringSet("lx-attempts", emptySet()).isNullOrEmpty())
    }
}
