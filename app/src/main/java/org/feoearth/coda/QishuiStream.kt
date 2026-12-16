// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.IOException
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Address scheme of a resource playback reads piecewise instead of downloading whole. */
internal const val QISHUI_STREAM_SCHEME = "coda-qishui-stream"

/**
 * One authorized encrypted resource that playback may read piecewise.
 *
 * The session carries everything the whole-file path would have used — the address, the key and the
 * account it was authorized for — so a streaming read is authorized exactly like a download.
 */
internal class QishuiStreamSession(
    val id: String,
    val stream: QishuiStream,
    val key: ByteArray,
    val layout: QishuiAudio.QishuiLayout,
    /** Re-checks the account and the signer grant; called before every network read. */
    val authorize: () -> Unit,
    /** Retires this resource's streaming path so the next resolution downloads the whole file. */
    val reportFailure: () -> Unit,
    /** Address the bytes are read from: the one the header was actually probed on. */
    val address: URI = stream.url,
    /** Reads currently served from this session; a warm download must not duplicate them. */
    val activeReads: java.util.concurrent.atomic.AtomicInteger = java.util.concurrent.atomic.AtomicInteger(0),
) {
    val url: URI get() = address
    val uri: URI get() = URI("$QISHUI_STREAM_SCHEME://stream/$id")
}

internal class PluginPrefetch(val media: PluginMedia)

/**
 * Serves an authorized Qishui MP4 to Media3 as the plaintext it decrypts to, reading the encrypted
 * bytes it needs through [upstreamFactory] instead of downloading and decrypting the whole file
 * first.
 *
 * Every other address is passed straight through, so this can sit underneath the whole media
 * pipeline. A resource whose layout cannot be mapped, or whose bytes stop arriving, fails here and
 * the resolution falls back to the whole-file download.
 */
