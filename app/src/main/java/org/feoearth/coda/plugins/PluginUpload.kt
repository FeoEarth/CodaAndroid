// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.RequestBody
import okio.BufferedSink
import java.io.EOFException
import java.io.InputStream

/** A host-owned handle, never a script path. Nothing beyond the requested slice is read. */
internal class PluginUpload(
    private val file: PluginFile,
    private val offset: Long,
    length: Long,
    private val check: () -> Unit,
    private val progress: (Long, Long) -> Unit,
) : RequestBody() {
    init {
        require(offset in 0..file.size && length in -1..(file.size - offset))
    }

    private val size = if (length == -1L) file.size - offset else length

    @Volatile private var input: InputStream? = null

    override fun isOneShot() = true
    override fun contentLength() = size
    override fun contentType() = null

    fun cancel() {
        try { input?.close() } catch (_: java.io.IOException) { }
    }

    override fun writeTo(sink: BufferedSink) {
        check()
        file.open().use { stream ->
            input = stream
            try {
                var remaining = offset
                while (remaining > 0) {
                    check()
                    val skipped = stream.skip(remaining)
                    if (skipped == 0L && stream.read() < 0) throw EOFException()
                    remaining -= maxOf(skipped, 1L)
                }
                var sent = 0L
                var last = System.nanoTime()
                val buffer = ByteArray(64 * 1024)
                while (sent < size) {
                    check()
                    val n = stream.read(buffer, 0, minOf(size - sent, buffer.size.toLong()).toInt())
                    if (n <= 0) throw EOFException()
                    check()
                    sink.write(buffer, 0, n)
                    sent += n
                    val time = System.nanoTime()
                    if (sent < size && time - last >= 100_000_000L) {
                        progress(sent, size)
                        last = time
                    }
                }
                sink.flush()
                check()
                progress(size, size)
            } finally {
                input = null
            }
        }
    }
}
