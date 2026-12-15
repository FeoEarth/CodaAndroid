package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupTaskSchedulerTest {
    @Test
    fun workWaitsForBothFirstFrameAndForegroundAndRunsByPriority() = runBlocking {
        val scheduler = StartupTaskScheduler(CoroutineScope(coroutineContext))
        val order = mutableListOf<String>()
        val finished = CompletableDeferred<Unit>()

        scheduler.enqueue("prewarm", StartupTaskScheduler.Priority.OPTIONAL_PREWARM) {
            order += "prewarm"
            finished.complete(Unit)
        }
        scheduler.enqueue("accounts", StartupTaskScheduler.Priority.ACCOUNT_RESTORATION) {
            order += "accounts"
        }
        scheduler.enqueue("playback", StartupTaskScheduler.Priority.PLAYBACK_SESSION) {
            order += "playback"
        }

        scheduler.markFirstFramePresented()
        yield()
        assertTrue(order.isEmpty())

        scheduler.setForeground(true)
        finished.await()
        assertEquals(listOf("playback", "accounts", "prewarm"), order)
        assertTrue(scheduler.isCompleted("prewarm"))
    }

    @Test
    fun foregroundLossCancelsCurrentWorkAndRequeuesIt() = runBlocking {
        val scheduler = StartupTaskScheduler(CoroutineScope(coroutineContext))
        val firstAttempt = CompletableDeferred<Unit>()
        val resumedAttempt = CompletableDeferred<Unit>()
        var attempts = 0

        scheduler.enqueue("download-recovery", StartupTaskScheduler.Priority.DOWNLOAD_RECOVERY) {
            attempts++
            if (attempts == 1) {
                firstAttempt.complete(Unit)
                awaitCancellation()
            }
            resumedAttempt.complete(Unit)
        }
        scheduler.setForeground(true)
        scheduler.markFirstFramePresented()
        firstAttempt.await()

        scheduler.setForeground(false)
        yield()
        assertFalse(resumedAttempt.isCompleted)
        assertFalse(scheduler.isCompleted("download-recovery"))

        scheduler.setForeground(true)
        resumedAttempt.await()
        assertEquals(2, attempts)
        assertTrue(scheduler.isCompleted("download-recovery"))
    }

    @Test
    fun failedWorkRetriesOnTheNextForegroundWithoutImmediateLoop() = runBlocking {
        val firstFailure = CompletableDeferred<Unit>()
        val succeeded = CompletableDeferred<Unit>()
        val scheduler = StartupTaskScheduler(CoroutineScope(coroutineContext)) { _, _, failed ->
            if (failed) firstFailure.complete(Unit)
        }
        var attempts = 0

        scheduler.enqueue("account-restoration", StartupTaskScheduler.Priority.ACCOUNT_RESTORATION) {
            attempts++
            if (attempts == 1) throw IllegalStateException("transient startup failure")
            succeeded.complete(Unit)
        }
        scheduler.markFirstFramePresented()
        scheduler.setForeground(true)

        firstFailure.await()
        yield()
        assertEquals(1, attempts)
        assertFalse(scheduler.isCompleted("account-restoration"))

        scheduler.setForeground(false)
        scheduler.setForeground(true)
        succeeded.await()
        assertEquals(2, attempts)
        assertTrue(scheduler.isCompleted("account-restoration"))
    }

    @Test
    fun delayedFirstFramePostUsesCurrentLifecycleState() {
        assertFalse(startupHostForeground(isStarted = false, isDestroyed = false, isFinishing = false))
        assertFalse(startupHostForeground(isStarted = true, isDestroyed = true, isFinishing = false))
        assertFalse(startupHostForeground(isStarted = true, isDestroyed = false, isFinishing = true))
        assertTrue(startupHostForeground(isStarted = true, isDestroyed = false, isFinishing = false))
    }
}
