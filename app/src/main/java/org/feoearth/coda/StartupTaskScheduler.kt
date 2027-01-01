// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.PriorityQueue

internal fun startupHostForeground(isStarted: Boolean, isDestroyed: Boolean, isFinishing: Boolean): Boolean =
    isStarted && !isDestroyed && !isFinishing

/** Work admitted only after the first frame has been presented and the host is foreground. */
internal class StartupTaskScheduler(
    private val scope: CoroutineScope,
    private val onFinished: ((key: String, elapsedNanos: Long, failed: Boolean) -> Unit)? = null,
) {
    internal enum class Priority {
        PLAYBACK_SESSION,
        ACCOUNT_RESTORATION,
        DOWNLOAD_RECOVERY,
        PLAYBACK_PREFERENCES,
        OPTIONAL_PREWARM,
    }

    private data class Task(
        val key: String,
        val priority: Priority,
        val sequence: Long,
        val work: suspend () -> Unit,
    )

    private val lock = Any()
    private val pending = PriorityQueue<Task>(
        11,
        compareBy<Task>({ it.priority.ordinal }, { it.sequence }),
    )
    private val failedPending = ArrayList<Task>()
    private val registered = HashSet<String>()
    private val completed = HashSet<String>()
    private var nextSequence = 0L
    private var firstFramePresented = false
    private var foreground = false
    private var runner: Job? = null

    fun enqueue(key: String, priority: Priority, work: suspend () -> Unit) {
        synchronized(lock) {
            if (!registered.add(key)) return
            pending += Task(key, priority, nextSequence++, work)
        }
        startDrainIfReady()
    }

    fun markFirstFramePresented() {
        CodaLogger.event(LogModule.UI, "frame.first")
        synchronized(lock) { firstFramePresented = true }
        startDrainIfReady()
    }

    fun setForeground(value: Boolean) {
        val active = synchronized(lock) {
            val enteringForeground = value && !foreground
            foreground = value
            if (enteringForeground && failedPending.isNotEmpty()) {
                pending.addAll(failedPending)
                failedPending.clear()
            }
            if (value) null else runner
        }
        active?.cancel()
        if (value) startDrainIfReady()
    }

    internal fun isCompleted(key: String): Boolean = synchronized(lock) { key in completed }

    private fun startDrainIfReady() {
        val job = synchronized(lock) {
            if (!foreground || !firstFramePresented || pending.isEmpty() || runner?.isActive == true) return
            scope.launch(CodaLogger.context(), start = CoroutineStart.LAZY) { drain() }.also { runner = it }
        }
        job.invokeOnCompletion {
            synchronized(lock) { if (runner === job) runner = null }
            startDrainIfReady()
        }
        job.start()
    }

    private suspend fun drain() {
        while (true) {
            val task = synchronized(lock) {
                if (!foreground || !firstFramePresented) return
                pending.poll()
            } ?: return
            val startedAt = if (CodaLogger.enabled() || onFinished != null) System.nanoTime() else 0L
            fun finish(failed: Boolean) {
                val level = if (failed) LogLevel.ERROR else LogLevel.INFO
                if (onFinished == null && !CodaLogger.enabled(level)) return
                val elapsed = if (startedAt == 0L) 0L else (System.nanoTime() - startedAt).coerceAtLeast(0L)
                onFinished?.invoke(task.key, elapsed, failed)
                CodaLogger.event(LogModule.APP, "startup.${task.priority.name}", level, elapsedMs = elapsed / 1_000_000L)
            }
            try {
                task.work()
                synchronized(lock) { completed += task.key }
                finish(false)
            } catch (cancelled: CancellationException) {
                synchronized(lock) { pending += task }
                finish(false)
                throw cancelled
            } catch (error: Exception) {
                synchronized(lock) { failedPending += task }
                finish(true)
            }
            yield()
        }
    }
}
