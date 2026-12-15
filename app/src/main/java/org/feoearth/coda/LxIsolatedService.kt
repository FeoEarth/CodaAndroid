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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** No Android permissions. Each slot has one permanent owner thread for all
 * QuickJS calls, including destruction. Binder threads only enqueue or cancel. */
class LxIsolatedService : Service() {
    private val prelude by lazy { assets.open("lx-host.js").use { it.readBytes() } }
    private val gate = Any()
    private val slots = Array(LxRuntimePool.MAX_RUNTIMES) { Slot(it) }
    private val watchdog = ScheduledThreadPoolExecutor(1) { task ->
        scriptThread(task, "coda-lx-watchdog")
    }.apply { removeOnCancelPolicy = true }
    private var destroyed = false

    override fun onBind(intent: Intent): IBinder? {
        // Fail closed even if a manifest merger changes the process configuration.
        val isolated = if (Build.VERSION.SDK_INT >= 28) Process.isIsolated()
                       else Process.myUid() != applicationInfo.uid
        return if (isolated) service else null
    }

    private inner class Slot(index: Int) {
        val owner = Executors.newSingleThreadExecutor { task -> scriptThread(task, "coda-lx-$index") }
        var session: Session? = null

        fun release() {
            val previous = session ?: return
            session = null
            previous.cancelled = true
            previous.worker?.interrupt()
            owner.execute { previous.worker?.close() }
        }
    }

    private class Session(val id: Long) {
        @Volatile var cancelled = false
        @Volatile var worker: LxWorker? = null
    }

    private val service = object : ILxService.Stub() {
        override fun execute(session: Long, deadlineNs: Long, operation: String, metadata: String, length: Int,
                             small: ByteArray?, pipe: ParcelFileDescriptor?, reply: ILxReply) =
            enqueue(session, deadlineNs, operation, metadata, length, small, pipe, reply, null)

        override fun executeTraced(session: Long, deadlineNs: Long, operation: String, metadata: String, length: Int,
                                   small: ByteArray?, pipe: ParcelFileDescriptor?, reply: ILxReply, trace: String) =
            enqueue(session, deadlineNs, operation, metadata, length, small, pipe, reply, trace)

        private fun enqueue(session: Long, deadlineNs: Long, operation: String, metadata: String, length: Int,
                            small: ByteArray?, pipe: ParcelFileDescriptor?, reply: ILxReply, token: String?) {
            val packet = LxIpc.Packet(LxIpc.OK, length, small, pipe)
            synchronized(gate) {
                val newSession = operation == "load" || operation == "probe"
                val slot = if (newSession) slots.firstOrNull { it.session == null }
                           else slots.firstOrNull { it.session?.id == session }
                if (destroyed || Binder.getCallingUid() != applicationInfo.uid || slot == null ||
                    deadlineNs - System.nanoTime() !in 1..TimeUnit.SECONDS.toNanos(15)) {
                    packet.close()
                    runCatching { reply.complete(LxIpc.DISCONNECTED, 0, byteArrayOf(), null) }
                    return
                }
                if (newSession) slot.session = Session(session)
                val target = checkNotNull(slot.session)
                slot.owner.execute {
                    packet.use {
                        if (target.cancelled) return@use
                        val trace = token?.let(LxTraceContext::decode)
                        if (trace != null) {
                            CodaLogger.withTrace(trace) { executeTurn(target, deadlineNs, operation, metadata, it, reply) }
                        } else if (operation != "probe") {
                            executeTurn(target, deadlineNs, operation, metadata, it, reply)
                        } else {
                            runCatching { reply.complete(LxIpc.DISCONNECTED, 0, byteArrayOf(), null) }
                        }
                    }
                }
            }
        }

        override fun release(session: Long) {
            if (Binder.getCallingUid() != applicationInfo.uid) return
            synchronized(gate) { slots.firstOrNull { it.session?.id == session }?.release() }
        }
    }

    private fun executeTurn(session: Session, deadlineNs: Long, operation: String, metadata: String,
                            packet: LxIpc.Packet, reply: ILxReply) {
        // Covers native calls which never reach an interrupt checkpoint. Only the
        // isolated process can reach this path, never the player.
        val alarm = watchdog.schedule({
            Process.killProcess(Process.myPid())
        }, deadlineNs - System.nanoTime() + TimeUnit.SECONDS.toNanos(1), TimeUnit.NANOSECONDS)
        try {
            var status = LxIpc.OK
            val response = try {
                val input = packet.read(LxIpc.MAX_INPUT, deadlineNs) { !session.cancelled }
                val worker = session.worker ?: LxWorker(prelude).also { session.worker = it }
                if (session.cancelled) return
                worker.execute(operation, metadata, input, deadlineNs)
            } catch (error: Throwable) {
                status = when (error) {
                    is QuickJSException -> LxIpc.SCRIPT
                    is LxRequestTimeout -> LxIpc.TIMEOUT
                    is LxDisconnected -> LxIpc.DISCONNECTED
                    else -> LxIpc.ENGINE
                }
                // Return only the first line needed by the business error/limit classifier.
                redactSecrets(error.message.orEmpty().take(512).substringBefore('\n')).toByteArray()
            }
            if (!session.cancelled) {
                LxIpc.send(response, deadlineNs, { !session.cancelled }) { length, small, pipe ->
                    reply.complete(status, length, small, pipe)
                }
            }
        } catch (_: Exception) {
            // The peer cancelled or died. The session will be released by
            // release() or onDestroy() even if the reply itself cannot be sent.
            runCatching { reply.complete(LxIpc.DISCONNECTED, 0, byteArrayOf(), null) }
        } finally {
            alarm.cancel(false)
        }
    }

    override fun onDestroy() {
        synchronized(gate) {
            destroyed = true
            slots.forEach {
                it.release()
                it.owner.shutdown()
            }
            watchdog.shutdown()
        }
        super.onDestroy()
    }
}
