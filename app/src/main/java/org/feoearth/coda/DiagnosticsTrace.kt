// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** Capture at submission, including for work that waits in the source scheduler. */
internal fun <T> tracedTask(task: () -> T): () -> T {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return task
    val trace = CodaLogger.current() ?: return task
    return { CodaLogger.withTrace(trace, task) }
}

internal fun Executor.executeTraced(block: () -> Unit) {
    val task = tracedTask(block)
    execute { task() }
}

internal fun ExecutorService.submitTraced(block: () -> Unit): Future<*> {
    val task = tracedTask(block)
    return submit { task() }
}

/**
 * A fresh, parent-issued identifier for one turn. Never part of script metadata, HTTP
 * headers, persisted source data or the worker's response. The one-shot reply binder
 * already identifies the span. No data supplied by a worker is trusted as a trace ID.
 */
internal object LxTraceContext {
    fun encode(trace: LogTrace?): String? {
        if (trace == null || !CodaLogger.enabled() || trace.generation != CodaLogger.generation || !trace.valid()) return null
        return trace.traceId + trace.spanId + trace.parentId.orEmpty()
    }

    fun decode(token: String): LogTrace? {
        if (token.length != 48 && token.length != 64) return null
        if (!token.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return LogTrace(token.substring(0, 32), token.substring(32, 48), token.substring(48).ifEmpty { null })
    }

    fun operation(kind: String): String = when (kind) {
        "load" -> "worker.load"
        "call" -> "worker.call"
        "response" -> "worker.response"
        "timer" -> "worker.timer"
        "probe" -> "worker.probe"
        else -> "worker.turn"
    }
}

internal fun <T> tracedCallback(callback: (T) -> Unit): (T) -> Unit {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return callback
    val trace = CodaLogger.current() ?: return callback
    return { value -> CodaLogger.withTrace(trace) { callback(value) } }
}

/** Time the entire isolated turn, including binder queueing, transfer and execution. */
internal fun tracedTurn(link: LxLink, kind: String, info: String, bytes: ByteArray, deadline: Long): ByteArray {
    val span = CodaLogger.child()
    if (span == null) {
        if (kind == "probe") throw LxDisconnected()
        return try {
            link.execute(kind, info, bytes, deadline)
        } catch (failure: Exception) {
            if (CodaLogger.enabled(LogLevel.ERROR)) {
                logFailure(LogModule.QUICKJS, LxTraceContext.operation(kind), failure)
            }
            throw failure
        }
    }
    return CodaLogger.withTrace(span) {
        val started = System.nanoTime()
        CodaLogger.event(LogModule.IPC, "turn.send")
        try {
            link.execute(kind, info, bytes, deadline).also {
                CodaLogger.event(LogModule.QUICKJS, LxTraceContext.operation(kind),
                    elapsedMs = (System.nanoTime() - started) / 1_000_000)
            }
        } catch (failure: Exception) {
            logFailure(LogModule.QUICKJS, LxTraceContext.operation(kind), failure, started)
            throw failure
        }
    }
}

/** Shared outcome policy across the scheduler, resolver, script bridge and network.
 * Never persist error text. Race losers have a single summary at settlement. */
internal fun logFailure(
    module: LogModule, stage: String, error: Throwable, startedNs: Long = 0L,
    trace: LogTrace? = null, candidate: Boolean = false,
) {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return
    val kind = classifyPlaybackFailure(error)
    val level = when (kind) {
        PlaybackFailureKind.Cancelled -> if (candidate) LogLevel.DEBUG else LogLevel.INFO
        PlaybackFailureKind.Unavailable -> LogLevel.INFO
        PlaybackFailureKind.Timeout -> LogLevel.WARN
        else -> if (candidate) LogLevel.WARN else LogLevel.ERROR
    }
    if (!CodaLogger.enabled(level)) return
    val suffix = when (kind) {
        PlaybackFailureKind.Cancelled -> "cancelled"
        PlaybackFailureKind.Unavailable -> "unavailable"
        PlaybackFailureKind.Timeout -> "timeout"
        else -> "failed"
    }
    CodaLogger.event(module, "$stage.$suffix", level, trace = trace,
        error = if (level == LogLevel.ERROR || level == LogLevel.WARN) error else null,
        elapsedMs = if (startedNs == 0L) null else (System.nanoTime() - startedNs) / 1_000_000)
}

/** One terminal event per operation. Cancellation and business exceptions keep their original semantics. */
internal inline fun <T> loggedOperation(module: LogModule, name: String, work: () -> T): T {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return work()
    return CodaLogger.withTrace(CodaLogger.child()) {
        val started = if (CodaLogger.enabled()) System.nanoTime() else 0L
        if (started != 0L) CodaLogger.event(module, "$name.start")
        try {
            work().also {
                if (started != 0L && CodaLogger.enabled()) {
                    CodaLogger.event(module, name, elapsedMs = (System.nanoTime() - started) / 1_000_000)
                }
            }
        } catch (error: Exception) {
            logFailure(module, name, error, started, candidate = module == LogModule.PLAYBACK)
            throw error
        }
    }
}
