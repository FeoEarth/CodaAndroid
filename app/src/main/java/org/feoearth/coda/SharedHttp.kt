// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Process-wide shared HTTP/2 connection pool and dispatcher so providers, audio probes,
 * signers, metadata fetchers, and Coil image loading reuse TLS sessions and worker threads
 * instead of spawning isolated thread pools and socket pools per subsystem.
 */
internal object SharedHttp {
    val dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 12
    }

    val connectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    private val defaults: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .eventListenerFactory(HttpDiagnostics)
            .connectionSpecs(listOf(okhttp3.ConnectionSpec.MODERN_TLS))
            .connectionPool(connectionPool)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    val verifier get() = defaults.hostnameVerifier
    val base: OkHttpClient by lazy { PluginRouting.secure(defaults.newBuilder()).build() }

    // CVE-2026-111943: compromised eMudhra (emSign) intermediate CA SPKI SHA-256 digests,
    // matching OkHttp 4.12.1 CertificateBlocklist for non-RealConnection TLS sockets.
    private val blockedSpkiSha256 = setOf(
        "43bffa19d6ef651451f6841e019931e96f6f2eaeff28ab4b6f1ce4576de2717b",
        "49dd353dc2b919a3770645117d0e60c16115e7d1bc259eefe734b00ea434fe5f",
        "5c0660a2b164910d8ff589c18e14552e9e0ec237dcefe2cb736d41a4811f81a0",
        "63ecefee431d49523bc1136c4e72d0206a477086caf606cd5cf025686c109cf8",
        "92c063d67e8f14db71d288e11266ffdaf69cbf115f7bab14f3bc2f68d25e0e30",
        "e0254c7fcdc265e2f0f8a428dabb75ab4ae039b4872d62f5ee57f0877d5a8a41",
        "ebed6475c2c2d80fcb199f3fe8dd6e6b3ce60b77eb15d4e42c3dec0c6f5b5105",
        "ec4ffa1ad0ac88081314b7aaffef6a91f97cd57291bb5ba686c5415f5eb4f6b6",
    )

    internal fun rejectCompromisedPeerCertificates(certificates: Array<out java.security.cert.Certificate>) {
        if (certificates.any { cert ->
                cert is java.security.cert.X509Certificate &&
                    Hashing.sha256Hex(cert.publicKey.encoded) in blockedSpkiSha256
            }) {
            throw javax.net.ssl.SSLPeerUnverifiedException("证书链包含已吊销的受影响中间证书")
        }
    }

    /** HttpCore and the explicit TLS check use the same trust and name checks as
     * pooled calls. The verified DNS address is only for TCP/CONNECT, never SNI. */
    fun verifiedTls(client: OkHttpClient, socket: java.net.Socket, target: okhttp3.HttpUrl): javax.net.ssl.SSLSocket {
        val tls = client.sslSocketFactory.createSocket(socket, target.host, target.port, true) as javax.net.ssl.SSLSocket
        try {
            val versions = okhttp3.ConnectionSpec.MODERN_TLS.tlsVersions.orEmpty().map { it.javaName }
            tls.enabledProtocols = tls.enabledProtocols.filter { it in versions }.toTypedArray()
            // On API 23 createSocket carries the peer hostname. Always verify it after the handshake.
            if (android.os.Build.VERSION.SDK_INT >= 24) tls.sslParameters = tls.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                if (SourceAddresses.literal(target.host) == null)
                    serverNames = listOf(javax.net.ssl.SNIHostName(target.host))
            }
            tls.startHandshake()
            if (!client.hostnameVerifier.verify(target.host, tls.session))
                throw javax.net.ssl.SSLPeerUnverifiedException("证书与服务地址不符")
            rejectCompromisedPeerCertificates(tls.session.peerCertificates)
            return tls
        } catch (failure: Exception) {
            runCatching { tls.close() }
            throw failure
        }
    }

    val imageClient: OkHttpClient by lazy {
        base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                // OkHttp skips Dns.lookup for IP literals. Check the initial address
                // and every redirect before opening the socket, including on cache misses.
                val original = chain.request()
                if (!original.url.isHttps || original.method !in setOf("GET", "HEAD")) throw java.io.IOException("封面需要 HTTPS")
                var request = original.newBuilder().removeHeader("Authorization").removeHeader("Cookie")
                    .removeHeader("Cookie2").removeHeader("Proxy-Authorization").removeHeader("Host").build()
                for (hop in 0..8) {
                    val url = request.url
                    PluginNetworkPolicy.url(url.toString(), { true }, setOf(url.host))
                    val response = chain.proceed(request)
                    val next = response.header("Location")?.takeIf { response.isRedirect }?.let(url::resolve)
                        ?: return@addInterceptor response
                    response.close()
                    if (next.scheme != url.scheme) throw java.io.IOException("封面重定向协议不符")
                    request = if (next.originKey() == url.originKey()) request.newBuilder().url(next).build()
                        else Request.Builder().url(next).method(request.method, null).build()
                }
                throw java.io.IOException("封面重定向次数过多")
            }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

