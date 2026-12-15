// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LxRuntimePoolTest {
    private val prelude = File("src/main/assets/lx-host.js").readBytes()
    private val script = """
        let n = 0
        lx.on(lx.EVENT_NAMES.request, () => 'https://cdn.example/' + (++n))
        lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
    """.trimIndent()

    private fun LxScriptHost.url() = musicUrl("wy", "128k", JSONObject())

    @Test fun lruEvictionNeverInterruptsAnActiveLeaseOrReusesAnotherScriptsState() {
        val connections = mutableListOf<LxTestLink>()
        val pool = LxRuntimePool { LxTestLink(prelude).also(connections::add) }
        val hosts = List(LxRuntimePool.MAX_RUNTIMES) { LxScriptHost(pool) }
        assertTrue(connections.isEmpty())
        try {
            pool.Session().use { busy ->
                busy.useLink(System.nanoTime() + TimeUnit.SECONDS.toNanos(3)) { pinned ->
                    hosts.forEach {
                        assertNull(it.load(script, JSONObject()).failure)
                        assertEquals("https://cdn.example/1", it.url())
                    }
                    assertTrue(pinned.alive)
                    assertFalse(connections[1].alive)
                    assertEquals(LxRuntimePool.MAX_RUNTIMES, connections.count { it.alive })
                    assertEquals("https://cdn.example/2", hosts.last().url())
                    assertEquals("https://cdn.example/1", hosts.first().url())
                }
            }
        } finally {
            hosts.forEach { it.close() }
        }
        assertFalse(connections.any { it.alive })
    }

    @Test fun idleReclamationIsLazyAndLateDeathFromEvictedLinkIsIgnored() {
        val closed = CountDownLatch(1)
        val opened = AtomicInteger()
        val callbacks = mutableListOf<() -> Unit>()
        val pool = LxRuntimePool(idleMs = 40) { onDeath ->
            callbacks.add(onDeath)
            opened.incrementAndGet()
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun close() {
                    real.close()
                    closed.countDown()
                }
            }
        }
        LxScriptHost(pool).use { host ->
            host.load(script, JSONObject())
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            assertEquals(1, opened.get())
            assertEquals("https://cdn.example/1", host.url())
            assertEquals(2, opened.get())
            callbacks.first().invoke()
            assertFalse(host.broken)
            callbacks.last().invoke()
            assertTrue(host.broken)
        }
    }

    @Test fun deathDuringConnectCannotInstallADeadLease() {
        val attempts = AtomicInteger()
        val links = mutableListOf<LxTestLink>()
        val pool = LxRuntimePool { death ->
            LxTestLink(prelude).also {
                links.add(it)
                if (attempts.getAndIncrement() == 0) death()
            }
        }
        LxScriptHost(pool).use { host ->
            assertThrows(LxDisconnected::class.java) { host.load(script, JSONObject()) }
            assertTrue(host.broken)
            assertFalse(links.single().alive)
        }
        LxScriptHost(pool).use { host ->
            assertNull(host.load(script, JSONObject()).failure)
            assertEquals("https://cdn.example/1", host.url())
        }
        assertEquals(2, attempts.get())
        assertTrue(links.none { it.alive })
    }

    @Test fun coldReopenRejectsDifferentScriptBytesBeforeRunningAnyCallbacks() {
        val evicted = CountDownLatch(1)
        val pool = LxRuntimePool(idleMs = 30) {
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun close() {
                    real.close()
                    evicted.countDown()
                }
            }
        }
        LxScriptHost(pool).use { host ->
            host.load(LxProgram(script), JSONObject(), System.nanoTime() + TimeUnit.SECONDS.toNanos(2),
                LxRequestPriorityState(LxRequestPriority.Initialize)) { LxProgram("throw new Error('changed')") }
            assertTrue(evicted.await(2, TimeUnit.SECONDS))
            assertThrows(LxDisconnected::class.java) { host.url() }
            assertTrue(host.broken)
        }
    }

    @Test fun utf8AndLargeSourceArePreservedWithoutDuplicatingRawScriptInMetadata() {
        val big = """
            if (!lx.currentScriptInfo.rawScript.endsWith('🌏*/')) throw new Error('missing raw script')
            if (lx.currentScriptInfo.name !== '雪🌏') throw new Error('metadata')
            if (typeof __coda_host__ !== 'undefined' || typeof std !== 'undefined' || typeof Java !== 'undefined') throw new Error('bridge')
            $script
        """.trimIndent() + "/*" + "x".repeat(1_200_000) + "🌏*/"
        var boots = 0
        val pool = LxRuntimePool {
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                    if (operation == "load") {
                        boots++
                        assertTrue(metadata.length < 100)
                        assertEquals(big, payload.decodeToString())
                    }
                    return real.execute(operation, metadata, payload, deadlineNs)
                }
            }
        }
        LxScriptHost(pool).use { host ->
            val info = JSONObject().put("name", "雪🌏").put("rawScript", big)
            repeat(2) { assertNull(host.load(big, info).failure) }
            assertEquals("https://cdn.example/1", host.url())
            assertEquals(1, boots)
        }
    }

    @Test fun inlineAndLargeEventBatchesHaveHardLimitsAndRejectMalformedLengths() {
        val events = LxEvents()
        val payload = "雪🌏".repeat(100_000)
        events.append("request", payload)
        val large = events.encode()
        assertTrue(large.size > LxIpc.INLINE)
        LxEvents.read(large) { kind, data ->
            assertEquals("request", kind)
            assertEquals(payload, data)
        }
        assertThrows(LxDisconnected::class.java) { LxEvents.read(large.copyOf(20)) { _, _ -> fail() } }
        assertThrows(LxRequestTimeout::class.java) { events.append("request", "x".repeat(LxEvents.MAX_CHARS + 1)) }
        assertThrows(LxRequestTimeout::class.java) { LxEvents.json("{\"a\":" + "[".repeat(100) + "]".repeat(100) + "}") }
        assertEquals("[]/\"#", LxEvents.json(JSONObject().put("v", "[]/\"#").toString()).getString("v"))
        assertThrows(LxDisconnected::class.java) {
            LxIpc.Packet(LxIpc.OK, Int.MAX_VALUE, byteArrayOf(), null).read(LxIpc.MAX_INPUT, Long.MAX_VALUE) { true }
        }
        val bytes = ByteArray(LxIpc.INLINE)
        LxIpc.send(bytes, Long.MAX_VALUE, { true }) { length, direct, pipe ->
            assertNull(pipe)
            assertSame(bytes, LxIpc.Packet(LxIpc.OK, length, direct, pipe).read(LxIpc.MAX_REPLY, Long.MAX_VALUE) { true })
        }
    }

    @Test fun stalledJsLimitsPendingHttpBodiesAndPreservesCoalescedCallbacks() {
        val allowDispatch = CountDownLatch(1)
        val firstBatch = CountDownLatch(LxRequestScheduler.MAX_CONCURRENT)
        val fifth = CountDownLatch(1)
        val attempts = AtomicInteger()
        val pool = LxRuntimePool {
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                    if (operation == "response") check(allowDispatch.await(4, TimeUnit.SECONDS))
                    return real.execute(operation, metadata, payload, deadlineNs)
                }
            }
        }
        val burst = """
            lx.on(lx.EVENT_NAMES.request, async () => {
              const ids = [0,1,2,3,3,3,4,5,6,7,8,9]
              const replies = await Promise.all(ids.map(id => new Promise(resolve => {
                lx.request('https://example.org/' + id, err => resolve(!!err))
              })))
              return 'https://cdn.example/' + replies.filter(Boolean).length
            })
            lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent()
        val callers = Executors.newSingleThreadExecutor()
        try {
            LxScriptHost(pool, authorize = {
                if (attempts.incrementAndGet() > LxRequestScheduler.MAX_CONCURRENT) fifth.countDown()
                firstBatch.countDown()
                throw CustomSourceAccessDenied(it.toString())
            }).use { host ->
                assertNull(host.load(burst, JSONObject()).failure)
                val pending = callers.submit<String> { host.url() }
                assertTrue(firstBatch.await(2, TimeUnit.SECONDS))
                assertFalse(fifth.await(100, TimeUnit.MILLISECONDS))
                allowDispatch.countDown()
                assertEquals("https://cdn.example/12", pending.get(3, TimeUnit.SECONDS))
                assertEquals(10, attempts.get())
            }
        } finally {
            allowDispatch.countDown()
            callers.shutdownNow()
        }
    }

    @Test fun memoryBudgetBlocksOversizedArraysAndNewRuntimeStillWorks() {
        QuickJSContext.create().use { cx ->
            assertThrows(QuickJSException::class.java) { cx.evaluate("new Uint8Array(32*1024*1024)", "large.js") }
        }
        QuickJSContext.create().use { cx ->
            assertEquals("true", cx.evaluate("typeof Iterator === 'function' && new Set().isSubsetOf(new Set())", "modern.js"))
            assertEquals("a\u0000雪🌏", cx.evaluate("'a\\0雪🌏'", "unicode.js"))
        }
    }
}