@OptIn(UnstableApi::class)
internal class QishuiStreamDataSource(
    private val upstreamFactory: DataSource.Factory,
    private val resolve: (Uri) -> QishuiStreamSession?,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var delegate: DataSource? = null
    private var session: QishuiStreamSession? = null
    private var network: DataSource? = null
    private var networkAt = -1L
    private var requestHeaders: Map<String, String> = emptyMap()
    private var windowStart = -1L
    private var window = EMPTY_BYTES
    private var windowSize = 0
    private var workBuffer = EMPTY_BYTES
    private var cryptoSession: QishuiStreamSession? = null
    private var cryptoKey: SecretKeySpec? = null
    private var cipher: Cipher? = null
    private var position = 0L
    private var remaining = 0L
    private var broken = false
    private var prefetch = false

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        delegate?.addTransferListener(transferListener)
    }

    private fun upstream(media: PluginMedia?): DataSource {
        if (media == null) return upstreamFactory.createDataSource()
        media.check()
        val factory = OkHttpDataSource.Factory(media.client)
        val source = (if (prefetch) factory else PlaybackReadAccounting.counted(factory)).createDataSource()
        val ranges = media.ranges ?: return source
        return PluginRangeDataSource(source, ranges) { media.authorizeRange(it.toString()) }
    }

    override fun open(dataSpec: DataSpec): Long {
        // An instance is opened again for every read request, so nothing a previous request left
        // behind — a pass-through source, a network connection, a window — may serve this one.
        release()
        val background = dataSpec.customData as? PluginPrefetch
        prefetch = background != null
        val session = resolve(dataSpec.uri)
        if (session == null) {
            val source = upstream((background?.media ?: dataSpec.customData as? PluginMedia)?.takeIf {
                dataSpec.uri.scheme == "https" || dataSpec.uri.scheme == "http"
            })
            listeners.forEach(source::addTransferListener)
            delegate = source
            return source.open(dataSpec)
        }
        val layout = session.layout
        val start = dataSpec.uriPositionOffset + dataSpec.position
        if (start < 0 || start > layout.totalBytes) throw IOException("汽水音乐流式读取位置超出文件范围")
        this.session = session
        session.activeReads.incrementAndGet()
        requestHeaders = dataSpec.httpRequestHeaders
        broken = false
        position = start
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) layout.totalBytes - start
        else minOf(dataSpec.length, layout.totalBytes - start)
        windowStart = -1L
        windowSize = 0
        // Fail here rather than let the player report ready on a resource that cannot be read.
        try {
            if (remaining > 0L) fill(start)
        } catch (error: IOException) {
            release()
            throw error
        }
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        delegate?.let { return it.read(buffer, offset, length) }
        if (length == 0) return 0
        if (remaining <= 0L) return C.RESULT_END_OF_INPUT
        val count = minOf(length.toLong(), remaining).toInt()
        var written = 0
        while (written < count) {
            if (position < windowStart || position >= windowStart + windowSize) fill(position)
            val from = (position - windowStart).toInt()
            val available = windowSize - from
            if (available <= 0) throw fail(IOException("汽水音乐流式读取没有可用的数据"))
            val chunk = minOf(count - written, available)
            window.copyInto(buffer, offset + written, from, from + chunk)
            written += chunk
            position += chunk
            remaining -= chunk
        }
        return written
    }

    override fun getUri(): Uri? = delegate?.uri ?: network?.uri ?: session?.let { Uri.parse(it.url.toASCIIString()) }

    override fun getResponseHeaders(): Map<String, List<String>> =
        delegate?.responseHeaders ?: network?.responseHeaders.orEmpty()

    override fun close() = release()

    private fun release() {
        delegate?.let { runCatching { it.close() } }
        delegate = null
        network?.let { runCatching { it.close() } }
        network = null
        networkAt = -1L
        session?.activeReads?.decrementAndGet()
        session = null
        window = EMPTY_BYTES
        windowSize = 0
        workBuffer = EMPTY_BYTES
        cryptoSession = null
        cryptoKey = null
        cipher = null
        windowStart = -1L
        remaining = 0L
    }

    /** Produces the plaintext window that contains [at], decrypting whole samples only. */
    private fun fill(at: Long) {
        val session = session ?: throw fail(IOException("汽水音乐流式会话已关闭"))
        val layout = session.layout
        if (broken) throw fail(IOException("汽水音乐流式读取已中止"))
        if (at >= layout.totalBytes) throw fail(IOException("汽水音乐流式读取超出文件范围"))
        try {
            if (at < layout.mediaStart) {
                val end = minOf(layout.mediaStart, at + WINDOW_BYTES)
                setWindow(at, clearBytes(session, at, end), (end - at).toInt())
            } else if (at >= layout.mediaEnd) {
                val end = minOf(layout.totalBytes, at + WINDOW_BYTES)
                setWindow(at, clearBytes(session, at, end), (end - at).toInt())
            } else {
                val first = layout.sampleIndexAt(at)
                val start = layout.sampleStart(first)
                var end = start
                var last = first
                while (last < layout.sampleCount && (end == start || end - start < WINDOW_BYTES)) {
                    end += layout.sampleSize(last)
                    last++
                }
                if (end - start > MAX_WINDOW_BYTES) throw IOException("汽水音乐单个采样过大，无法流式解密")
                setWindow(start, decryptWindow(session, start, end, first, last), (end - start).toInt())
            }
        } catch (error: IOException) {
            throw fail(error)
        }
    }

    private fun setWindow(start: Long, bytes: ByteArray, size: Int) {
        if (size <= 0 || size > bytes.size) throw fail(IOException("汽水音乐流式读取没有可用的数据"))
        if (bytes !== workBuffer) {
            ensureWorkBuffer(size)
            bytes.copyInto(workBuffer, 0, 0, size)
        }
        windowStart = start
        window = workBuffer
        windowSize = size
    }

    private fun clearBytes(session: QishuiStreamSession, from: Long, to: Long): ByteArray {
        val layout = session.layout
        val bytes = layout.headerWindow(from, to) ?: fetch(session, from, to)
        layout.applyTypePatch(bytes, from)
        return bytes
    }

    private fun decryptWindow(
        session: QishuiStreamSession, start: Long, end: Long, first: Int, last: Int,
    ): ByteArray {
        val layout = session.layout
        val encrypted = fetch(session, start, end)
        val key = keyFor(session)
        val cipher = cipherFor(session)
        var offset = 0
        for (index in first until last) {
            val size = layout.sampleSize(index)
            cipher.init(Cipher.DECRYPT_MODE, key, IvParameterSpec(layout.sampleIv(index)))
            val runs = layout.sampleSubsamples(index)
            if (runs.isEmpty()) {
                cipher.doFinal(encrypted, offset, size, encrypted, offset)
                offset += size
                continue
            }
            var consumed = 0
            var entry = 0
            while (entry < runs.size) {
                val clear = runs[entry]
                val protectedLength = runs[entry + 1]
                entry += 2
                if (clear > size - consumed || protectedLength > size - consumed - clear) {
                    throw IOException("汽水音乐采样分片超出采样范围")
                }
                if (clear > 0) {
                    consumed += clear
                }
                if (protectedLength > 0) {
                    cipher.update(encrypted, offset + consumed, protectedLength, encrypted, offset + consumed)
                    consumed += protectedLength
                }
            }
            if (cipher.doFinal(EMPTY_BYTES, 0, 0, EMPTY_BYTES, 0) != 0) {
                throw IOException("汽水音乐采样解密结果不完整")
            }
            offset += size
        }
        if (offset != (end - start).toInt()) throw IOException("汽水音乐流式解密范围不完整")
        return encrypted
    }

    /** Reads [from]..[to] from the network, keeping one sequential connection open across windows. */
    private fun fetch(session: QishuiStreamSession, from: Long, to: Long): ByteArray {
        val byteCount = to - from
        if (byteCount <= 0L) throw IOException("汽水音乐流式读取范围为空")
        if (byteCount > MAX_WINDOW_BYTES) throw IOException("汽水音乐流式读取窗口过大")
        val size = byteCount.toInt()
        ensureWorkBuffer(size)
        session.authorize()
        if (network == null || networkAt != from) {
            network?.let { runCatching { it.close() } }
            network = null
            val source = upstream(session.stream.pluginMedia)
            listeners.forEach(source::addTransferListener)
            val spec = DataSpec.Builder()
                .setUri(Uri.parse(session.url.toASCIIString()))
                .setPosition(from)
                .setLength(C.LENGTH_UNSET.toLong())
                .setHttpRequestHeaders(requestHeaders)
                .build()
            try {
                source.open(spec)
            } catch (error: IOException) {
                runCatching { source.close() }
                throw error
            }
            network = source
            networkAt = from
        }
        val source = network ?: throw IOException("汽水音乐流式读取没有可用的连接")
        val buffer = workBuffer
        var read = 0
        while (read < size) {
            val count = source.read(buffer, read, size - read)
            if (count == C.RESULT_END_OF_INPUT) break
            read += count
        }
        networkAt += read
        if (read != size) throw IOException("汽水音乐流式读取不完整")
        return buffer
    }

    private fun ensureWorkBuffer(required: Int) {
        if (required <= workBuffer.size) return
        if (required > MAX_WINDOW_BYTES) throw IOException("汽水音乐流式读取窗口过大")
        val doubled = (workBuffer.size.toLong() * 2L).coerceAtMost(MAX_WINDOW_BYTES).toInt()
        workBuffer = ByteArray(maxOf(required, doubled, MIN_BUFFER_BYTES).coerceAtMost(MAX_WINDOW_BYTES.toInt()))
    }

    private fun keyFor(session: QishuiStreamSession): SecretKeySpec {
        if (cryptoSession !== session) {
            val key = SecretKeySpec(session.key, "AES")
            val nextCipher = Cipher.getInstance("AES/CTR/NoPadding")
            cryptoSession = session
            cryptoKey = key
            cipher = nextCipher
        }
        return cryptoKey ?: throw IOException("汽水音乐流式解密密钥不可用")
    }

    private fun cipherFor(session: QishuiStreamSession): Cipher {
        if (cryptoSession !== session) keyFor(session)
        return cipher ?: throw IOException("汽水音乐流式解密器不可用")
    }

    private fun fail(error: IOException): IOException {
        // A cancelled read says nothing about the resource, so it must not retire the streaming path.
        if (!broken && error !is java.io.InterruptedIOException) {
            broken = true
            session?.reportFailure()
        }
        return error
    }

    private companion object {
        private val EMPTY_BYTES = ByteArray(0)
        const val MIN_BUFFER_BYTES = 16 * 1024
        /** Plaintext produced per network read; small enough that first audio is not held back. */
        const val WINDOW_BYTES = 128L * 1024
        const val MAX_WINDOW_BYTES = 8L * 1024 * 1024
    }
}

/** Wraps [upstream] so authorized Qishui resources are read piecewise and everything else passes through. */
@OptIn(UnstableApi::class)
internal class QishuiStreamDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val resolve: (Uri) -> QishuiStreamSession?,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = QishuiStreamDataSource(upstream, resolve)
}
