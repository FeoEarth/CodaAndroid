// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun Throwable.ipcFailureCode() = when {
    pluginCancelled() -> "cancelled"
    this is LxRequestTimeout || this is java.util.concurrent.TimeoutException -> "timeout"
    this is DeadObjectException -> "runtime_lost"
    this is java.util.concurrent.RejectedExecutionException -> "busy"
    this is PluginFailure -> code
    else -> "host-error"
}

internal interface PluginEngine {
    fun running(key: String): Boolean
    fun registration(key: String, source: String): JSONObject?
    fun activate(key: String, manifest: JSONObject, directory: File, bridge: CodaBridge): JSONObject
    fun invoke(key: String, source: String, capability: String, member: String, args: JSONArray): Any?
    fun stop(key: String)
}

/** The app holds callbacks and consent, never a JS context. One binding per generation
 * prevents a reconnect or late response from taking over a replacement's authority. */
internal class CodaRuntime(private val context: Context) : PluginEngine {
    private val sessions = ConcurrentHashMap<String, Connection>()
    private val callbacks = ThreadPoolExecutor(4, 16, 20, TimeUnit.SECONDS, ArrayBlockingQueue(256)) {
        task -> scriptThread(task, "coda-v1-host")
    }.apply { allowCoreThreadTimeOut(true) }

    override fun running(key: String): Boolean = sessions[key]?.calls?.active == true

    override fun registration(key: String, source: String): JSONObject? = sessions[key]?.calls?.registration(source)

    override fun activate(key: String, manifest: JSONObject, directory: File, bridge: CodaBridge): JSONObject {
        check(RuntimeSafety.mode.extensions)
        val parsed = PluginManifest.parse(manifest)
        val session = Connection(key, parsed, bridge)
        check(sessions.putIfAbsent(key, session) == null)
        try {
            val device = JSONObject().put("platform", "android").put("osVersion", Build.VERSION.RELEASE)
                .put("appVersion", BuildConfig.VERSION_NAME).put("language", Locale.getDefault().toLanguageTag())
                .put("deviceId", bridge.deviceId)
            val payload = CodaWire.load(parsed, directory, device)
            session.bind()
            return session.calls.activate(payload)
        } catch (error: Exception) {
            // Local setup errors and rejected activation promises already reach the start span.
            session.calls.close("cancelled")
            throw error
        }
    }

    override fun invoke(key: String, source: String, capability: String, member: String, args: JSONArray): Any? {
        val calls = sessions[key]?.calls ?: throw CodaCalls.lost()
        return calls.invoke(source, capability, member, args)
    }

    override fun stop(key: String) {
        sessions[key]?.calls?.close("cancelled")
    }

    private inner class Connection(
        val key: String, manifest: PluginManifest, bridge: CodaBridge,
    ) : ServiceConnection, IBinder.DeathRecipient {
        val calls = CodaCalls(manifest, bridge, ::send, ::disconnect)
        private val ready = CompletableFuture<ICodaService>()
        private var bound = false
        private var service: ICodaService? = null

        @Synchronized fun bind() {
            calls.checkActive()
            bound = true
            if (!context.bindService(Intent(context, CodaIsolatedService::class.java), this, Context.BIND_AUTO_CREATE))
                throw PluginFailure("host-error", "无法连接插件服务")
        }

        @Synchronized override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!calls.active || !bound) return
            try {
                binder.linkToDeath(this, 0)
                val remote = ICodaService.Stub.asInterface(binder)
                service = remote
                ready.complete(remote)
            } catch (error: Exception) {
                calls.close(error.ipcFailureCode())
            }
        }
        override fun onNullBinding(name: ComponentName) = calls.close("host-error")
        override fun onBindingDied(name: ComponentName) = calls.close()
        override fun onServiceDisconnected(name: ComponentName) = calls.close()
        override fun binderDied() = calls.close()

        private fun send(operation: String, data: ByteArray) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            val remote = ready.before(deadline)
            LxIpc.send(data, deadline, { calls.active }) { length, small, pipe ->
                val target = synchronized(this) {
                    calls.checkActive()
                    if (service !== remote) throw CodaCalls.lost()
                    remote
                }
                target.dispatch(host, operation, length, small, pipe)
            }
        }

        private val host = object : ICodaHost.Stub() {
            override fun failed(code: String) = calls.close(code)

            override fun request(method: String, sequence: Int, length: Int, small: ByteArray?,
                                 pipe: ParcelFileDescriptor?, reply: ILxReply) {
                val packet = LxIpc.Packet(LxIpc.OK, length, small, pipe)
                val replied = java.util.concurrent.atomic.AtomicBoolean(false)
                fun completeFailure() {
                    if (replied.compareAndSet(false, true)) {
                        runCatching { reply.complete(LxIpc.DISCONNECTED, 0, byteArrayOf(), null) }
                    }
                }
                try {
                    callbacks.execute {
                        packet.use {
                            if (!calls.active) {
                                completeFailure()
                                return@use
                            }
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            try {
                                val input = packet.read(CodaWire.LIMIT, deadline) { calls.active }
                                val output = calls.request(method, sequence, input).toByteArray()
                                require(output.size <= CodaWire.LIMIT)
                                LxIpc.send(output, deadline, { calls.active }) { size, inline, descriptor ->
                                    if (replied.compareAndSet(false, true)) {
                                        reply.complete(LxIpc.OK, size, inline, descriptor)
                                    } else {
                                        descriptor?.close()
                                    }
                                }
                            } catch (error: Exception) {
                                calls.close(error.ipcFailureCode())
                                completeFailure()
                            } finally {
                                completeFailure()
                            }
                        }
                    }
                } catch (error: Exception) {
                    packet.close()
                    calls.close(error.ipcFailureCode())
                    completeFailure()
                }
            }
        }

        @Synchronized private fun disconnect() {
            sessions.remove(key, this)
            ready.completeExceptionally(requireNotNull(calls.failure))
            service?.let {
                runCatching { it.release(host) }
                runCatching { it.asBinder().unlinkToDeath(this, 0) }
            }
            service = null
            if (bound) runCatching { context.unbindService(this) }
            bound = false
        }
    }
}
