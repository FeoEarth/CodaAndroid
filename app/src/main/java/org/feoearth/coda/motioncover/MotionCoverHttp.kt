// SPDX-License-Identifier: AGPL-3.0-or-later
// Public storefront lookup adapted from Coda 1e8deb62 MotionCoverStore.swift.
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

internal interface MotionCoverSource {
    suspend fun find(track: Track): MotionMatch
    suspend fun download(master: HttpUrl, destination: File)
}

internal class MotionMediaInvalid : IOException()

/** This client has no user session. Redirects never inherit credentials or change the allowed service. */
internal class MotionCoverHttp(
    private val calls: Call.Factory = client,
    private val select: (String, HttpUrl) -> HttpUrl?,
    private val validate: (File) -> Boolean = MotionCoverPlaylist::validate,
) : MotionCoverSource {
    constructor(context: Context) : this(select = { text, base -> MotionCoverPlaylist.variant(text, base, context) })

    @Volatile private var region = "cn"

    override suspend fun find(track: Track): MotionMatch = MotionCoverMatcher(
        searchPage = { page("search", it) }, albumPage = { page("album/$it") },
    ).find(track)

    private suspend fun page(path: String, term: String? = null): String {
        if (term != null && term.length > 512) return ""
        repeat(2) {
            val code = region
            val url = "https://music.apple.com/$code/$path".toHttpUrl().newBuilder().apply {
                if (term != null) addQueryParameter("term", term)
            }.build()
            val (landed, html) = text(url, catalog = true)
            val local = storefront(landed)
            if (local == null || local == code) return html
            // A regional redirect may have discarded the search query or the album path.
            region = local
        }
        throw IOException("Apple Music storefront changed twice")
    }

    override suspend fun download(master: HttpUrl, destination: File) {
        val (masterUrl, variants) = text(master)
        val selected = select(variants, masterUrl) ?: throw MotionMediaInvalid()
        val (mediaUrl, playlist) = text(selected)
        val media = MotionCoverPlaylist.mediaFile(playlist, mediaUrl) ?: throw MotionMediaInvalid()
        request(media.url, catalog = false) { response, context ->
            val length = response.body?.contentLength() ?: throw MotionMediaInvalid()
            if (length != -1L && length != media.length) throw MotionMediaInvalid()
            destination.outputStream().use { stream ->
                if (copy(response, stream, media.length, context) != media.length) throw MotionMediaInvalid()
                stream.fd.sync()
            }
        }
        currentCoroutineContext().ensureActive()
        if (!validate(destination)) throw MotionMediaInvalid()
    }

    private suspend fun text(url: HttpUrl, catalog: Boolean = false): Pair<HttpUrl, String> =
        request(url, catalog) { response, context ->
            val content = ByteArrayOutputStream()
            if (response.code != 404) copy(response, content, if (catalog) 5L shl 20 else 1L shl 20, context)
            response.request.url to content.toString(Charsets.UTF_8.name())
        }

    private fun copy(response: Response, out: OutputStream, limit: Long, context: CoroutineContext): Long {
        val body = response.body ?: throw IOException("Missing body")
        if (body.contentLength() > limit) throw IOException("Motion cover size limit")
        val input = body.byteStream()
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            context.ensureActive()
            val read = input.read(buffer)
            if (read == -1) return total
            total += read
            if (total > limit) throw IOException("Motion cover size limit")
            out.write(buffer, 0, read)
        }
    }

    /** Always called on the store's IO dispatcher, with the coroutine timeout covering the entire lookup. */
    private suspend fun <T : Any> request(
        origin: HttpUrl, catalog: Boolean, read: (Response, CoroutineContext) -> T,
    ): T {
        var url = origin
        repeat(5) {
            currentCoroutineContext().ensureActive()
            if (!allowed(url, catalog)) throw IOException("Unexpected motion cover origin")
            PluginNetworkPolicy.url(url.toString(), { it == url.host })
            val request = Request.Builder().url(url).header("User-Agent", DESKTOP).build()
            val call = calls.newCall(request)
            val result = suspendCancellableCoroutine<T?> { waiter ->
                waiter.invokeOnCancellation { call.cancel() }
                waiter.resumeWith(runCatching {
                    call.execute().use { response ->
                        when {
                            response.isRedirect -> {
                                url = response.headers("Location").singleOrNull()?.let(url::resolve)
                                    ?: throw IOException("Invalid redirect")
                                null
                            }
                            response.code == 200 || catalog && response.code == 404 ->
                                read(response, waiter.context)
                            else -> throw IOException("HTTP ${response.code}")
                        }
                    }
                })
            }
            if (result != null) return result
        }
        throw IOException("Motion cover redirect limit")
    }

    companion object {
        private const val DESKTOP = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
        private val client by lazy {
            SharedHttp.base.newBuilder().cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false).followSslRedirects(false)
                .readTimeout(15, TimeUnit.SECONDS).callTimeout(120, TimeUnit.SECONDS).build()
        }

        internal fun storefront(url: HttpUrl): String? = url.pathSegments.firstOrNull()?.takeIf {
            it.length == 2 && it.all { character -> character in 'a'..'z' }
        }

        internal fun allowed(url: HttpUrl, catalog: Boolean): Boolean {
            if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.fragment != null || url.toString().length > 8192) return false
            return if (catalog) url.host == "music.apple.com"
            else url.host == "mvod.itunes.apple.com" || url.host == "mvod.itunes.apple.com.cn" ||
                url.host.endsWith(".mzstatic.com")
        }
    }
}
