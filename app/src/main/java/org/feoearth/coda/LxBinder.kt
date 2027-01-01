// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Application-scoped binding. All callbacks belong to a particular binding
 * generation. A dead process cannot publish into its replacement. */
internal class LxBinder(private val context: Context) {
    private val gate = Any()
    private var current: Binding? = null

    companion object {
        private val ids = AtomicLong()
    }

    fun connect(onDeath: () -> Unit): LxLink = synchronized(gate) {
        check(RuntimeSafety.mode.extensions) { "完整安全模式已暂停音源脚本" }
        val binding = current ?: Binding().also { current = it }
        Link(binding, onDeath).also { binding.links.add(it) }
    }

    private inner class Binding : ServiceConnection, IBinder.DeathRecipient {
        val links = mutableSetOf<Link>()
        private var started = false
        private var binder: IBinder? = null

        fun start() {
            val failed = synchronized(gate) {
                if (this !== current || started) return
                // Android may allocate connection tracking even when binding fails.
                started = true
                try {
                    !context.bindService(Intent(context, LxIsolatedService::class.java), this, Context.BIND_AUTO_CREATE)
                } catch (_: RuntimeException) {
                    true
                }
            }
            if (failed) disconnect()
        }

        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            try {
                synchronized(gate) {
                    if (current !== this) return
                    service.linkToDeath(this, 0)
                    binder = service
                    val remote = ILxService.Stub.asInterface(service)
                    links.forEach { it.ready.complete(remote) }
                }
            } catch (_: RemoteException) {
                disconnect()
            } catch (_: RuntimeException) {
                disconnect()
            }
        }

        fun attach(link: Link) {
            binder?.let { link.ready.complete(ILxService.Stub.asInterface(it)) }
        }

        override fun binderDied() = disconnect()
        override fun onServiceDisconnected(name: ComponentName) = disconnect()
        override fun onBindingDied(name: ComponentName) = disconnect()
        override fun onNullBinding(name: ComponentName) = disconnect()

        fun disconnect() {
            val lost = synchronized(gate) {
                if (current !== this) return
                current = null
                binder?.let { runCatching { it.unlinkToDeath(this, 0) } }
                binder = null
                if (started) runCatching { context.unbindService(this) }
                started = false
                links.toList().also { links.clear() }
            }
            if (lost.isNotEmpty()) CodaLogger.event(LogModule.IPC, "worker.disconnected", LogLevel.WARN)
            // One failing owner must not strand other pending IPC futures.
            lost.forEach { link -> runCatching { link.lost() } }
        }
    }

    private inner class Link(val binding: Binding, private val onDeath: () -> Unit) : LxLink {
        private val id = ids.incrementAndGet()
        val ready = CompletableFuture<ILxService>()
        private val pending = AtomicReference<CompletableFuture<LxIpc.Packet>?>()
        @Volatile override var alive = true
            private set

        init { binding.attach(this) }

        override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
            if (!alive) throw LxDisconnected()
            if (payload.size > LxIpc.MAX_INPUT || metadata.length > 8192) throw LxRequestTimeout()
            val future = CompletableFuture<LxIpc.Packet>()
            check(pending.compareAndSet(null, future))
            try {
                binding.start()
                val remote = ready.before(deadlineNs)
                val callback = object : ILxReply.Stub() {
                    override fun complete(status: Int, length: Int, small: ByteArray?, pipe: ParcelFileDescriptor?) {
                        if (!future.complete(LxIpc.Packet(status, length, small, pipe))) pipe?.close()
                    }
                }
                val span = CodaLogger.current()
                LxIpc.send(payload, deadlineNs, { alive }) { length, small, pipe ->
                    synchronized(gate) {
                        if (!alive || current !== binding) throw LxDisconnected()
                        val token = LxTraceContext.encode(span)
                        if (token == null) {
                            if (operation == "probe") throw LxDisconnected()
                            remote.execute(id, deadlineNs, operation, metadata, length, small, pipe, callback)
                        } else {
                            remote.executeTraced(id, deadlineNs, operation, metadata, length, small, pipe, callback, token)
                        }
                    }
                }
                val packet = future.before(deadlineNs)
                return LxIpc.result(packet.status, packet.read(LxIpc.MAX_REPLY, deadlineNs) { alive })
            } catch (_: RemoteException) {
                binding.disconnect()
                throw LxDisconnected()
            } catch (_: java.io.InterruptedIOException) {
                throw InterruptedException()
            } catch (_: android.system.ErrnoException) {
                throw LxDisconnected()
            } finally {
                pending.compareAndSet(future, null)
                future.cancel(false)
                // Includes delivery racing a timeout or thread interruption.
                future.whenComplete { packet, _ -> packet?.close() }
            }
        }

        fun lost() {
            if (!alive) return
            abort()
            onDeath()
        }

        private fun abort() {
            alive = false
            ready.completeExceptionally(LxDisconnected())
            pending.get()?.completeExceptionally(LxDisconnected())
        }

        override fun close() {
            synchronized(gate) {
                if (!alive) return
                abort()
                if (!ready.isCompletedExceptionally) runCatching { ready.getNow(null)?.release(id) }
                binding.links.remove(this)
                if (binding.links.isEmpty()) binding.disconnect()
            }
        }
    }
}

internal fun <T> java.util.concurrent.Future<T>.before(deadlineNs: Long): T {
    val ns = deadlineNs - System.nanoTime()
    if (ns <= 0) throw LxRequestTimeout()
    return try {
        get(ns, TimeUnit.NANOSECONDS)
    } catch (_: TimeoutException) {
        throw LxRequestTimeout()
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    }
}
