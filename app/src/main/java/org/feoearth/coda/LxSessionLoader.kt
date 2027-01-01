// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One producer per source generation. Admission and publication share the source
 * lock, but waiting, persistence, Binder work and JS execution never hold it. */
internal class LxSessionLoader(
    private val lock: Any,
    private val state: LxRuntimeGate,
    private val journal: LxAttemptJournal,
    private val pendingOrigins: (String) -> List<String>,
    private val publish: (String) -> Unit,
    private val blocked: (String) -> Unit,
    private val budgetMs: Long = LxBudget.INIT_MS,
) : AutoCloseable {
    class Flight(
        val id: String, val generation: Long, priority: LxRequestPriority, val deadlineNs: Long,
    ) {
        val result = CompletableFuture<LxScriptHost?>()
        val priority = LxRequestPriorityState(priority)
        var host: LxScriptHost? = null
        var work: FutureTask<Unit>? = null
        var timer: ScheduledFuture<*>? = null
    }

    // Separate from warm/measure callers and HTTP workers. Neither can starve its own producer.
    private val producers = ThreadPoolExecutor(
        LxRuntimePool.MAX_RUNTIMES, LxRuntimePool.MAX_RUNTIMES, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(16), { task -> scriptThread(task, "coda-lx-init") },
    ).apply { allowCoreThreadTimeOut(true) }
    private val timer = ScheduledThreadPoolExecutor(1) { task -> scriptThread(task, "coda-lx-deadline") }
        .apply { removeOnCancelPolicy = true }
    private val flights = mutableMapOf<String, Flight>()
    private val ready = mutableMapOf<String, LxScriptHost>()
    private var closed = false

    fun live(id: String, fingerprint: String) = synchronized(lock) {
        ready[id]?.takeIf { !it.broken && it.fingerprint == fingerprint && state.phase(id) == LxRuntimeGate.Phase.Ready }
    }

    fun invalidated(id: String, host: LxScriptHost) {
        val lost = synchronized(lock) {
            if (ready[id] === host) {
                ready.remove(id)
                state.release(id)
                publish(id)
            }
            flights[id]?.takeIf { it.host === host && host.disconnected && settle(it, LxDisconnected()) }
        }
        if (lost != null) stop(lost)
    }

    fun start(
        id: String, fingerprint: String, force: Boolean, priority: LxRequestPriority,
        create: () -> LxScriptHost, load: (LxScriptHost, Flight) -> LxLoad,
        commit: (LxScriptHost, LxLoad) -> Boolean,
    ): Flight? = synchronized(lock) {
        if (closed) throw LxDisconnected()
        val admission = state.begin(id, fingerprint, force)
        if (admission is LxRuntimeGate.Admission.Reject) {
            publish(id)
            return null
        }
        if (admission is LxRuntimeGate.Admission.Join) {
            val existing = flights[id]
            if (existing != null && existing.generation == admission.generation && !existing.result.isDone) {
                existing.priority.promote(priority)
                return existing
            }
            // Defensive repair if an old owner disappeared before it registered work.
            state.release(id)
            publish(id)
            throw LxDisconnected()
        }
        val generation = (admission as LxRuntimeGate.Admission.Lead).generation
        retire(id)
        val flight = Flight(id, generation, priority, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs))
        flights[id] = flight
        try {
            val run = tracedTask { produce(flight, create, load, commit) }
            val expire = tracedTask { expire(flight) }
            val task = FutureTask<Unit> { run() }
            flight.work = task
            flight.timer = timer.schedule({ expire() }, flight.deadlineNs - System.nanoTime(), TimeUnit.NANOSECONDS)
            publish(id)
            if (flights[id] === flight) producers.execute(task)
        } catch (error: Throwable) {
            reportOpenSessionFailureAndRethrow(error) { settle(flight, it) }
        }
        flight
    }

    /** No subscriber, including the first one, owns or can cancel the producer. */
    fun awaitShared(flight: Flight): LxScriptHost? {
        val subscriber = flight.result.thenApply { it }
        val detach = LxRequestCancellation.track { subscriber.cancel(false) }
        try {
            val remaining = (flight.deadlineNs - System.nanoTime()).coerceAtLeast(0)
            return subscriber.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LxQueryCancelled()
        } catch (_: CancellationException) {
            throw LxQueryCancelled()
        } catch (_: TimeoutException) {
            // The watchdog might itself be delayed. A waiter can settle only this
            // exact generation, and only at its original absolute deadline.
            expire(flight)
            return completed(flight)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            detach()
            subscriber.cancel(false)
        }
    }

    private fun completed(flight: Flight): LxScriptHost? = try {
        flight.result.getNow(null)
    } catch (error: java9.util.concurrent.CompletionException) {
        throw error.cause ?: error
    }

    private fun produce(
        flight: Flight, create: () -> LxScriptHost, load: (LxScriptHost, Flight) -> LxLoad,
        commit: (LxScriptHost, LxLoad) -> Boolean,
    ) {
        val id = flight.id
        var host: LxScriptHost? = null
        try {
            journal.begin(id, flight.generation) { !flight.result.isDone }
            if (flight.result.isDone) return
            if (System.nanoTime() >= flight.deadlineNs) return expire(flight)
            val created = create()
            host = created
            synchronized(lock) {
                if (flights[id] !== flight) return
                flight.host = created
            }
            val loaded = load(created, flight)
            synchronized(lock) {
                if (flights[id] !== flight) return
                if (System.nanoTime() >= flight.deadlineNs) throw LxRequestTimeout("脚本加载超时")
                if (created.broken) throw LxDisconnected()
                val enabled = commit(created, loaded)
                when {
                    loaded.failure != null -> state.fail(id, flight.generation, loaded.failure, isolate = false)
                    !enabled -> state.release(id)
                    state.succeed(id, flight.generation) -> {
                        ready[id] = created
                        host = null // ownership transferred to the session
                    }
                    else -> throw LxDisconnected()
                }
                complete(flight, ready[id], null)
            }
            LxLog.phase("load", id, if (loaded.failure == null) "ready" else "script-failed")
        } catch (error: Throwable) {
            val failure = when (error) {
                is InterruptedException -> LxQueryCancelled()
                is CancellationException -> error.asLxInterruption()
                is Exception -> error
                else -> LxEngineFault(error)
            }
            if (synchronized(lock) { settle(flight, failure) }) LxLog.failure("load", id, failure)
            if (error !is Exception) throw error
        } finally {
            // Even a faulty cleanup or a failed marker write cannot strand a waiter.
            synchronized(lock) { if (flights[id] === flight) settle(flight, LxDisconnected()) }
            try { dispose(id, host) } finally { journal.end(id, flight.generation) }
        }
    }

    /** The sole terminal transition for an owned failure. Call while holding lock. */
    private fun settle(flight: Flight, error: Exception): Boolean {
        val id = flight.id
        if (flights[id] !== flight) return false
        val pending = pendingOrigins(id)
        val waiting = pending.isNotEmpty() || flight.host?.awaitingApproval == true
        val reason = if (waiting && error !is CustomSourceApprovalRequired) {
            "请先授权音源访问 ${pending.joinToString("、")}".trim()
        } else error.message ?: "脚本加载失败"
        when (error) {
            is SourceHttpBlocked, is LxQueryCancelled -> state.release(id)
            else -> state.fail(id, flight.generation, reason,
                isolateLoadFailure(error, waiting) && flight.host != null)
        }
        complete(flight, null, error)
        return true
    }

    private fun complete(flight: Flight, value: LxScriptHost?, error: Exception?) {
        flights.remove(flight.id)
        flight.timer?.cancel(false)
        try {
            if (error is SourceHttpBlocked) blocked(flight.id) else publish(flight.id)
        } finally {
            if (error == null) flight.result.complete(value) else flight.result.completeExceptionally(error)
        }
    }

    private fun expire(flight: Flight) {
        val error = LxRequestTimeout("脚本加载超时")
        if (!synchronized(lock) { settle(flight, error) }) return
        stop(flight)
        LxLog.failure("load", flight.id, error)
    }

    private fun stop(flight: Flight) {
        flight.work?.let { it.cancel(true); producers.remove(it) }
        // The worker may be stuck in a foreign call. Clear its advisory marker
        // without waiting for it or doing preference I/O under the gate/watchdog.
        if (flight.host != null) {
            Dispatchers.IO.asExecutor().execute { journal.end(flight.id, flight.generation) }
            dispose(flight.id, flight.host)
        }
    }

    private fun retire(id: String) {
        flights.remove(id)?.let { previous ->
            previous.timer?.cancel(false)
            previous.result.completeExceptionally(LxQueryCancelled())
            stop(previous)
        }
        dispose(id, ready.remove(id))
    }

    // A retired lease has no ownership of the new generation. Even a failing
    // release callback must not abort the new owner's watchdog registration.
    private fun dispose(id: String, host: LxScriptHost?) {
        try {
            host?.close()
        } catch (failure: Exception) {
            LxLog.failure("release", id, failure)
        }
    }

    fun release(id: String) = synchronized(lock) {
        state.release(id)
        retire(id)
        publish(id)
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            (flights.keys + ready.keys).forEach(::release)
        }
        timer.shutdownNow()
        producers.shutdownNow()
    }
}
