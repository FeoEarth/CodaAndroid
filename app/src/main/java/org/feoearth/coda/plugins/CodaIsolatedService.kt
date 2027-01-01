// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.whl.quickjs.wrapper.QuickJSException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Service exists only in the permissionless :plugins process. Contexts never share JS state. */
class CodaIsolatedService : Service() {
    private val prelude by lazy { assets.open("coda-host.js").use { it.readBytes() } }
    private val sessions = mutableMapOf<IBinder, Session>()
    // A waiting login or upload retains its session without consuming a turn permit.
    private val permits = Semaphore(Runtime.getRuntime().availableProcessors().coerceIn(2, 4), true)
    private val watchdog = ScheduledThreadPoolExecutor(1) { scriptThread(it, "coda-v1-watchdog") }
        .apply { removeOnCancelPolicy = true }

    override fun onBind(intent: Intent): IBinder? {
        val isolated = if (Build.VERSION.SDK_INT >= 28) Process.isIsolated()
            else Process.myUid() != applicationInfo.uid
        return if (isolated) service else null
    }

    private val service = object : ICodaService.Stub() {
        override fun dispatch(owner: ICodaHost, operation: String, length: Int, small: ByteArray?, pipe: ParcelFileDescriptor?) {
            val packet = LxIpc.Packet(LxIpc.OK, length, small, pipe)
            synchronized(sessions) {
                if (Binder.getCallingUid() != applicationInfo.uid || watchdog.isShutdown) {
                    packet.close()
                    return
                }
                val key = owner.asBinder()
                val session = if (operation == "load") {
                    if (key !in sessions && sessions.size < 16) Session(owner).also { sessions[key] = it } else null
                } else sessions[key]
                if (session == null || session.owner.queue.size >= 640) {
                    packet.close()
                    runCatching { owner.failed(if (session == null && operation != "load") "runtime_lost" else "busy") }
                    return
                }
                session.enqueue(operation, packet)
            }
        }

        override fun release(owner: ICodaHost) {
            if (Binder.getCallingUid() == applicationInfo.uid) synchronized(sessions) {
                sessions.remove(owner.asBinder())?.close()
            }
        }
    }

    private inner class Session(private val host: ICodaHost) : AutoCloseable {
        val owner = ScheduledThreadPoolExecutor(1) { scriptThread(it, "coda-v1-context") }.apply {
            removeOnCancelPolicy = true
        }
        private val timers = mutableMapOf<Int, ScheduledFuture<*>>()
        @Volatile private var closed = false
        @Volatile private var executing = false
        @Volatile private var worker: CodaWorker? = null
        @Volatile private var waiting: CompletableFuture<LxIpc.Packet>? = null
        private var deadline = 0L

        fun enqueue(operation: String, packet: LxIpc.Packet) {
            try {
                owner.execute {
                    packet.use { turn(operation) { packet.read(CodaWire.LIMIT, deadline) { !closed } } }
                }
            } catch (_: Exception) {
                packet.close()
                if (!closed) {
                    runCatching { host.failed("busy") }
                    synchronized(sessions) { sessions.remove(host.asBinder())?.close() }
                }
            }
        }

        private fun schedule(id: Int, delay: Long?) {
            timers.remove(id)?.cancel(false)
            if (delay == null || closed || owner.isShutdown) return
            require(timers.size < 512)
            timers[id] = owner.schedule({
                timers.remove(id)
                turn("timer") { CodaWire.args(id) }
            }, delay, TimeUnit.MILLISECONDS)
        }

        private fun turn(operation: String, payload: () -> ByteArray) {
            if (closed) return
            while (!permits.tryAcquire(100, TimeUnit.MILLISECONDS)) if (closed) return
            try {
                if (!closed) executeTurn(operation, payload)
            } finally { permits.release() }
        }

        private fun executeTurn(operation: String, payload: () -> ByteArray) {
            // A deadline applies to one JS turn, never to a suspended promise or upload.
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            val alarm = watchdog.schedule({ Process.killProcess(Process.myPid()) }, 7, TimeUnit.SECONDS)
            try {
                val data = try {
                    payload()
                } catch (_: LxIpc.TruncatedFrame) {
                    // The app owns this write and sends cancel/release on interruption.
                    // No JS ran for this frame. Leave other invocations in the context intact.
                    return
                }
                val context = worker ?: CodaWorker(prelude, ::schedule, ::request).also { worker = it }
                executing = true
                if (!closed) context.run(operation, data, deadline)
            } catch (error: Throwable) {
                if (!closed) {
                    val code = when {
                        System.nanoTime() >= deadline || error is LxRequestTimeout -> "timeout"
                        error is QuickJSException && error.message?.startsWith("UnhandledPromiseRejectionException:") == true -> "script-promise"
                        error is QuickJSException -> "script"
                        else -> error.ipcFailureCode()
                    }
                    runCatching { host.failed(code) }
                    synchronized(sessions) { sessions.remove(host.asBinder())?.close() }
                }
            } finally {
                executing = false
                alarm.cancel(false)
            }
        }

        private fun request(method: String, sequence: Int, data: ByteArray): String {
            check(!closed && data.size <= CodaWire.LIMIT)
            val future = CompletableFuture<LxIpc.Packet>()
            waiting = future
            val reply = object : ILxReply.Stub() {
                override fun complete(status: Int, length: Int, small: ByteArray?, pipe: ParcelFileDescriptor?) {
                    if (!future.complete(LxIpc.Packet(status, length, small, pipe))) pipe?.close()
                }
            }
            try {
                check(!closed)
                LxIpc.send(data, deadline, { !closed }) { length, small, pipe ->
                    host.request(method, sequence, length, small, pipe, reply)
                }
                val packet = future.before(deadline)
                check(packet.status == LxIpc.OK)
                return packet.read(CodaWire.LIMIT, deadline) { !closed }.toString(Charsets.UTF_8)
            } finally {
                waiting = null
                future.cancel(false)
                future.whenComplete { packet, _ -> packet?.close() }
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            waiting?.cancel(false)
            if (executing && waiting == null) worker?.interrupt()
            // The owner may still be draining pending jobs. Guard disposal as well as evaluation.
            val alarm = if (!watchdog.isShutdown) {
                runCatching { watchdog.schedule({ Process.killProcess(Process.myPid()) }, 9, TimeUnit.SECONDS) }.getOrNull()
            } else null
            runCatching {
                owner.execute {
                    try {
                        timers.values.forEach { it.cancel(false) }
                        timers.clear()
                        worker?.close()
                    } finally {
                        alarm?.cancel(false)
                        owner.shutdown()
                    }
                }
            }.onFailure {
                alarm?.cancel(false)
                owner.shutdownNow()
            }
        }
    }

    override fun onDestroy() {
        synchronized(sessions) {
            sessions.values.forEach(Session::close)
            sessions.clear()
            watchdog.shutdown()
        }
        super.onDestroy()
    }
}
