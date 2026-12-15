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
import java.util.concurrent.atomic.AtomicReference

class LxScriptHostCancellationTest {
    private val prelude = File("src/main/assets/lx-host.js").readBytes()
    private val script = """
        let n = 0
        lx.on(lx.EVENT_NAMES.request, () => 'https://example.org/' + (++n))
        lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
    """.trimIndent()

    @Test fun interruptedWaiterAndQueuedTimeoutCannotCancelTheActiveLease() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = LxRuntimePool {
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
                    if (operation == "call") {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                    return real.execute(operation, metadata, payload, deadlineNs)
                }
            }
        }
        val caller = Executors.newSingleThreadExecutor()
        try {
            LxScriptHost(pool).use { host ->
                host.load(script, JSONObject())
                val active = caller.submit<String> { host.musicUrl("wy", "128k", JSONObject()) }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                assertThrows(LxRequestTimeout::class.java) {
                    host.load(script, JSONObject(), System.nanoTime() + 10_000_000)
                }
                val failure = AtomicReference<Throwable>()
                val queued = Thread {
                    try { host.musicUrl("wy", "128k", JSONObject()) } catch (error: Throwable) { failure.set(error) }
                }
                queued.start()
                queued.interrupt()
                queued.join(2000)
                assertTrue(failure.get() is LxQueryCancelled)
                assertFalse(host.broken)
                release.countDown()
                assertEquals("https://example.org/1", active.get(3, TimeUnit.SECONDS))
                assertEquals("https://example.org/2", host.musicUrl("wy", "128k", JSONObject()))
            }
        } finally {
            release.countDown()
            caller.shutdownNow()
        }
    }

    @Test fun closingDuringTimerWaitWakesTheCallerAndDropsCallbacks() {
        val scheduled = CountDownLatch(1)
        val pool = LxRuntimePool {
            val real = LxTestLink(prelude)
            object : LxLink by real {
                override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long) =
                    real.execute(operation, metadata, payload, deadlineNs).also {
                        if (operation == "call") scheduled.countDown()
                    }
            }
        }
        val host = LxScriptHost(pool)
        host.load(script.replace("'https://example.org/' + (++n)", "new Promise(r => setTimeout(r, 11000))"), JSONObject())
        val error = AtomicReference<Throwable>()
        val caller = Thread {
            try { host.musicUrl("wy", "128k", JSONObject()) } catch (failure: Throwable) { error.set(failure) }
        }
        caller.start()
        assertTrue(scheduled.await(3, TimeUnit.SECONDS))
        host.close()
        host.close()
        caller.join(1500)
        assertFalse(caller.isAlive)
        assertTrue(error.get() is LxDisconnected)
        assertTrue(host.broken)
    }

    @Test fun onlyInterruptMayRaceExecutionAndDestruction() {
        val live = AtomicReference<QuickJSContext>()
        val running = CountDownLatch(1)
        val owner = Executors.newSingleThreadExecutor()
        try {
            val failure = owner.submit<String> {
                QuickJSContext.create().use { cx ->
                    live.set(cx)
                    cx.setExecutionDeadline(System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
                    running.countDown()
                    assertThrows(QuickJSException::class.java) { cx.evaluate("while(true){}", "loop.js") }.message!!
                }
            }
            assertTrue(running.await(3, TimeUnit.SECONDS))
            assertThrows(IllegalStateException::class.java) { live.get().evaluate("1", "wrong.js") }
            assertThrows(IllegalStateException::class.java) { live.get().destroy() }
            repeat(1000) { live.get().requestInterrupt() }
            assertTrue(failure.get(1, TimeUnit.SECONDS).contains("interrupted"))
            live.get().requestInterrupt()
            live.get().close()
            assertThrows(IllegalStateException::class.java) { live.get().evaluate("1", "closed.js") }
        } finally {
            owner.shutdownNow()
        }
    }

    @Test fun unlimitedJobsAndRejectionsStayBoundedAndDoNotPoisonTheNextRuntime() {
        QuickJSContext.create().use { cx ->
            val error = assertThrows(QuickJSException::class.java) {
                cx.evaluate("function loop(){ Promise.resolve().then(loop) }; loop()", "jobs.js")
            }
            assertTrue(error.message.orEmpty().contains("microtask budget"))
        }
        QuickJSContext.create().use { cx ->
            val failure = assertThrows(QuickJSException::class.java) {
                cx.evaluate("let a=Promise.reject('kept'), b=Promise.reject('removed'); b.catch(()=>{})", "ids.js")
            }
            assertTrue(failure.message.orEmpty().contains("kept"))
            assertFalse(failure.message.orEmpty().contains("removed"))
            assertEquals("42", cx.evaluate("40+2", "next.js"))
        }
    }
}
