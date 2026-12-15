// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Call
import okhttp3.Request
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.ProtocolException
import java.net.URI
import java.util.UUID

/** Only these fields (after filtering) belong in diagnostics. Never log URLs, payloads or hashes. */
internal class PackageReadFailure(
    val code: String,
    message: String,
    cause: Exception? = null,
    val status: Int? = null,
    val pluginId: String? = null,
    val pluginVersion: String? = null,
) : IOException(message, cause) {
    fun forEntry(entry: PluginIndexEntry, responseStatus: Int? = null) =
        PackageReadFailure(code, message.orEmpty(), this, status ?: responseStatus, entry.id, entry.version)

    val interruptedBody get() = code == "package-length" || code == "package-body"
}

/** One reader at a time per intake. Cover the body as well as DNS, connect and redirects. */
internal class PackageTransfer {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null

    fun checkActive() {
        if (cancelled || Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException("已取消读取")
    }
    fun attach(call: Call) {
        active = call
        if (cancelled) call.cancel()
        checkActive()
    }
    fun cancel() {
        cancelled = true
        active?.cancel()
    }
}

/** Check length on the stream consumed by the hasher. Transparent decompression and
 * chunked transfers may have no declared length, so always enforce an actual byte cap. */
internal class PackageInput(
    private val input: InputStream,
    private val transfer: PackageTransfer?,
    private val length: Long = -1,
    private val limit: Int = PLUGIN_ARCHIVE_LIMIT,
    val status: Int? = null,
) : InputStream() {
    private var received = 0L
    private val single = ByteArray(1)

    override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255

    override fun read(bytes: ByteArray, offset: Int, len: Int): Int {
        transfer?.checkActive()
        if (length > limit) tooLarge()
        val count = try {
            input.read(bytes, offset, len)
        } catch (error: IOException) {
            transfer?.checkActive()
            if (error is PackageReadFailure) throw error
            if (error is EOFException || error is ProtocolException) incomplete(error)
            throw PackageReadFailure("package-body", "下载中断，请重试", error, status)
        }
        transfer?.checkActive()
        if (count > 0) received += count
        if (received > limit) tooLarge()
        if (length >= 0 && (received > length || count < 0 && received != length)) incomplete()
        if (len > 0 && count == 0) incomplete()
        if (count < 0 && received == 0L) throw PackageReadFailure("package-length", "文件为空，请检查下载地址", status = status)
        return count
    }

    private fun tooLarge(): Nothing =
        throw PackageReadFailure("package-size", "文件超过 ${limit / 1024 / 1024} MB 限制", status = status)

    private fun incomplete(cause: IOException? = null): Nothing =
        throw PackageReadFailure("package-length", "下载不完整，请重试", cause, status)

    override fun close() = input.close()
}

// Cache-Control alone cannot invalidate an edge-cached mutable GitHub branch.
// Keep the subscription and package identities unchanged. Do not edit signed queries.
internal fun pluginRequest(address: URI, fresh: Boolean): Request {
    val request = Request.Builder().url(address.toASCIIString()).header("User-Agent", "Mozilla/5.0")
    if (fresh) {
        request.header("Cache-Control", "no-cache, no-store").header("Accept-Encoding", "identity")
        if (address.host == "cdn.jsdelivr.net" && address.rawQuery == null &&
            address.rawPath.startsWith("/gh/") && address.rawPath.contains("@")) {
            val url = request.build().url.newBuilder().addQueryParameter("coda", UUID.randomUUID().toString()).build()
            request.url(url)
        }
    }
    return request.build()
}

/** Reuse LX's public DNS and TLS-only client. Recheck each redirect. */
internal fun openPluginUrl(url: String, fresh: Boolean, transfer: PackageTransfer?, limit: Int): PackageInput {
    var address = lxHttpsUrl(url)
    repeat(5) {
        val call = lxScriptClient.newCall(pluginRequest(address, fresh))
        transfer?.attach(call)
        val response = try {
            call.execute()
        } catch (error: IOException) {
            transfer?.checkActive()
            throw error
        }
        if (response.code == 200 && response.header("Content-Range") == null) {
            response.body?.let { return PackageInput(it.byteStream(), transfer, it.contentLength(), limit, response.code) }
        }
        response.use {
            val location = it.header("Location")
            if (it.code == 206 || it.header("Content-Range") != null) {
                throw PackageReadFailure("package-length", "服务器仅返回了部分内容", status = it.code)
            }
            if (it.code !in setOf(301, 302, 303, 307, 308) || location == null) {
                throw PackageReadFailure("http", "插件下载失败（HTTP ${it.code}）", status = it.code)
            }
            address = lxHttpsUrl(address.resolve(location).toString())
        }
    }
    throw PackageReadFailure("http", "插件下载重定向次数过多")
}
