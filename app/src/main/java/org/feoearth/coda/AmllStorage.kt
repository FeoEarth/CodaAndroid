// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val INDEX = "metadata/raw-lyrics-index.jsonl"
private const val INDEX_LIMIT = 8 * 1024 * 1024
private const val CDN = "https://cdn.jsdelivr.net/gh/amll-dev/amll-ttml-db@main/"
private const val GITHUB = "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/"
// The old amlldb.bikonoo.com folder redirects here. Do not follow untrusted redirects.
private const val AMLL = "https://api.beta.amllhub.bikonoo.com/api/v1/lyrics/"

private object AmllTransport {
    private val client by lazy {
        SharedHttp.base.newBuilder().followRedirects(false).followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES).retryOnConnectionFailure(false).build()
    }

    suspend fun get(base: String, path: String): ByteArray? = suspendCancellableCoroutine { continuation ->
        val index = path == INDEX
        val request = Request.Builder().url(base + path).header("User-Agent", "Coda/1.0")
            .header("Accept", if (index) "application/x-ndjson, application/json, text/plain"
                else "application/ttml+xml, application/xml;q=0.9, text/xml;q=0.8").build()
        val call = client.newCall(request)
        call.timeout().timeout(if (index) 7L else 4L, TimeUnit.SECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use {
                        if (it.code == 404) return@use null
                        if (it.code != 200) throw IOException("AMLL 请求失败")
                        val body = it.body ?: throw IOException("AMLL 响应为空")
                        readLyricBytes(body.byteStream(), if (index) INDEX_LIMIT else 2 * 1024 * 1024)
                    }
                    continuation.resume(bytes)
                } catch (e: IOException) {
                    continuation.resumeWithException(e)
                }
            }
        })
    }
}

internal class AmllStorage(
    directory: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val request: suspend (String, String) -> ByteArray? = AmllTransport::get,
) {
    private val disk = File(directory, INDEX.substringAfterLast('/'))
    private val lock = Mutex()
    private var cached: AmllIndex? = null
    private var saved: Long? = null
    private var failure: Long? = null

    suspend fun index(): AmllIndex? = lock.withLock {
        if (failure?.let { now() - it in 0 until 600_000L } == true) return cached
        if (cached == null) runInterruptible(Dispatchers.IO) {
            try {
                if (disk.length() in 1..INDEX_LIMIT.toLong()) {
                    cached = AmllIndex.parse(disk.inputStream().use { readLyricBytes(it, INDEX_LIMIT) })
                    saved = disk.lastModified()
                }
            } catch (_: IOException) { /* An evicted or invalid index is replaceable. */ }
        }
        if (saved?.let { now() - it in 0 until 86_400_000L } == true) return cached
        for (base in listOf(CDN, GITHUB)) {
            try {
                val bytes = request(base, INDEX) ?: continue
                val index = runInterruptible(Dispatchers.Default) { AmllIndex.parse(bytes) }
                cached = index
                saved = now()
                failure = null
                withContext(Dispatchers.IO) {
                    try {
                        disk.parentFile?.mkdirs()
                        val temp = File.createTempFile("amll-", ".tmp", disk.parentFile)
                        try {
                            temp.writeBytes(bytes)
                            Files.move(temp.toPath(), disk.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } finally { temp.delete() }
                    } catch (_: IOException) { /* The in-memory index is still usable. */ }
                }
                return index
            } catch (_: IOException) { currentCoroutineContext().ensureActive() }
        }
        failure = now()
        cached
    }

    suspend fun <T> file(path: String, decode: (String) -> T?): T? {
        if (!validAmllPath(path)) return null
        var error: IOException? = null
        for (base in listOf(AMLL, CDN, GITHUB)) {
            currentCoroutineContext().ensureActive()
            try {
                val bytes = request(base, path) ?: continue
                val text = bytes.toString(Charsets.UTF_8)
                if (TtmlLyrics.matches(text)) decode(text)?.let { return it }
            } catch (e: IOException) { error = e }
        }
        error?.let { throw it }
        return null
    }

    companion object {
        @Volatile private var shared: AmllStorage? = null
        fun forCache(directory: File): AmllStorage = shared ?: synchronized(this) {
            shared ?: AmllStorage(File(directory, "amll")).also { shared = it }
        }
    }
}
