// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Uses the installed service, kernel Binder and actual file descriptors.
 * No test-only commands or extra permissions are exposed by the service. */
class LxIsolatedDeviceTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val pool = LxRuntimePool(connect = LxBinder(app)::connect)

    @Test fun largeScriptAndLargeEventCrossBinderInBothDirections() {
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => new Promise((resolve, reject) => {
              if (!lx.currentScriptInfo.rawScript.endsWith('雪🌏*/')) return reject('corrupt source')
              lx.request('https://example.org/probe', {method:'post', body:'x'.repeat(131072)}, err => {
                if (!err) return reject('expected authorization denial')
                resolve('https://cdn.example/ok')
              })
            }))
            lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent() + "/*" + "s".repeat(1_200_000) + "雪🌏*/"
        val attempts = AtomicInteger()
        LxScriptHost(pool, authorize = {
            attempts.incrementAndGet()
            throw CustomSourceAccessDenied(it.toString())
        }).use { host ->
            assertNull(host.load(script, JSONObject()).failure)
            assertEquals("https://cdn.example/ok", host.musicUrl("wy", "128k", JSONObject()))
            assertEquals(1, attempts.get())
        }
    }

    @Test fun tracedAndUntracedTurnsOnTheSameIsolatedSession() = runBlocking {
        CodaLogger.awaitReady()
        val previous = CodaLogger.config.value.mode
        org.junit.Assume.assumeTrue(previous != LogMode.DETAILED)
        val script = """
            lx.on(lx.EVENT_NAMES.request, () => Promise.resolve('https://example.org/audio?token=private'))
            lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent()
        try {
            CodaLogger.setMode(LogMode.DETAILED, 5)
            val root = requireNotNull(CodaLogger.child())
            LxScriptHost(pool).use { host ->
                CodaLogger.withTrace(root) {
                    assertNull(host.load(script, JSONObject()).failure)
                    assertEquals("https://example.org/audio?token=private", host.musicUrl("wy", "128k", JSONObject()))
                }
                val records = CodaLogger.read(LogFilter(traceId = root.traceId))
                val calls = records.filter { it.module == LogModule.QUICKJS }
                assertTrue(calls.any { it.name == "worker.load" })
                assertTrue(calls.any { it.name == "worker.call" })
                assertTrue(calls.all { call -> records.any { it.module == LogModule.IPC && it.spanId == call.spanId } })
                assertTrue(records.none { "example.org" in it.text() || "private" in it.text() || "lx.on(" in it.text() })
                CodaLogger.setMode(LogMode.OFF)
                val diskBytes = CodaLogger.usage().diskBytes
                assertEquals("https://example.org/audio?token=private", host.musicUrl("wy", "128k", JSONObject()))
                assertEquals(diskBytes, CodaLogger.usage().diskBytes)
            }
        } finally {
            CodaLogger.setMode(previous)
            CodaLogger.usage()
        }
    }

    @Test fun interruptingInfiniteScriptAllowsAFreshSession() {
        val minimal = """
            lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
        """.trimIndent()
        LxScriptHost(pool, callBudgetMs = 500).use { host ->
            assertNull(host.load("lx.on(lx.EVENT_NAMES.request, () => { while(true) {} });\n$minimal", JSONObject()).failure)
            assertThrows(LxRequestTimeout::class.java) { host.musicUrl("wy", "128k", JSONObject()) }
            assertTrue(host.broken)
        }
        LxScriptHost(pool).use { fresh ->
            assertNull(fresh.load(minimal, JSONObject()).failure)
        }
    }
}
