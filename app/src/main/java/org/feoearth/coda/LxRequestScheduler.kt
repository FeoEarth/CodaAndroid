// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.Collections
import java.util.IdentityHashMap

internal enum class LxRequestPriority {
    Playback, Download, Probe, Measure, Initialize;

    internal val rank: Int get() = when (this) {
        Playback -> 0
        Download -> 1
        Probe -> 2
        Measure -> 3
        Initialize -> 4
    }
}

/** Priority shared by coalesced work; queued tasks are promoted when an urgent subscriber joins. */
internal class LxRequestPriorityState(
    initial: LxRequestPriority,
    private val promoteTask: (Future<*>, LxRequestPriority) -> Unit = { task, priority ->
        LxRequestScheduler.promote(task, priority)
    },
) {
    private val gate = Any()
    private var current = initial
    private val tasks = linkedSetOf<Future<*>>()

    fun current(): LxRequestPriority = synchronized(gate) { current }

    fun promote(priority: LxRequestPriority) {
        val queued = synchronized(gate) {
            tasks.removeIf { it.isDone }
            if (priority.rank >= current.rank) return
            current = priority
            tasks.filterNot { it.isDone }
        }
        queued.forEach { promoteTask(it, priority) }
    }

    internal fun register(task: Future<*>) {
        val priority = synchronized(gate) {
            tasks.removeIf { it.isDone }
            tasks.add(task)
            current
        }
        promoteTask(task, priority)
    }
}

