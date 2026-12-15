// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CodaCancellationTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"id":"demo","name":"Demo","coda":1,"main":"index.js","version":"1.0",
         "sources":[{"id":"demo","name":"Demo","requires":["search@1"]}]}
    """))
    private var stops = 0
    private var disconnects = 0
    private val bridge = object : CodaBridge {
        override val deviceId = "fixture"
        override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? = null
        override fun changed(source: String) {}
        override fun cancel() { stops++ }
    }

    private fun calls(send: (String, ByteArray) -> Unit) = CodaCalls(manifest, bridge, send) { disconnects++ }

    @Test fun interruptedActivationReleasesOnceWithoutAnErrorAndDeathStillReportsLoss() = runBlocking {
        RuntimeEnvironment.getApplication()
        CodaLogger.awaitReady()
        val original = CodaLogger.config.value
        try {
            CodaLogger.setMode(LogMode.DETAILED)
            val trace = requireNotNull(CodaLogger.child())
            val entered = CountDownLatch(1)
            val loading = calls { _, _ ->
                entered.countDown()
                CompletableFuture<Unit>().before(System.nanoTime() + TimeUnit.SECONDS.toNanos(6))
            }
            val job = launch(Dispatchers.IO + CodaLogger.context(trace)) {
                runInterruptible { loading.activate(byteArrayOf()) }
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            loading.close() // late disconnect
            assertEquals(1, stops)
            assertEquals(1, disconnects)
            assertEquals("cancelled", loading.failure?.code)
            val rows = CodaLogger.read(LogFilter(traceId = trace.traceId))
            assertTrue(rows.any { it.plugin?.stage == PluginStage.Dispatch && it.plugin?.outcome == PluginOutcome.Cancelled })
            assertFalse(rows.any { it.level == LogLevel.ERROR || it.plugin?.stage == PluginStage.Lost })

            val crash = requireNotNull(CodaLogger.child())
            lateinit var dead: CodaCalls
            dead = calls { _, _ -> dead.close() }
            withContext(CodaLogger.context(crash)) {
                assertEquals("runtime_lost", assertThrows(PluginFailure::class.java) {
                    dead.activate(byteArrayOf())
                }.code)
                dead.close("cancelled")
            }
            assertEquals(2, stops)
            assertEquals(2, disconnects)
            assertEquals(1, CodaLogger.read(LogFilter(traceId = crash.traceId)).count {
                it.level == LogLevel.ERROR && it.plugin?.stage == PluginStage.Lost
            })
        } finally {
            CodaLogger.setMode(original.mode)
        }
    }

    @Test fun dispatchTimeoutAndCancellationRetainTheirCause() {
        val timeout = calls { _, _ -> throw LxRequestTimeout() }
        assertEquals("timeout", assertThrows(PluginFailure::class.java) { timeout.activate(byteArrayOf()) }.code)
        assertEquals("timeout", timeout.failure?.code)
        val cancelled = calls { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) { cancelled.activate(byteArrayOf()) }
        assertEquals("cancelled", cancelled.failure?.code)
        assertEquals(2, stops)
        assertEquals(2, disconnects)
    }

    @Test fun cancelledHostWorkFreesQueueCapacityImmediately() {
        val pool = ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, ArrayBlockingQueue(1))
        val release = CountDownLatch(1)
        try {
            pool.execute { release.await(5, TimeUnit.SECONDS) }
            repeat(100) {
                val stale = CodaHostJob(it) { fail("Cancelled work ran") }
                stale.enqueue(pool)
                stale.cancel()
                assertTrue(pool.queue.isEmpty())
            }
            val next = CodaHostJob(101) {}
            next.enqueue(pool)
            release.countDown()
            next.task.get(3, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cancelledMemberOnlyDropsItsOwnInvocation() {
        lateinit var active: CodaCalls
        val cancelled = mutableListOf<Int>()
        active = calls { operation, bytes ->
            when (operation) {
                "load" -> {
                    val description = JSONObject("""{"capabilities":{"search@1":{"values":{},"members":["run"]}}}""")
                    active.request("sources.register", 0, CodaWire.args("demo", description))
                    active.request("settle", 0, CodaWire.args(1, true, "null"))
                }
                "invoke" -> {
                    val id = JSONArray(String(bytes)).getInt(0)
                    if (id == 2) throw CancellationException()
                    active.request("settle", 0, CodaWire.args(id, true, "42"))
                }
                "cancel" -> cancelled.add(JSONArray(String(bytes)).getInt(0))
            }
        }
        active.activate(byteArrayOf())
        fun run() = active.invoke("demo", "search@1", "run", JSONArray())
        assertThrows(CancellationException::class.java) { run() }
        assertEquals(listOf(2), cancelled)
        assertEquals(42, run())
        assertTrue(active.active)
        assertEquals(0, stops)
        active.close("cancelled")
    }
}
