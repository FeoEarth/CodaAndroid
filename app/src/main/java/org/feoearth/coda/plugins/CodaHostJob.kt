// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor

/** A cancellable host operation, scoped to the invocation that started it.
 * Only the operation's own IO thread may attach its currently blocking resource. */
internal class CodaHostJob(
    val invocation: Int, private val awaiting: () -> Boolean = { true }, block: () -> Unit,
) {
    enum class Stop(val label: String) {
        Caller("调用方取消"), Deadline("业务调用超时"), Session("会话停止或授权变更"),
    }
    @Volatile private var stop: Stop? = null
    private var hook: (() -> Unit)? = null
    val task = FutureTask<Unit> {
        current.set(this)
        try { block() } finally { current.remove() }
    }

    private var executor: ThreadPoolExecutor? = null

    @Synchronized fun enqueue(pool: ThreadPoolExecutor) {
        if (task.isCancelled) return
        executor = pool
        pool.execute(task)
    }

    fun cancel(reason: Stop = Stop.Caller) {
        val attached = synchronized(this) {
            if (task.isDone) return
            stop = reason
            if (!task.cancel(true)) return
            // FutureTask.cancel alone leaves the entry occupying bounded queue capacity.
            executor?.remove(task)
            hook.also { hook = null }
        }
        attached?.let { runCatching(it) }
    }

    @Synchronized private fun connect(onCancel: () -> Unit): AutoCloseable {
        if (task.isCancelled) {
            onCancel()
            throw InterruptedException()
        }
        check(hook == null)
        hook = onCancel
        return AutoCloseable { synchronized(this) { if (hook === onCancel) hook = null } }
    }

    companion object {
        private val current = ThreadLocal<CodaHostJob>()
        fun cancellationReason() = current.get()?.stop?.label
        fun stillAwaited() = current.get()?.awaiting?.invoke() != false
        fun attach(onCancel: () -> Unit): AutoCloseable =
            current.get()?.connect(onCancel) ?: AutoCloseable {}
    }
}
