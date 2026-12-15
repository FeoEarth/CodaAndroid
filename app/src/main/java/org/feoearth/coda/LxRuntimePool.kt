// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal open class LxDisconnected : IOException("脚本隔离进程已断开，请重试")

/** A closed host detected before acquiring the JS turn. */
internal class LxStaleSession : LxDisconnected()

internal interface LxLink : AutoCloseable {
    val alive: Boolean
    fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray
}

/**
 * A lease covers a whole load or URL lookup, including HTTP waits. Eviction
 * therefore never steals an executing VM or a pending JS callback. Only a
 * logical script session survives eviction, and it boots from source on demand.
 */
internal class LxRuntimePool(
    private val idleMs: Long = 60_000,
    private val connect: (onDeath: () -> Unit) -> LxLink,
) {
    companion object {
        const val MAX_RUNTIMES = 4
        private val reaper = ScheduledThreadPoolExecutor(1) { task ->
            scriptThread(task, "coda-lx-idle")
        }.apply { removeOnCancelPolicy = true }
    }

    private val gate = Object()
    private val resident = linkedSetOf<Session>()

    inner class Session(private val onDeath: () -> Unit = {}) : AutoCloseable {
        private var closed = false
        private var active = false
        private var link: LxLink? = null
        private var expiry: java.util.concurrent.ScheduledFuture<*>? = null
        private var generation = 0L

        private fun acquire(deadlineNs: Long): LxLink = synchronized(gate) {
            while (!closed && link == null && resident.size >= MAX_RUNTIMES) {
                val oldest = resident.firstOrNull { !it.active }
                if (oldest != null) {
                    oldest.evict()
                    break
                }
                val remaining = deadlineNs - System.nanoTime()
                if (remaining <= 0) throw IOException("脚本运行环境繁忙")
                TimeUnit.NANOSECONDS.timedWait(gate, remaining)
            }
            if (closed) throw LxDisconnected()
            check(!active)
            expiry?.cancel(false)
            expiry = null
            val current = link ?: run {
                val token = ++generation
                connect {
                    val lost = synchronized(gate) {
                        if (generation != token || closed) false else {
                            closed = true
                            evict()
                            true
                        }
                    }
                    if (lost) onDeath()
                }.also { connected ->
                    if (closed || generation != token || !connected.alive) {
                        runCatching { connected.close() }
                        throw LxDisconnected()
                    }
                    link = connected
                }
            }
            resident.add(this)
            active = true
            current
        }

        fun <T> useLink(deadlineNs: Long, block: (LxLink) -> T): T {
            val acquired = acquire(deadlineNs)
            try {
                if (!acquired.alive) throw LxDisconnected()
                return block(acquired)
            } finally {
                synchronized(gate) {
                    active = false
                    if (!closed) {
                        resident.remove(this)
                        resident.add(this)
                        val token = ++idleToken
                        expiry = reaper.schedule({
                            synchronized(gate) {
                                if (!active && idleToken == token) evict()
                            }
                        }, idleMs, TimeUnit.MILLISECONDS)
                    }
                    gate.notifyAll()
                }
            }
        }

        private var idleToken = 0L

        private fun evict() {
            generation++
            idleToken++
            expiry?.cancel(false)
            expiry = null
            resident.remove(this)
            val old = link
            link = null
            gate.notifyAll()
            if (old != null) runCatching { old.close() }
        }

        override fun close() = synchronized(gate) {
            if (!closed) {
                closed = true
                evict()
            }
        }
    }
}

internal fun scriptThread(task: Runnable, name: String): Thread =
    Thread(task, name).apply {
        isDaemon = true
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            CodaLogger.event(LogModule.QUICKJS, "thread.failure", LogLevel.ERROR, error = error)
        }
    }
