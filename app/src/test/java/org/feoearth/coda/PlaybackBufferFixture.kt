// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Stands in for the network behind both the read-ahead path and the playback path, and records
 * every open and every byte it hands out.
 *
 * Buffering changes are judged with it: bytes that were already buffered must not be read again,
 * and a strategy that adds a read shows up as an extra open. It can also interrupt a read once, so
 * an interrupted read-ahead and the recovery from it are exercised without a device.
 */
internal class RecordingUpstream(private val bytes: ByteArray) : DataSource.Factory {
    private val specs = Collections.synchronizedList(mutableListOf<DataSpec>())
    private val total = AtomicLong()
    private val interrupted = AtomicBoolean()

    /** Interrupts the first read that starts at or after this position, once. */
    @Volatile var interruptAfterBytes: Long = Long.MAX_VALUE

    /** Whether an open reports the remaining length; an unknown length leaves the cache length unset. */
    @Volatile var reportLength: Boolean = true

    val opens: List<DataSpec> get() = synchronized(specs) { specs.toList() }
    val bytesRead: Long get() = total.get()

    override fun createDataSource(): DataSource = object : DataSource {
        private var spec: DataSpec? = null
        private var position = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            if (dataSpec.position > bytes.size) throw IOException("fixture range starts beyond its payload")
            spec = dataSpec
            position = dataSpec.position.toInt()
            specs.add(dataSpec)
            if (!reportLength) return C.LENGTH_UNSET.toLong()
            val remaining = (bytes.size - position).toLong()
            return if (dataSpec.length == C.LENGTH_UNSET.toLong()) remaining else minOf(remaining, dataSpec.length)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val current = spec ?: throw IOException("fixture data source is not open")
            if (!interrupted.get() && position.toLong() >= interruptAfterBytes) {
                interrupted.set(true)
                throw IOException("fixture read interrupted")
            }
            val limit = if (current.length == C.LENGTH_UNSET.toLong()) bytes.size
            else minOf(bytes.size, current.position.toInt() + current.length.toInt())
            if (position >= limit) return -1
            val count = minOf(length, limit - position)
            bytes.copyInto(buffer, offset, position, position + count)
            position += count
            total.addAndGet(count.toLong())
            return count
        }

        override fun getUri(): Uri? = spec?.uri

        override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()

        override fun close() {
            spec = null
        }
    }
}
