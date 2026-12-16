// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** One clear, finite resource. Only an explicit opt-in changes v1 transport.
 * Size is a claim until each response independently confirms it. No URL,
 * credentials, playback state or bytes are shared across resolutions. */
internal class PluginByteRanges(val size: Long) {
    // Keep the probe's existing byte budget. A single contiguous request
    // covers most container sniffing and leaves 32 KiB for a remote index.
    val initialBytes = minOf(size, 4096L + 96 * 1024).toInt()
    private val prefix = AtomicReference<ByteArray?>()
    private var tag: String? = null
    private var confirmed = false

    fun seed(bytes: ByteArray) {
        if (bytes.size != initialBytes) throw EOFException("Incomplete media header")
        prefix.set(bytes)
    }

    fun takePrefix(): ByteArray? = prefix.getAndSet(null)

    // Check before Media3 can treat a 200 as a range and skip the entire
    // preceding file. Leave actual HTTP failures to its status exception.
    @Synchronized
    fun validate(range: String?, response: Response) {
        if (!response.isSuccessful) {
            CodaLogger.event(LogModule.PLAYBACK, "media.range.http", LogLevel.ERROR, value = response.code.toLong())
            return
        }
        val interval = range?.let(request::matchEntire)
        val start = interval?.groupValues?.get(1)?.toLongOrNull()
        val end = interval?.groupValues?.get(2)?.toLongOrNull()
        val length = response.header("Content-Length")
        val current = strongEtag(response.header("ETag"))
        if (response.code != 206 || start == null || end == null || end !in start until size ||
            !response.headers("Content-Range").singleOrNull().equals("bytes $start-$end/$size", ignoreCase = true) ||
            length != null && length.toLongOrNull() != end - start + 1 ||
            !response.header("Content-Encoding", "identity").equals("identity", ignoreCase = true) ||
            tag != null && current != tag) throw IOException("Inconsistent plugin media range")
        if (current != null) tag = current
        if (!confirmed) {
            confirmed = true
            CodaLogger.event(LogModule.PLAYBACK, "media.range.confirmed", value = response.code.toLong())
        }
    }

    private companion object {
        val request = Regex("bytes=([0-9]+)-([0-9]+)")
    }
}

/** Media3 still owns buffering, seeking, cancellation and disk caching.
 * Bound only the upstream reads. Open the next window on demand, never
 * download a whole window before making the first bytes available. */
@OptIn(UnstableApi::class)
internal class PluginRangeDataSource(
    private val upstream: DataSource,
    private val ranges: PluginByteRanges,
    private val authorize: (Uri) -> Unit,
) : DataSource {
    private var request: DataSpec? = null
    private var prefix: ByteArray? = null
    private var position = 0L
    private var limit = 0L
    private var windowEnd = 0L
    private var opened = false

    override fun addTransferListener(listener: TransferListener) = upstream.addTransferListener(listener)
    override fun getUri(): Uri? = request?.uri

    override fun open(dataSpec: DataSpec): Long {
        check(request == null)
        authorize(dataSpec.uri)
        val start = dataSpec.position
        if (start > ranges.size) throw EOFException("Invalid media position")
        val available = ranges.size - start
        val length = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(available, dataSpec.length)
        request = dataSpec
        position = start
        limit = start + length
        windowEnd = start
        if (length > 0) {
            if (start == 0L) prefix = ranges.takePrefix()
            if (prefix == null) openWindow(dataSpec)
        }
        return length
    }

    private fun openWindow(spec: DataSpec) {
        closeWindow()
        authorize(spec.uri)
        val length = minOf(limit - position, 256 * 1024L)
        opened = true
        try {
            upstream.open(spec.subrange(position - spec.position, length))
            windowEnd = position + length
        } catch (e: IOException) {
            closeWindow()
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val spec = checkNotNull(request)
        if (position >= limit) return C.RESULT_END_OF_INPUT
        prefix?.let { bytes ->
            val count = minOf(length.toLong(), limit - position, bytes.size - position).toInt()
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            position += count
            if (position == bytes.size.toLong()) prefix = null
            return count
        }
        if (position >= windowEnd) openWindow(spec)
        val count = upstream.read(buffer, offset, minOf(length.toLong(), windowEnd - position).toInt())
        if (count == C.RESULT_END_OF_INPUT) throw EOFException("Truncated plugin media range")
        position += count
        return count
    }

    private fun closeWindow() {
        if (opened) {
            opened = false
            upstream.close()
        }
    }

    override fun close() {
        request = null
        prefix = null
        closeWindow()
    }
}
