// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowProcess
import java.io.File
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Drive the real connection callbacks and generated AIDL stubs on both sides
 * of API 28. Robolectric does not provide a kernel Binder driver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35, 36, 37])
class LxBinderRecoveryTest {
    private class Endpoint : ILxService.Stub() {
        var recipient: IBinder.DeathRecipient? = null
        val received = CountDownLatch(1)
        @Volatile var held: ILxReply? = null
        var released = 0
        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) { this.recipient = recipient }
        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            this.recipient = null
            return true
        }
        override fun execute(session: Long, deadlineNs: Long, operation: String, metadata: String, length: Int,
                             small: ByteArray?, pipe: ParcelFileDescriptor?, reply: ILxReply) {
            assertNull(pipe)
            if (operation == "hold") held = reply else return reply.complete(LxIpc.OK, length, small, null)
            received.countDown()
        }
        val tokens = mutableListOf<String>()
        override fun executeTraced(session: Long, deadlineNs: Long, operation: String, metadata: String, length: Int,
                                   small: ByteArray?, pipe: ParcelFileDescriptor?, reply: ILxReply, trace: String) {
            tokens += trace
            execute(session, deadlineNs, operation, metadata, length, small, pipe, reply)
        }
        override fun release(session: Long) { released++ }
    }

    private class Bindings(private val real: IBinder? = null) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val endpoints = mutableListOf<Endpoint>()
        val connections = mutableListOf<ServiceConnection>()
        val name = ComponentName(this, LxIsolatedService::class.java)
        var unbound = 0
        var reject = false
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            assertEquals(name, intent.component)
            if (reject) return false
            val endpoint = Endpoint()
            connections.add(conn)
            endpoints.add(endpoint)
            conn.onServiceConnected(name, real ?: endpoint)
            return true
        }
        override fun unbindService(conn: ServiceConnection) { unbound++ }
    }

    private fun LxLink.send(op: String, ms: Long = 3000) =
        execute(op, "", op.toByteArray(), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)).decodeToString()

    @Test fun switchingOffUsesPlainTransactionOnAlreadyBoundLinkEvenWithOldTrace() {
        val context = Bindings()
        val link = LxBinder(context).connect {}
        try {
            CodaLogger.setMode(LogMode.STANDARD)
            val root = requireNotNull(CodaLogger.child())
            CodaLogger.withTrace(root) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                tracedTurn(link, "call", "{}", byteArrayOf(1), deadline)
                val endpoint = context.endpoints.single()
                val turn = requireNotNull(LxTraceContext.decode(endpoint.tokens.single()))
                assertEquals(root.traceId, turn.traceId)
                assertEquals(root.spanId, turn.parentId)
                CodaLogger.setMode(LogMode.OFF)
                assertArrayEquals(byteArrayOf(2), tracedTurn(link, "call", "{}", byteArrayOf(2), deadline))
                assertEquals(1, endpoint.tokens.size)
                assertThrows(LxDisconnected::class.java) { tracedTurn(link, "probe", "", byteArrayOf(), deadline) }
                assertEquals(1, endpoint.tokens.size)
            }
        } finally {
            link.close()
            CodaLogger.setMode(LogMode.STANDARD)
        }
    }

    @Test fun deathFailsAllOutstandingCallsAndLateCallbacksCannotReachANewBinding() {
        val context = Bindings()
        val connector = LxBinder(context)
        val deaths = AtomicInteger()
        val a = connector.connect {
            deaths.incrementAndGet()
            throw IllegalStateException("faulty owner")
        }
        val b = connector.connect { deaths.incrementAndGet() }
        val pool = Executors.newSingleThreadExecutor()
        try {
            assertEquals("start", a.send("start"))
            val old = context.endpoints.single()
            val blocked = pool.submit<Throwable?> { runCatching { b.send("hold") }.exceptionOrNull() }
            assertTrue(old.received.await(2, TimeUnit.SECONDS))
            assertNotNull(old.held)
            old.recipient!!.binderDied()
            assertTrue(blocked.get(1, TimeUnit.SECONDS) is LxDisconnected)
            assertEquals(2, deaths.get())
            assertFalse(a.alive)
            assertFalse(b.alive)
            connector.connect { deaths.incrementAndGet() }.use { next ->
                assertEquals("new", next.send("new"))
                context.connections.first().onServiceDisconnected(context.name)
                old.held!!.complete(LxIpc.OK, 1, byteArrayOf(1), null)
                assertEquals("live", next.send("live"))
                assertEquals(2, deaths.get())
            }
            assertEquals(2, context.unbound)
            assertEquals(1, context.endpoints.last().released)
        } finally {
            a.close()
            b.close()
            pool.shutdownNow()
        }
    }

    @Test fun failedBindAndTimeoutDoNotPoisonTheNextAttemptOrLeakBindings() {
        val context = Bindings()
        val connector = LxBinder(context)
        context.reject = true
        connector.connect {}.use { link ->
            assertThrows(LxDisconnected::class.java) { link.send("start") }
        }
        context.reject = false
        connector.connect {}.use { link ->
            assertThrows(LxRequestTimeout::class.java) { link.send("hold", 50) }
            context.endpoints.single().held!!.complete(LxIpc.OK, 0, byteArrayOf(), null)
            assertEquals("own", link.send("own"))
            connector.connect {}.use { assertEquals("joined", it.send("joined")) }
            assertEquals(1, context.unbound)
        }
        assertEquals(2, context.unbound)
        assertEquals(2, context.endpoints.single().released)
    }

    @Test fun serviceRejectsPlayerUidForExecutionAndRunsLxInIsolatedUid() {
        val controller = Robolectric.buildService(LxIsolatedService::class.java).create()
        val service = controller.get()
        val appUid = service.applicationInfo.uid
        val library = requireNotNull(System.getProperty("coda.quickjs.library"))
        val copy = File.createTempFile("lx-binder-", ".so")
        try {
            File(library).copyTo(copy, overwrite = true)
            System.setProperty("coda.quickjs.library", copy.absolutePath)
            ShadowProcess.setUid(appUid)
            assertNull(service.onBind(Intent()))
            ShadowProcess.setUid(99001)
            val binder = requireNotNull(service.onBind(Intent()))
            val context = Bindings(binder)
            val pool = LxRuntimePool(connect = LxBinder(context)::connect)
            val script = """
                lx.on(lx.EVENT_NAMES.request, ({info}) => new Promise(resolve => {
                   setTimeout(() => resolve("https://example.org/" + info.musicInfo.id), 1)
                }))
                lx.send(lx.EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
            """.trimIndent()
            ShadowBinder.setCallingUid(appUid + 1)
            LxScriptHost(pool).use { host ->
                assertThrows(LxDisconnected::class.java) { host.load(script, JSONObject()) }
            }
            ShadowBinder.setCallingUid(appUid)
            LxScriptHost(pool).use { host ->
                assertNull(host.load(script, JSONObject()).failure)
                repeat(2) { index ->
                    assertEquals("https://example.org/$index",
                        host.musicUrl("wy", "128k", JSONObject().put("id", index)))
                }
            }
            assertEquals(2, context.unbound)
        } finally {
            controller.destroy()
            ShadowProcess.reset()
            ShadowBinder.reset()
            System.setProperty("coda.quickjs.library", library)
            copy.delete()
        }
    }
}
