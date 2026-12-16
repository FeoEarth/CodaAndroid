// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A resource is a public CDN address, never an API request. Carry no JS headers or credentials.
 * The object (including the cipher) stays in memory and is never encoded in a URI or cache key. */
internal class PluginMedia(
    val provider: MusicProvider,
    val revision: String,
    raw: String,
    private val liveGrants: () -> PluginGrants,
    private val cancellation: LxRequestCancellation,
    qmc: String? = null,
    val downloadRights: DownloadRights = DownloadRights.Denied,
    private val reserved: List<ServiceSpec> = emptyList(),
    val ranges: PluginByteRanges? = null,
    private val rejectAddress: () -> Unit = {},
) {
    // Only a download resolution can carry non-denied rights. A playback URL can
    // never turn into a download capability through a shared probe or redirect.
    private val download = downloadRights != DownloadRights.Denied
    private fun validateTarget(raw: String, downgrade: Boolean = false) =
        pluginMediaUrl(raw, grants = liveGrants(), download = download, reserved = reserved, downgrade = downgrade)
    val url = validateTarget(raw)

    private fun checkHop() = if (download) checkDownload() else check()

    fun checkDownload() {
        check()
        if (downloadRights == DownloadRights.Denied || !provider.allowsDownload() ||
            PlaybackAccounts.version(provider).expired) throw DownloadNotAuthorizedException()
    }

    fun check() {
        checkAudioRequest()
        if (cancellation.isCancelled() || !PluginHub.isScript(provider) || PluginHub.revision(provider) != revision ||
            !PluginHub.supports(provider, "playback.audio@1", "getAudioSource")) {
            throw TrackUnavailable("音频插件或账号授权已变更")
        }
    }

    private val direct = SourceHttpTransport(
        grant = { _, target -> liveGrants().addresses.entry(target) },
        authorizeMedia = { _, uri, downgrade ->
            checkHop()
            validateTarget(uri.toString(), downgrade)
        },
    ) { _, _ -> denyPlugin("插件音频授权只能用于音频请求") }

    private fun cancellationListener() = object : EventListener() {
        private var release: (() -> Unit)? = null
        override fun callStart(call: Call) {
            val session = cancellation.register(call::cancel)
            val consumer = LxRequestCancellation.track(call::cancel)
            release = { session(); consumer() }
        }

        private fun detach() {
            release?.invoke()
            release = null
        }

        override fun callEnd(call: Call) = detach()
        override fun callFailed(call: Call, ioe: IOException) = detach()
    }

    private val base = PluginNetworkPolicy.client.newBuilder().apply {
        eventListenerFactory { cancellationListener() }
        // Run before the HTTP adapter too. A redirect must never carry credentials from another stack.
        interceptors().add(0, Interceptor { chain ->
            val original = chain.request()
            if (original.url != url) throw IOException("音频请求地址已变更")
            val initial = original.mediaRead()
            var request = initial
            repeat(5) {
                checkHop()
                val target = validateTarget(request.url.toString(), request.tag(SecureMediaOrigin::class.java) != null)
                val response = try {
                    if (target.isHttps && liveGrants().addresses.entry(target)?.localIp == null) chain.proceed(request)
                    else {
                        // OkHttp's callEnd fires as soon as an application interceptor returns a
                        // synthetic response. Keep the session attached until HttpCore's body closes.
                        val call = chain.call()
                        val detach = cancellation.register(call::cancel)
                        val consumer = LxRequestCancellation.track(call::cancel)
                        trackResponse({ detach(); consumer() }) {
                            direct.pluginHop(chain, PluginNetworkPolicy.client, null, request, media = true)
                        }
                    }
                } catch (error: IOException) {
                    if (!chain.call().isCanceled()) NetworkEvents.failure(error, NetworkStage.Media)
                    throw error
                }
                NetworkEvents.response(response.code, NetworkStage.Media)
                // Keep redirected, possibly signed targets out of Media3 redirected-URI metadata.
                if (!response.isRedirect) {
                    try {
                        ranges?.validate(initial.header("Range"), response)
                    } catch (error: IOException) {
                        response.close()
                        throw error
                    }
                    return@Interceptor response.newBuilder().request(initial).build()
                }
                response.close()
                val next = response.header("Location")?.let(request.url::resolve)
                if (next == null) throw IOException("音频重定向无效")
                request = request.newBuilder().url(next).afterSecureMedia(target.isHttps).build()
            }
            throw IOException("音频重定向次数过多")
        })
    }.build()

    private val decryption = qmc?.let { key ->
        val (material, length) = if (key.isEmpty()) readEmbedded() else key to null
        try {
            QmcCipher.fromEkey(material) to length
        } catch (_: IllegalArgumentException) {
            throw IOException("音频密钥无效")
        }
    }

    val client: OkHttpClient = if (decryption == null) base else base.newBuilder().apply {
        interceptors().add(0, Interceptor { chain ->
            val response = chain.proceed(chain.request())
            if (!response.isSuccessful) response else try {
                response.clearAudio(decryption.first, decryption.second)
            } catch (error: Throwable) {
                response.close()
                throw error
            }
        })
    }.build()

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun onPlayerError(error: PlaybackException, id: String): Int? {
        if (error.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) return null
        rejectAddress()
        val status = generateSequence<Throwable>(error) { it.cause }.take(8)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode?.takeIf { it in 100..599 } ?: 0
        CodaLogger.event(LogModule.PLAYBACK, "plugin.media.http", LogLevel.ERROR,
            value = status.toLong(), trace = PlaybackTimeline.traceFor(id))
        return status
    }

    fun authorizeRange(raw: String) {
        checkHop()
        if (validateTarget(raw) != url) throw IOException("音频请求地址已变更")
    }

    private fun readEmbedded(): Pair<String, Long> {
        val max = 16384L
        val call = base.newCall(Request.Builder().url(url).header("Range", "bytes=-$max").build())
        call.timeout().timeout(6, TimeUnit.SECONDS)
        val detach = LxRequestCancellation.track(call::cancel)
        try {
            call.execute().use { response ->
                val range = response.header("Content-Range").orEmpty()
                val size = range.substringAfterLast('/').toLongOrNull()
                val body = response.body
                if (response.code != 206 || size == null || size <= 0L || body == null ||
                    range != "bytes ${(size - max).coerceAtLeast(0)}-${size - 1}/$size") {
                    throw IOException("无法读取音频尾部")
                }
                val tail = body.source().readByteArray(minOf(max, size))
                if (tail.size.toLong() == minOf(max, size)) QmcCipher.embedded(tail, size)?.let { return it }
                throw IOException("未提供有效的音频密钥")
            }
        } finally { detach() }
    }
}

