// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import okio.source
import okio.sink
import org.apache.hc.core5.http.HttpException
import org.apache.hc.core5.http.config.Http1Config
import org.apache.hc.core5.http.impl.io.DefaultBHttpClientConnection
import org.apache.hc.core5.http.io.entity.ByteArrayEntity
import org.apache.hc.core5.http.io.entity.EntityTemplate
import org.apache.hc.core5.http.message.BasicClassicHttpRequest
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket

/**
 * One explicitly granted HTTP hop. Android's application-wide cleartext policy stays disabled.
 * HttpCore only frames HTTP/1.1 on an already vetted socket. No shared cookies, authenticators,
 * connection pool or automatic redirects. Plugin sockets handle system tunnels after DNS validation.
 * Exact local targets use this path for both HTTP and verified TLS, without sharing a pooled route.
 */
internal class SourceHttpTransport(
    private val socketFactory: () -> Socket = { PluginRouting.RoutedSocket("http") },
    private val dns: okhttp3.Dns = lxPublicDns,
    private val grant: (String, okhttp3.HttpUrl) -> AddressGrant? = { _, _ -> null },
    private val blocked: (String, String) -> Unit = { _, _ -> },
    private val authorizeMedia: ((String, URI, Boolean) -> Unit)? = null,
    private val authorize: (String, URI) -> Unit,
) {
    private val active = ConcurrentHashMap<Socket, String>()

    private val streams = ConcurrentHashMap<Call, String>()

    fun cancel(id: String) {
        streams.forEach { (call, owner) -> if (owner == id) call.cancel() }
        active.forEach { (socket, owner) -> if (owner == id) runCatching { socket.close() } }
    }

    fun interceptor(id: String, media: Boolean = false) = Interceptor { chain ->
        val request = chain.request()
        if (media) mediaHop(id, chain, request)
        else if (request.url.isHttps && grant(id, request.url)?.localIp == null) chain.proceed(request)
        else exchange(id, chain, request)
    }

    fun mediaHop(id: String, chain: Interceptor.Chain, request: Request): Response {
        val safe = request.mediaRead()
        val call = chain.call()
        streams[call] = id
        return trackResponse({ streams.remove(call) }) {
            val rule = grant(id, safe.url)
            if (rule?.audio == false) throw CustomSourceAccessDenied(safe.url.originKey())
            if (safe.url.isHttps && rule?.localIp == null) {
                val uri = lxNetworkUrl(safe.url.toString())
                if (authorizeMedia != null) authorizeMedia(id, uri, false) else authorize(id, uri)
                if (grant(id, safe.url) != rule) throw CustomSourceAccessDenied(safe.url.originKey())
                chain.proceed(safe)
            } else exchange(id, chain, safe, media = true)
        }
    }

    private fun exchange(id: String, chain: Interceptor.Chain, request: Request, media: Boolean = false): Response {
        val uri = lxNetworkUrl(request.url.toString())
        if (uri.scheme == "https" && grant(id, request.url)?.localIp == null) throw IOException("无效的本地目标")
        return send(id, chain, request, uri, media = media)
    }

    // Plugin HTTP is separately authorized. OkHttp forbids GET bodies. Only for this case
    // use the same pinned socket with the client's trust manager and hostname verification.
    fun pluginHop(chain: Interceptor.Chain, client: OkHttpClient, getBody: RequestBody?,
        request: Request = chain.request(), media: Boolean = false): Response {
        require(!request.url.isHttps || getBody != null || grant("plugin", request.url)?.localIp != null)
        require(getBody == null || request.method == "GET")
        return send("plugin", chain, request, request.url.toUri(), client, getBody, media)
    }

    private fun send(
        id: String, chain: Interceptor.Chain, request: Request, uri: URI,
        plugin: OkHttpClient? = null, getBody: RequestBody? = null, media: Boolean = false,
    ): Response {
        val rule = grant(id, request.url)
        val downgrade = !request.url.isHttps && request.tag(SecureMediaOrigin::class.java) != null
        fun checkTarget() {
            if (media && authorizeMedia != null) authorizeMedia(id, uri, downgrade) else authorize(id, uri)
        }
        fun checkAccess() {
            checkTarget()
            if (grant(id, request.url) != rule || rule?.localIp != null && !NetworkSettings.current.local)
                throw CustomSourceAccessDenied(request.url.originKey())
            if (media && rule?.audio == false) throw CustomSourceAccessDenied(request.url.originKey())
            if (request.url.isHttps) return
            if (NetworkSettings.current.http == HttpPolicy.Strict || media && !NetworkSettings.current.audio)
                throw SourceHttpBlocked(request.url.originKey())
            try {
                request.requireCleartextConsent(rule, getBody != null)
            } catch (failure: PluginFailure) {
                if (plugin != null) throw failure
                val origin = request.url.originKey()
                blocked(id, origin)
                throw CustomSourceAccessDenied(origin, "请在网络地址授权中确认明文凭证与正文")
            }
        }
        checkAccess()
        val call = chain.call()
        val open = java.util.concurrent.atomic.AtomicReference<Socket>()
        val trace = request.tag(PluginRequestTrace::class.java)
        val started = System.nanoTime()
        val budget = call.timeout().timeoutNanos()
        val watch = watchdog.scheduleWithFixedDelay({
            if (call.isCanceled() || budget > 0 && System.nanoTime() - started >= budget) runCatching { open.get()?.close() }
        }, 100, 100, TimeUnit.MILLISECONDS)
        fun release() {
            watch.cancel(false)
            open.getAndSet(null)?.let { socket ->
                active.remove(socket)
                runCatching { socket.close() }
            }
        }
        try {
            // Resolve once and pin the checked IP. Recheck after DNS and before writing any bytes.
            trace?.stage = "DNS"
            val local = rule?.takeIf { it.localIp != null }?.localDestination(okhttp3.Dns.SYSTEM::lookup)
            val addresses = if (local == null) dns.lookup(request.url.host) else listOf(local)
            val virtual = plugin != null && request.url.isHttps && getBody != null &&
                addresses.isNotEmpty() && addresses.all(SourceAddresses::synthetic)
            if (addresses.isEmpty() || local == null && !virtual && addresses.any(::lxLocalAddress)) throw PluginDnsBlocked(false)
            trace?.stage = "连接"
            var target: InetSocketAddress? = null
            for ((i, address) in addresses.withIndex()) {
                checkAccess()
                if (call.isCanceled()) throw IOException("请求已取消")
                val candidate = if (local == null) socketFactory() else PluginRouting.RoutedSocket(
                    request.url.scheme, localTarget = InetSocketAddress(local, request.url.port))
                active[candidate] = id
                open.set(candidate)
                if (virtual && candidate !is PluginRouting.RoutedSocket) throw PluginDnsBlocked(true)
                try {
                    trace?.stage = "连接"
                    candidate.soTimeout = chain.readTimeoutMillis()
                    target = InetSocketAddress(address, request.url.port)
                    candidate.connect(target, chain.connectTimeoutMillis())
                    break
                } catch (e: IOException) {
                    // Only prior to TLS and sending. No replay of an upload, GET body or write.
                    if (i == addresses.lastIndex || call.isCanceled() || e is PluginDnsBlocked ||
                        e is PluginTunnelFailure && e.kind !in setOf(PluginTunnelKind.Connect, PluginTunnelKind.Closed)) throw e
                    active.remove(candidate)
                    runCatching { candidate.close() }
                }
            }
            val socket = checkNotNull(open.get())
            val connection = DefaultBHttpClientConnection(config)
            val connected = if (request.url.isHttps) {
                trace?.stage = "TLS"
                SharedHttp.verifiedTls(plugin ?: SharedHttp.base, socket, request.url)
            } else socket
            trace?.connected(checkNotNull(target), socket.remoteSocketAddress != target,
                (connected as? SSLSocket)?.session?.protocol)
            connection.bind(connected)
            val wire = sourceHttpRequest(request, plugin != null, getBody)
            checkAccess()
            if (call.isCanceled()) throw IOException("请求已取消")
            trace?.stage = "发送请求"
            connection.sendRequestHeader(wire)
            if (wire.entity != null) connection.sendRequestEntity(wire)
            connection.flush()
            trace?.stage = "等待响应"
            var reply = connection.receiveResponseHeader()
            var interim = 0
            while (reply.code in 100..199) {
                if (++interim > 4 || reply.code == 101) throw IOException("无效的 HTTP 响应")
                reply = connection.receiveResponseHeader()
            }
            if (request.method != "HEAD" && reply.code !in setOf(204, 304)) connection.receiveResponseEntity(reply)
            val result = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(reply.code).message(reply.reasonPhrase.orEmpty())
            for (header in reply.headers) result.addHeader(header.name, header.value.orEmpty())
            val entity = reply.entity
            val stream = entity?.content ?: ByteArrayInputStream(ByteArray(0))
            val body = object : ForwardingSource(stream.source()) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (call.isCanceled() || socket.isClosed) {
                        checkTarget()
                        throw IOException("请求已取消")
                    }
                    return try {
                        super.read(sink, byteCount).also {
                            if (call.isCanceled()) throw IOException("请求已取消")
                        }
                    } catch (e: IOException) {
                        checkTarget()
                        throw e
                    }
                }

                // Close the socket first. A cancelled range probe must never drain a full song.
                override fun close() = release()
            }.buffer().asResponseBody(entity?.contentType?.toMediaTypeOrNull(), entity?.contentLength ?: 0L)
            return result.body(body).build()
        } catch (error: Throwable) {
            release()
            if (error is HttpException || error is IllegalArgumentException) throw IOException("无效的 HTTP 响应", error)
            if (error is IOException) checkTarget()
            throw error
        }
    }

    private companion object {
        val config: Http1Config = Http1Config.custom().setMaxHeaderCount(128).setMaxLineLength(16_384).build()
        val watchdog = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "coda-source-http").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}

