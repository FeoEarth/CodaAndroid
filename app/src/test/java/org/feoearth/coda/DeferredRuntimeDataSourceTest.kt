package org.feoearth.coda

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeferredRuntimeDataSourceTest {
    private val spec = DataSpec.Builder().setUri(Uri.parse("https://example.test/audio")).build()

    @Test
    fun runtimeGateRejectsOnlyCommandsThatNeedRuntimeDependencies() {
        assertTrue(playbackRuntimeRequiredForCommand(SWITCH_AUDIO_QUALITY))
        assertTrue(playbackRuntimeRequiredForCommand(SWITCH_PLAYBACK_SOURCE))
        assertTrue(playbackRuntimeRequiredForCommand(PROBE_PLAYBACK_SOURCES))
        assertTrue(playbackRuntimeRequiredForCommand(PLAYBACK_HANDOFF))
        assertTrue(playbackRuntimeRequiredForCommand(EDIT_PLAYBACK_QUEUE, "retry"))
        assertFalse(playbackRuntimeRequiredForCommand(EDIT_PLAYBACK_QUEUE, "append"))
        assertFalse(playbackRuntimeRequiredForCommand(SLEEP_TIMER))
        assertFalse(playbackRuntimeRequiredForCommand(MIX_AUDIO))
    }

    @Test
    fun factoryAndDataSourceCreationDoNotWaitForRuntime() {
        val factory = DeferredRuntimeDataSourceFactory(
            timeoutMs = 1_000,
            isApplicationLooper = { error("createDataSource must not inspect or wait on a looper") },
        )
        assertNotNull(factory.createDataSource())
    }

    @Test
    fun openWaitsForPublishAndDelegatesDataSourceOperations() {
        val factory = DeferredRuntimeDataSourceFactory(timeoutMs = 2_000, isApplicationLooper = { false })
        val dataSource = factory.createDataSource()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val opened = CountDownLatch(1)
            val started = CountDownLatch(1)
            val thread = java.util.concurrent.atomic.AtomicReference<Thread>()
            val delegate = RecordingFactory(opened = opened)
            val result = executor.submit<Long> {
                thread.set(Thread.currentThread())
                started.countDown()
                dataSource.open(spec)
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertTrue("open should be waiting for runtime readiness", awaitWaiting(thread))
            assertFalse("open should wait while runtime is unpublished", result.isDone)
            factory.publish(delegate)
            assertEquals(321L, result.get(1, TimeUnit.SECONDS))
            assertTrue(opened.await(1, TimeUnit.SECONDS))
            assertEquals(spec.uri, dataSource.uri)
            assertEquals(-1, dataSource.read(ByteArray(1), 0, 1))
            dataSource.close()
            assertEquals(1, delegate.created.get())
            assertEquals(1, delegate.closed.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun openOnApplicationLooperFailsImmediatelyInsteadOfWaiting() {
        val factory = DeferredRuntimeDataSourceFactory(timeoutMs = 5_000, isApplicationLooper = { true })
        val error = runCatching { factory.createDataSource().open(spec) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error?.message.orEmpty().contains("应用主线程"))
    }

    @Test
    fun openOnApplicationLooperFailsEvenAfterRuntimeIsPublished() {
        val factory = DeferredRuntimeDataSourceFactory(isApplicationLooper = { true })
        factory.publish(RecordingFactory(opened = CountDownLatch(1)))
        val error = runCatching { factory.createDataSource().open(spec) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error?.message.orEmpty().contains("应用主线程"))
    }

    @Test
    fun timeoutIsReportedAsIOException() {
        val factory = DeferredRuntimeDataSourceFactory(timeoutMs = 20, isApplicationLooper = { false })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val error = executionCause(executor.submit { factory.createDataSource().open(spec) })
            assertTrue(error is IOException)
            assertTrue(error.cause is java.util.concurrent.TimeoutException)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun initializationFailureIsPropagatedAsIOException() {
        val factory = DeferredRuntimeDataSourceFactory(timeoutMs = 1_000, isApplicationLooper = { false })
        val cause = IllegalStateException("bootstrap failed")
        factory.fail(cause)

        val error = runCatching { factory.createDataSource().open(spec) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertSame(cause, error?.cause)
    }

    @Test
    fun cancellationWakesAWaitingOpenAndPropagatesAsIOException() {
        val factory = DeferredRuntimeDataSourceFactory(timeoutMs = 5_000, isApplicationLooper = { false })
        val executor = Executors.newSingleThreadExecutor()
        try {
            val started = CountDownLatch(1)
            val thread = java.util.concurrent.atomic.AtomicReference<Thread>()
            val result = executor.submit<Throwable?> {
                thread.set(Thread.currentThread())
                started.countDown()
                runCatching { factory.createDataSource().open(spec) }.exceptionOrNull()
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            assertTrue("open should be waiting before cancellation", awaitWaiting(thread))
            factory.cancel()
            val error = result.get(1, TimeUnit.SECONDS)
            assertTrue(error is IOException)
            assertTrue(error?.cause is java.util.concurrent.CancellationException)
        } finally {
            executor.shutdownNow()
        }
    }

    private fun executionCause(future: java.util.concurrent.Future<*>): Throwable = try {
        future.get(2, TimeUnit.SECONDS)
        throw AssertionError("Expected the DataSource operation to fail")
    } catch (error: ExecutionException) {
        requireNotNull(error.cause)
    }

    private fun awaitWaiting(thread: java.util.concurrent.atomic.AtomicReference<Thread>): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (System.nanoTime() < deadline) {
            if (thread.get()?.state == Thread.State.TIMED_WAITING) return true
            Thread.yield()
        }
        return false
    }

    private class RecordingFactory(
        private val opened: CountDownLatch,
    ) : DataSource.Factory {
        val created = java.util.concurrent.atomic.AtomicInteger()
        val closed = java.util.concurrent.atomic.AtomicInteger()

        override fun createDataSource(): DataSource {
            created.incrementAndGet()
            return object : DataSource {
                private var uri: Uri? = null
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun open(dataSpec: DataSpec): Long {
                    uri = dataSpec.uri
                    opened.countDown()
                    return 321L
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
                override fun getUri(): Uri? = uri
                override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
                override fun close() { closed.incrementAndGet() }
            }
        }
    }
}