internal fun pluginMediaUrl(
    raw: String, exact: Set<String> = emptySet(), grants: PluginGrants? = null,
    download: Boolean = false, reserved: List<ServiceSpec> = emptyList(),
    downgrade: Boolean = false,
): HttpUrl {
    if (raw.length !in 1..16384 || '#' in raw) throw IOException("无效的音频地址")
    if (grants != null && ("playback" in grants.deniedFeatures || download && "download" in grants.deniedFeatures))
        denyPlugin("请在插件权限中开启相应的播放或下载功能")
    val target = PluginNetworkPolicy.url(raw, { true }, grants?.hosts ?: exact, grants, media = true, downgrade = downgrade)
    if (reserved.any { it.reserves(target) }) denyPlugin("签名请求不能作为音频地址")
    return target
}

/** Decrypt relative to the actual response offset. A server may ignore Range and answer 200. */
private fun Response.clearAudio(cipher: QmcCipher, audioSize: Long?): Response {
    val body = body ?: throw IOException("音频为空")
    val start = when (code) {
        200 -> 0L
        206 -> header("Content-Range")?.substringBefore('-')?.removePrefix("bytes ")?.toLongOrNull()
        else -> null
    } ?: throw IOException("音频字节范围无效")
    if (start < 0 || start >= (audioSize ?: Long.MAX_VALUE)) throw IOException("音频字节范围无效")
    val length = if (audioSize == null) body.contentLength() else
        minOf(audioSize - start, body.contentLength().takeIf { it >= 0L } ?: Long.MAX_VALUE)
    val source = object : ForwardingSource(body.source()) {
        private val buffer = ByteArray(8192)
        private var position = start
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0L
            val available = (audioSize ?: Long.MAX_VALUE) - position
            if (available <= 0L) return -1
            val n = body.source().read(buffer, 0, minOf(available, byteCount, buffer.size.toLong()).toInt())
            if (n <= 0) return n.toLong()
            cipher.apply(buffer, position, n)
            sink.write(buffer, 0, n)
            position += n
            return n.toLong()
        }
    }
    return newBuilder().body(source.buffer().asResponseBody(body.contentType(), length)).apply {
        if (audioSize != null) {
            header("Content-Length", length.toString())
            if (code == 206) header("Content-Range", "bytes $start-${start + length - 1}/$audioSize")
        }
    }.build()
}