private val privateHeaders = setOf(
    "host", "connection", "proxy-connection", "transfer-encoding", "content-length", "accept-encoding",
    "authorization", "cookie", "cookie2", "proxy-authorization", "upgrade", "expect",
    PLAYBACK_DATA_SOURCE_CONTEXT_HEADER.lowercase(),
)

private fun sourceHttpRequest(request: Request, plugin: Boolean, getBody: RequestBody?): BasicClassicHttpRequest {
    val url = request.url
    val path = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
    val wire = BasicClassicHttpRequest(request.method, path)
    for ((name, value) in request.headers) {
        if (name.lowercase() !in privateHeaders ||
            plugin && (name.equals("Authorization", true) || name.equals("Cookie", true))
        ) wire.addHeader(name, value)
    }
    val host = if (':' in url.host) "[${url.host}]" else url.host
    wire.setHeader("Host", if (url.port == okhttp3.HttpUrl.defaultPort(url.scheme)) host else "$host:${url.port}")
    wire.setHeader("Connection", "close")
    wire.setHeader("Accept-Encoding", "identity")
    (getBody ?: request.body)?.let { body ->
        wire.entity = if (plugin) {
            val length = body.contentLength()
            require(length >= 0)
            EntityTemplate(length, null, null) { stream ->
                val sink = stream.sink().buffer()
                body.writeTo(sink)
                sink.flush()
            }
        } else ByteArrayEntity(Buffer().also { body.writeTo(it) }.readByteArray(), null)
        wire.setHeader("Content-Length", wire.entity.contentLength.toString())
        if (!wire.containsHeader("Content-Type")) body.contentType()?.let { wire.setHeader("Content-Type", it.toString()) }
    }
    return wire
}