/** Propagate platform throttling without exposing URLs, request headers or response bodies. */
internal class MusicRateLimit(retryAfter: String?, now: Long = System.currentTimeMillis()) :
    java.io.IOException("平台请求过于频繁（HTTP 429）") {
    val waitMs: Long = retryAfter?.trim()?.let { value ->
        value.toLongOrNull()?.coerceIn(0, Long.MAX_VALUE / 1000)?.times(1000)
            ?: runCatching {
                java.time.ZonedDateTime.parse(value, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toInstant().toEpochMilli() - now
            }.getOrNull()
    }?.coerceAtLeast(60_000) ?: 60_000
}

/**
 * A listener is created on newCall's thread, before OkHttp dispatches async work.
 * Retain only trace IDs, numeric status and an elapsed clock, never a Call or Request.
 */
internal object HttpDiagnostics : okhttp3.EventListener.Factory {
    override fun create(call: okhttp3.Call): okhttp3.EventListener {
        if (!CodaLogger.enabled(LogLevel.ERROR)) return okhttp3.EventListener.NONE
        val generation = CodaLogger.generation
        val parent = CodaLogger.current()
        val stage = call.request().tag(NetworkStage::class.java) ?: NetworkStage.Request
        if (parent != null && parent.generation != generation) return okhttp3.EventListener.NONE
        return object : okhttp3.EventListener() {
            private val started = if (CodaLogger.enabled()) System.nanoTime() else 0L
            private var code = 0
            private var handshaking = false

            override fun connectStart(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                handshaking = false
            }
            override fun secureConnectStart(call: okhttp3.Call) { handshaking = true }
            override fun secureConnectEnd(call: okhttp3.Call, handshake: okhttp3.Handshake?) { handshaking = false }

            override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
                if (!active()) return
                NetworkEvents.response(response.code, stage)
                code = response.code
            }

            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                if (!active()) return
                val kind = classifyPlaybackFailure(ioe)
                if ((!call.isCanceled() || kind == PlaybackFailureKind.Timeout) && kind != PlaybackFailureKind.Cancelled)
                    NetworkEvents.failure(ioe, stage, diagnosis = diagnoseTransport(ioe, handshaking))
                if (kind == PlaybackFailureKind.Cancelled || call.isCanceled() && kind != PlaybackFailureKind.Timeout) {
                    if (CodaLogger.enabled(LogLevel.DEBUG)) CodaLogger.event(LogModule.NETWORK, "http.cancelled",
                        LogLevel.DEBUG, trace = CodaLogger.child(parent) ?: return)
                    return
                }
                logFailure(LogModule.NETWORK, "http", ioe, started, trace = CodaLogger.child(parent) ?: return)
            }

            override fun callEnd(call: okhttp3.Call) {
                if (!active()) return
                val level = if (code >= 400) LogLevel.ERROR else LogLevel.INFO
                if (!CodaLogger.enabled(level)) return
                val elapsed = if (started == 0L) 0L else System.nanoTime() - started
                if (code == 206 && !HttpRangeSummary.sample(generation, elapsed)) return
                val span = CodaLogger.child(parent)?.takeIf { it.generation == generation } ?: return
                CodaLogger.event(LogModule.NETWORK, "http.response", level, value = code.toLong(), trace = span,
                    elapsedMs = if (started != 0L) elapsed / 1_000_000 else null)
            }

            private fun active() = generation == CodaLogger.generation && CodaLogger.enabled(LogLevel.ERROR)
        }
    }
}
