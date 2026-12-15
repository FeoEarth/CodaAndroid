// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.coroutines.CoroutineContext

internal object ICloudModuleDownload {
    private const val RELEASE = "https://github.com/FeoEarth/CodaAndroid/releases/download"
    private val client by lazy {
        SharedHttp.base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun fetch(asset: ICloudAsset, partial: File, progress: (Long) -> Unit) =
        fetch(asset, partial, client, progress)

    internal suspend fun fetch(asset: ICloudAsset, partial: File, calls: Call.Factory, progress: (Long) -> Unit) {
        val origin = "$RELEASE/${ICloudRelease.TAG}/".toHttpUrl().newBuilder().addPathSegment(asset.file).build()
        val size = asset.compressedSize
        currentCoroutineContext().ensureActive()
        if (partial.length() > size && !partial.delete()) throw IOException("无法清理模块下载文件")
        progress(partial.length())
        if (partial.length() == size) return

        var forceFull = false
        for (attempt in 0..2) {
            currentCoroutineContext().ensureActive()
            val offset = if (forceFull) 0L else partial.length()
            try {
                receive(calls, origin, partial, size, offset, progress)
                return
            } catch (failure: Retry) {
                currentCoroutineContext().ensureActive()
                if (attempt == 2 || partial.length() >= size) throw failure
                if (failure.full) forceFull = true else delay(500L shl attempt)
            }
        }
    }

    private suspend fun receive(
        calls: Call.Factory, origin: HttpUrl, partial: File, size: Long, offset: Long, progress: (Long) -> Unit,
    ) {
        var url = origin
        repeat(5) {
            currentCoroutineContext().ensureActive()
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
                .apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
            val call = calls.newCall(request)
            // Keep cancellation wired through the blocking body read. The IO caller
            // retains ownership of the partial until the response and file close.
            val next = suspendCancellableCoroutine<HttpUrl?> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching {
                    network { call.execute() }.use { response ->
                        if (response.isRedirect) return@use redirect(response, url)
                        val start = validate(response, size, offset)
                        copy(response, partial, size, start, continuation.context, progress)
                        null
                    }
                })
            }
            url = next ?: return
        }
        throw IOException("模块下载重定向次数过多")
    }

    private fun redirect(response: Response, current: HttpUrl): HttpUrl {
        val next = response.headers("Location").singleOrNull()?.let(current::resolve)
        if (next == null || !next.isHttps || next.port != 443 || next.username.isNotEmpty() ||
            next.password.isNotEmpty() || next.fragment != null ||
            next.host !in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com")
        ) throw IOException("模块下载地址无效")
        return next
    }

    private fun validate(response: Response, size: Long, offset: Long): Long {
        val ranges = response.headers("Content-Range")
        val start = when (response.code) {
            200 -> {
                if (ranges.isNotEmpty()) throw IOException("模块下载范围无效")
                0L // A server ignoring Range must replace, never append to, the partial.
            }
            206 -> {
                if (offset == 0L || ranges.singleOrNull() != "bytes $offset-${size - 1}/$size")
                    throw IOException("模块续传范围无效")
                offset
            }
            416 -> if (offset > 0) throw Retry(full = true) else throw IOException("模块下载范围无效")
            408, 500, 502, 503, 504 -> throw Retry()
            else -> throw IOException("模块下载失败（HTTP ${response.code}）")
        }
        if (response.headers("Content-Encoding").any { !it.equals("identity", ignoreCase = true) } ||
            response.headers("Transfer-Encoding").isNotEmpty() ||
            response.headers("Content-Length").singleOrNull() != (size - start).toString() ||
            response.body?.contentLength() != size - start
        ) throw IOException("模块下载长度或编码无效")
        return start
    }

    private fun copy(
        response: Response, partial: File, size: Long, start: Long, context: CoroutineContext, progress: (Long) -> Unit,
    ) {
        val input = response.body?.byteStream() ?: throw IOException("模块下载内容为空")
        context.ensureActive()
        val replacing = start == 0L && partial.length() > 0L
        FileOutputStream(partial, start > 0).use { output ->
            if (replacing) progress(0L)
            var received = start
            var last = System.nanoTime()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                context.ensureActive()
                val count = network { input.read(buffer) }
                if (count < 0) break
                if (count > size - received) throw IOException("模块下载内容过长")
                output.write(buffer, 0, count)
                received += count
                val now = System.nanoTime()
                if (received < size && now - last >= 150_000_000L) {
                    progress(received)
                    last = now
                }
            }
            if (received != size) throw Retry()
        }
        context.ensureActive()
        progress(size)
    }

    private class Retry(val full: Boolean = false) : IOException("模块下载中断，请重试")

    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (_: SSLException) {
        throw IOException("模块下载安全连接失败")
    } catch (_: IOException) {
        throw Retry()
    }
}