/** Bounded HTTP work queue; cooldown/retry timers do not occupy its workers. */
internal class LxPriorityRequestScheduler(
    private val maxConcurrent: Int,
    private val maxQueued: Int = 256,
) {
    private val gate = Any()
    private val requestGate = Any()
    private val sequence = AtomicLong()
    private val threadSequence = AtomicLong()
    private val workers = ThreadPoolExecutor(
        maxConcurrent,
        maxConcurrent,
        0L,
        TimeUnit.MILLISECONDS,
        PriorityBlockingQueue(),
        { task -> Thread(task, "coda-lx-request-${threadSequence.incrementAndGet()}").apply { isDaemon = true } },
    )
    private val timer = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "coda-lx-request-delay").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val coalesced = HashMap<String, Execution<*>>()

    init {
        require(maxConcurrent > 0)
        require(maxQueued > 0)
    }

    private inner class Scheduled<T>(
        @Volatile var rank: Int,
        private val order: Long,
        callable: Callable<T>,
        private val onComplete: (Result<T>) -> Unit,
    ) : FutureTask<T>(callable), Comparable<Runnable> {
        override fun compareTo(other: Runnable): Int {
            val queued = other as? Scheduled<*> ?: return 0
            return compareValues(rank, queued.rank).takeIf { it != 0 } ?: compareValues(order, queued.order)
        }

        override fun done() {
            val result = try {
                Result.success(get())
            } catch (error: ExecutionException) {
                Result.failure(error.cause ?: error)
            } catch (error: CancellationException) {
                Result.failure(error)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                Result.failure(error)
            } catch (error: Throwable) {
                Result.failure(error)
            }
            runCatching { onComplete(result) }
        }
    }

    /** A subscriber has its own Future and callback; cancelling it only detaches that subscriber. */
    private inner class Subscription<T>(
        private val execution: Execution<T>,
        private val onComplete: (Result<T>) -> Unit,
    ) : Future<T> {
        private val result = CompletableFuture<T>()

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            if (!result.cancel(false)) return false
            execution.detach(this, mayInterruptIfRunning)
            notifyComplete(Result.failure(CancellationException("请求订阅已取消")))
            return true
        }

        override fun isCancelled(): Boolean = result.isCancelled
        override fun isDone(): Boolean = result.isDone
        override fun get(): T = result.get()
        override fun get(timeout: Long, unit: TimeUnit): T = result.get(timeout, unit)
        fun promote(priority: LxRequestPriority) = execution.promote(priority)
        fun start() = execution.start()

        fun complete(outcome: Result<T>) {
            if (result.isDone) return
            if (outcome.isSuccess) result.complete(outcome.getOrThrow())
            else result.completeExceptionally(outcome.exceptionOrNull() ?: IOException("自定义音源请求失败"))
            if (!result.isCancelled) notifyComplete(outcome)
        }

        private fun notifyComplete(outcome: Result<T>) = runCatching { onComplete(outcome) }
    }

    private inner class Execution<T>(
        private val key: String,
        initialPriority: LxRequestPriority,
        private val deadlineNs: Long,
        private val maxAttempts: Int,
        private val block: () -> T,
        private val onNoSubscribers: () -> Unit,
        private val retryDelayMs: (Throwable, Int) -> Long?,
    ) {
        private val subscribers = linkedSetOf<Subscription<T>>()
        @Volatile private var priority = initialPriority
        @Volatile private var active: Scheduled<T>? = null
        @Volatile private var delayed: ScheduledFuture<*>? = null
        private var attempts = 0
        private var finished = false

        fun subscribe(onComplete: (Result<T>) -> Unit): Subscription<T> = synchronized(requestGate) {
            Subscription(this, onComplete).also { subscribers += it }
        }

        fun promote(next: LxRequestPriority) {
            val queued = synchronized(requestGate) {
                if (finished || next.rank >= priority.rank) return
                priority = next
                active
            }
            queued?.let { promote(it, next) }
        }

        fun start() = queueAttempt()

        fun subscriberCount(): Int = synchronized(requestGate) { subscribers.size }

        private fun queueAttempt() {
            var failure: Throwable? = null
            synchronized(requestGate) {
                if (finished || subscribers.isEmpty()) return
                if (System.nanoTime() >= deadlineNs) {
                    failure = LxRequestTimeout("等待自定义音源服务恢复超时")
                } else if (active != null) {
                    return
                } else {
                    val next = Scheduled(priority.rank, sequence.getAndIncrement(), Callable {
                        synchronized(requestGate) {
                            if (finished || subscribers.isEmpty()) throw CancellationException("请求已取消")
                            attempts += 1
                        }
                        block()
                    }) { result -> attemptFinished(result) }
                    active = next
                    try {
                        synchronized(gate) {
                            if (workers.queue.size >= maxQueued) throw RejectedExecutionException("自定义音源请求队列已满")
                            workers.execute(next)
                        }
                    } catch (error: Throwable) {
                        active = null
                        failure = error
                    }
                }
            }
            if (failure != null) {
                val error = failure!!
                if (error is RejectedExecutionException && attempts > 0) scheduleRetry(25L)
                else finish(Result.failure(error))
            }
        }

        private fun attemptFinished(outcome: Result<T>) {
            var retryDelay: Long? = null
            var finish: Result<T>? = null
            synchronized(requestGate) {
                if (finished) return
                active = null
                if (outcome.isSuccess) {
                    finish = outcome
                } else {
                    val error = outcome.exceptionOrNull() ?: IOException("自定义音源请求失败")
                    val wait = retryDelayMs(error, attempts)
                    val coolingOnly = error is LxServiceCoolingDown
                    val remainingNs = deadlineNs - System.nanoTime()
                    val waitNs = wait?.let { TimeUnit.MILLISECONDS.toNanos(it) }
                    if (wait != null && (attempts < maxAttempts || coolingOnly) &&
                        remainingNs > 0L && waitNs != null && waitNs < remainingNs) {
                        retryDelay = wait.coerceAtLeast(1L)
                    } else {
                        finish = Result.failure(terminal(error))
                    }
                }
            }
            if (finish != null) finish(finish!!)
            else retryDelay?.let(::scheduleRetry)
        }

        private fun scheduleRetry(delayMs: Long) {
            synchronized(requestGate) {
                if (finished || subscribers.isEmpty()) return
                delayed?.cancel(false)
                delayed = timer.schedule({
                    synchronized(requestGate) { delayed = null }
                    queueAttempt()
                }, delayMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            }
        }

        fun detach(subscription: Subscription<T>, mayInterrupt: Boolean) {
            var cancelTask: Future<*>? = null
            synchronized(requestGate) {
                subscribers.remove(subscription)
                if (subscribers.isEmpty() && !finished) {
                    finished = true
                    delayed?.cancel(false)
                    delayed = null
                    cancelTask = active
                    active = null
                    if (coalesced[key] === this) coalesced.remove(key)
                }
            }
            if (cancelTask != null) runCatching(onNoSubscribers)
            cancelTask?.let { cancelScheduled(it, mayInterrupt) }
        }

        private fun finish(outcome: Result<T>) {
            val notify: List<Subscription<T>>
            synchronized(requestGate) {
                if (finished) return
                finished = true
                delayed?.cancel(false)
                delayed = null
                active = null
                notify = subscribers.toList()
                subscribers.clear()
                if (coalesced[key] === this) coalesced.remove(key)
            }
            notify.forEach { it.complete(outcome) }
        }

        private fun terminal(error: Throwable): Throwable = if (error is LxServiceCoolingDown) {
            LxServiceCooldown.denied(error.origin, error.status)
        } else error
    }

    fun <T> submit(
        priority: LxRequestPriority,
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> {
        val task = Scheduled(priority.rank, sequence.getAndIncrement(), Callable(block), onComplete)
        synchronized(gate) {
            if (workers.queue.size >= maxQueued) throw RejectedExecutionException("自定义音源请求队列已满")
            workers.execute(task)
        }
        return task
    }

    /**
     * Subscribe to an identical in-flight request. The key must include all request parameters
     * and an authorization scope. Retry delays run on a timer, never on a request worker.
     */
    fun <T> submitCoalesced(
        key: String,
        priority: LxRequestPriority,
        deadlineNs: Long = Long.MAX_VALUE,
        maxAttempts: Int = 3,
        onNoSubscribers: () -> Unit = {},
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> = subscribeCoalesced(key, priority, deadlineNs, maxAttempts, onNoSubscribers, block,
        onComplete, startImmediately = true)

    /** Register a subscriber now, but defer starting a new execution until the caller opens the batch. */
    fun <T> submitCoalescedDeferred(
        key: String,
        priority: LxRequestPriority,
        deadlineNs: Long = Long.MAX_VALUE,
        maxAttempts: Int = 3,
        onNoSubscribers: () -> Unit = {},
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> = subscribeCoalesced(key, priority, deadlineNs, maxAttempts, onNoSubscribers, block,
        onComplete, startImmediately = false)

    private fun <T> subscribeCoalesced(
        key: String,
        priority: LxRequestPriority,
        deadlineNs: Long,
        maxAttempts: Int,
        onNoSubscribers: () -> Unit,
        block: () -> T,
        onComplete: (Result<T>) -> Unit,
        startImmediately: Boolean,
    ): Future<T> {
        require(maxAttempts > 0)
        val executionKey = "$key|deadline=$deadlineNs|attempts=$maxAttempts"
        var start: Execution<T>? = null
        val subscription: Subscription<T>
        synchronized(requestGate) {
            @Suppress("UNCHECKED_CAST")
            val existing = coalesced[executionKey] as? Execution<T>
            if (existing != null) {
                subscription = existing.subscribe(onComplete)
                existing.promote(priority)
            } else {
                if (coalesced.size >= maxQueued + maxConcurrent) {
                    throw RejectedExecutionException("自定义音源请求队列已满")
                }
                val execution = Execution(executionKey, priority, deadlineNs, maxAttempts, block, onNoSubscribers, ::retryDelayFor)
                coalesced[executionKey] = execution
                subscription = execution.subscribe(onComplete)
                start = execution
            }
        }
        if (startImmediately) start?.start()
        return subscription
    }

    fun startCoalesced(task: Future<*>) {
        (task as? Subscription<*>)?.start()
    }

    fun <T> execute(priority: LxRequestPriority, block: () -> T): T {
        val task = submit(priority, block)
        try {
            return task.get()
        } catch (_: InterruptedException) {
            cancel(task)
            Thread.currentThread().interrupt()
            throw LxQueryCancelled()
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is Exception) throw cause
            throw IOException("自定义音源请求失败", cause)
        }
    }

    fun cancel(task: Future<*>, mayInterruptIfRunning: Boolean = true): Boolean {
        if (task is Subscription<*>) return task.cancel(mayInterruptIfRunning)
        val cancelled = task.cancel(mayInterruptIfRunning)
        if (task is Runnable) workers.remove(task)
        return cancelled
    }

    private fun cancelScheduled(task: Future<*>, mayInterruptIfRunning: Boolean) {
        if (task is Runnable) {
            task.cancel(mayInterruptIfRunning)
            workers.remove(task)
        }
    }

    fun promote(task: Future<*>, priority: LxRequestPriority) {
        if (task is Subscription<*>) {
            task.promote(priority)
            return
        }
        val scheduled = task as? Scheduled<*> ?: return
        promote(scheduled, priority)
    }

    private fun promote(scheduled: Scheduled<*>, priority: LxRequestPriority) {
        synchronized(gate) {
            if (scheduled.isDone || priority.rank >= scheduled.rank) return
            val queued = workers.remove(scheduled)
            scheduled.rank = priority.rank
            if (queued) workers.execute(scheduled)
        }
    }

    private fun retryDelayFor(error: Throwable, attempts: Int): Long? = when (error) {
        is LxServiceCoolingDown -> LxServiceCooldown.remainingMs(error.origin).coerceAtLeast(1L)
        is LxServiceLimit -> if (error.status == 429) LxServiceCooldown.remainingMs(error.origin).coerceAtLeast(1L) else null
        is LxServiceUnavailable -> if (error.status in 502..504) LxServiceCooldown.remainingMs(error.origin).coerceAtLeast(1L) else null
        else -> if (isTransientNetworkFailure(error)) {
            200L shl (attempts - 1).coerceIn(0, 3)
        } else null
    }

    internal fun queuedCount(): Int = workers.queue.size

    internal fun inFlightSubscriberCount(key: String, deadlineNs: Long, maxAttempts: Int): Int =
        synchronized(requestGate) {
            val executionKey = "$key|deadline=$deadlineNs|attempts=$maxAttempts"
            (coalesced[executionKey] as? Execution<*>)?.subscriberCount() ?: 0
        }

    companion object {
        internal fun isTransientNetworkFailure(error: Throwable): Boolean {
            if (Thread.currentThread().isInterrupted) return false
            val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
            var cause: Throwable? = error
            var transientNetwork = false
            while (cause != null && visited.add(cause)) {
                when (cause) {
                    is CancellationException, is InterruptedException, is LxQueryCancelled -> return false
                    is SocketTimeoutException, is ConnectException, is NoRouteToHostException, is UnknownHostException ->
                        transientNetwork = true
                    is InterruptedIOException -> {
                        val message = cause.message.orEmpty().lowercase()
                        if (message.contains("cancel") || message.contains("closed") || message.contains("interrupt")) return false
                        if (message.contains("timeout") || message.contains("timed out")) transientNetwork = true
                        else return false
                    }
                    is SocketException -> {
                        val message = cause.message.orEmpty().lowercase()
                        if (message.contains("cancel") || message.contains("closed")) return false
                        transientNetwork = true
                    }
                }
                cause = cause.cause
            }
            return transientNetwork
        }
    }
}

internal object LxRequestScheduler {
    const val MAX_CONCURRENT = 4
    private val requests = LxPriorityRequestScheduler(maxConcurrent = MAX_CONCURRENT)

    fun <T> submit(
        priority: LxRequestPriority,
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> {
        val cancellation = LxRequestCancellation.current()
        return requests.submit(priority, tracedTask { LxRequestCancellation.with(cancellation, block) }, tracedCallback(onComplete))
    }

    fun <T> submit(
        priority: LxRequestPriorityState,
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> = submit(priority.current(), block, onComplete).also(priority::register)

    fun <T> submitCoalesced(
        key: String,
        priority: LxRequestPriorityState,
        deadlineNs: Long,
        maxAttempts: Int = 3,
        onNoSubscribers: () -> Unit = {},
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> {
        val cancellation = LxRequestCancellation.current()
        return requests.submitCoalesced(key, priority.current(), deadlineNs, maxAttempts, onNoSubscribers,
            tracedTask { LxRequestCancellation.with(cancellation, block) }, tracedCallback(onComplete))
        .also(priority::register)
    }

    fun <T> submitCoalescedDeferred(
        key: String,
        priority: LxRequestPriorityState,
        deadlineNs: Long,
        maxAttempts: Int = 3,
        onNoSubscribers: () -> Unit = {},
        block: () -> T,
        onComplete: (Result<T>) -> Unit = {},
    ): Future<T> {
        val cancellation = LxRequestCancellation.current()
        return requests.submitCoalescedDeferred(key, priority.current(), deadlineNs, maxAttempts, onNoSubscribers,
            tracedTask { LxRequestCancellation.with(cancellation, block) }, tracedCallback(onComplete))
            .also(priority::register)
    }

    fun startCoalesced(task: Future<*>) = requests.startCoalesced(task)

    fun <T> execute(priority: LxRequestPriority, block: () -> T): T = await(submit(priority, block), Long.MAX_VALUE)

    fun <T> execute(priority: LxRequestPriorityState, block: () -> T): T = await(submit(priority, block), Long.MAX_VALUE)

    fun <T> executeCoalesced(
        key: String,
        priority: LxRequestPriorityState,
        deadlineNs: Long,
        maxAttempts: Int = 1,
        block: () -> T,
    ): T {
        val producerCancellation = LxRequestCancellation()
        // Subscriber deadlines differ by arrival time; keep them out of the shared execution key.
        val task = requests.submitCoalesced(
            key, priority.current(), Long.MAX_VALUE, maxAttempts,
            onNoSubscribers = producerCancellation::cancel,
            block = tracedTask { LxRequestCancellation.with(producerCancellation, block) },
        ).also(priority::register)
        return await(task, deadlineNs)
    }

    private fun <T> await(task: Future<T>, deadlineNs: Long): T {
        val parent = LxRequestCancellation.current()
        val detach = parent?.register { requests.cancel(task) } ?: {}
        try {
            val remaining = if (deadlineNs == Long.MAX_VALUE) Long.MAX_VALUE else deadlineNs - System.nanoTime()
            if (remaining <= 0L) throw TimeoutException()
            return if (remaining == Long.MAX_VALUE) task.get() else task.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            requests.cancel(task)
            throw LxRequestTimeout()
        } catch (_: InterruptedException) {
            requests.cancel(task)
            Thread.currentThread().interrupt()
            throw LxQueryCancelled()
        } catch (error: ExecutionException) {
            val cause = error.cause
            if (cause is Exception) throw cause
            throw IOException("自定义音源请求失败", cause)
        } finally {
            detach()
        }
    }

    fun cancel(task: Future<*>): Boolean = requests.cancel(task)

    fun promote(task: Future<*>, priority: LxRequestPriority) = requests.promote(task, priority)
}
