package org.feoearth.coda

import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * A Media3 factory whose construction is cheap and non-blocking. The loader waits only in
 * [open], never in [createDataSource], and delegates all bytes to the one runtime-built source.
 */
@UnstableApi
internal class DeferredRuntimeDataSourceFactory(
    private val timeoutMs: Long = 8_000L,
    private val isApplicationLooper: () -> Boolean = { Looper.myLooper() == Looper.getMainLooper() },
) : DataSource.Factory {
    private val delegate = AtomicReference<DataSource.Factory?>()
    private val failure = AtomicReference<Throwable?>()
    private val monitor = Object()

    override fun createDataSource(): DataSource = DeferredRuntimeDataSource(this)

    fun publish(factory: DataSource.Factory) {
        delegate.set(factory)
        synchronized(monitor) { monitor.notifyAll() }
    }

    fun fail(error: Throwable) {
        failure.set(error)
        synchronized(monitor) { monitor.notifyAll() }
    }

    fun cancel() = fail(CancellationException("播放服务正在关闭"))

    private fun awaitFactory(): DataSource.Factory {
        if (isApplicationLooper()) throw IOException("数据源 open 不得运行在应用主线程")
        delegate.get()?.let { return it }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(monitor) {
            while (delegate.get() == null && failure.get() == null) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw IOException("播放运行时初始化超时", TimeoutException())
                try {
                    val millis = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)
                    monitor.wait(millis)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("等待播放运行时初始化被中断", e)
                }
            }
        }
        delegate.get()?.let { return it }
        throw IOException("播放运行时初始化失败", failure.get())
    }

    @UnstableApi
    private class DeferredRuntimeDataSource(private val owner: DeferredRuntimeDataSourceFactory) : DataSource {
        private var actual: DataSource? = null
        override fun addTransferListener(transferListener: TransferListener) {
            // Media3 permits listeners to be installed before open; forward once delegated.
            listeners += transferListener
            actual?.addTransferListener(transferListener)
        }
        private val listeners = ArrayList<TransferListener>(1)
        override fun open(dataSpec: DataSpec): Long {
            return try {
                val source = owner.awaitFactory().createDataSource()
                actual = source
                listeners.forEach(source::addTransferListener)
                source.open(dataSpec)
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {
                throw IOException("创建或打开播放数据源失败", e)
            }
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            actual?.read(buffer, offset, length) ?: throw IOException("数据源尚未打开")
        override fun getUri() = actual?.uri
        override fun getResponseHeaders() = actual?.responseHeaders ?: emptyMap()
        override fun close() {
            actual?.close()
            actual = null
        }
    }
}
