// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.apache.hc.core5.http.impl.EnglishReasonPhraseCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Own the redirect loop. A fresh, authorized hop is the only way to change the destination. */
internal class PluginHttp(
    private val cookies: PluginCookies,
    private val url: (String) -> HttpUrl,
    private val live: () -> Unit,
    private val targetIsLocal: (HttpUrl) -> Boolean = { false },
    private val consent: (Request, Boolean) -> Unit = { _, _ -> },
    private val client: (HttpUrl, RequestBody?, () -> Unit) -> OkHttpClient = PluginNetworkPolicy::clientFor,
) {
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var cancelled = false

    fun cancel() {
        cancelled = true
        active.forEach(::cancelCall)
    }

    private fun cancelCall(call: Call) {
        call.cancel()
        (call.request().body as? PluginUpload)?.cancel()
    }

    fun check() {
        if (cancelled || Thread.currentThread().isInterrupted || CodaHostJob.cancellationReason() != null) cancelled()
        live()
    }

    fun execute(
        initial: Request, getBody: RequestBody?, useCookies: Boolean, redirect: String, timeout: Long,
        service: ServiceSpec? = null, trace: PluginRequestTrace? = null,
    ): JSONObject {
        val signer = service != null
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout)
        var current = if (trace == null) initial else initial.newBuilder()
            .tag(PluginRequestTrace::class.java, trace).build()
        val observer = trace ?: PluginRequestTrace("unknown", "fetch")
        val recovery = PluginExchangeRecovery(
            !signer && getBody == null && initial.body == null && initial.method in setOf("GET", "HEAD"),
            deadline, observer, ::check,
        )
        var remainingBody = getBody
        var hop = 0
        while (hop <= 8) {
            check()
            observer.target(current.url)
            trace?.stage = "读取 Cookie"
            // A cookie jar is scoped to domains rather than origins. Do not reconstruct
            // credentials stripped by next() on a redirect to a different port or scheme.
            val request = if (useCookies && current.header("Cookie") == null &&
                (hop == 0 || current.url.originKey() == initial.url.originKey())) {
                cookies.header(current.url)?.let { current.newBuilder().header("Cookie", it).build() } ?: current
            } else current
            consent(request, remainingBody != null)
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) expired()
            val body = remainingBody
            var retryAfter: List<String>? = null
            val transport = client(request.url, body) {
                check()
                if (!request.url.isHttps || targetIsLocal(request.url)) {
                    url(request.url.toString())
                }
            }.newBuilder()
                .apply {
                    recovery.install(this, hop)
                    // Suppress OkHttp's automatic 408/503 follow-up but return the
                    // original status, body and Retry-After values to the script.
                    addNetworkInterceptor { chain ->
                        val response = chain.proceed(chain.request())
                        if (response.code == 408 || response.code == 503) {
                            retryAfter = response.headers("Retry-After")
                            response.newBuilder().header("Retry-After", "1").build()
                        } else response
                    }
                }
                .callTimeout(remaining, TimeUnit.MILLISECONDS)
                .readTimeout(remaining, TimeUnit.MILLISECONDS)
                .writeTimeout(remaining, TimeUnit.MILLISECONDS)
                .connectTimeout((remaining / 2).coerceIn(1L, 5_000L), TimeUnit.MILLISECONDS)
                .build()
            observer.protocols = transport.protocols
            val call = transport.newCall(request)
            val cancellation = CodaHostJob.attach { cancelCall(call) }
            active.add(call)
            try {
                check()
                trace?.stage = "连接"
                val reply = PluginRouting.withRouteObserver(observer::routeSelected, observer) { call.execute() }
                reply.use { raw ->
                    val response = retryAfter?.let { values ->
                        raw.newBuilder().removeHeader("Retry-After").apply {
                            values.forEach { addHeader("Retry-After", it) }
                        }.build()
                    } ?: raw
                    trace?.status = response.code
                    if (!signer) NetworkEvents.response(response.code)
                    check()
                    if (System.nanoTime() >= deadline) expired()
                    if (call.isCanceled()) cancelled()
                    val location = response.header("Location")
                    trace?.stage = "保存 Cookie"
                    if (useCookies) cookies.receive(request.url, response.headers("Set-Cookie"))
                    trace?.stage = if (signer) "签名服务" else "响应"
                    if (signer) PluginSignerRoute.checkStatus(response.code, request.header("Authorization") != null)
                    if (response.code !in REDIRECT_CODES || location == null || redirect == "manual") {
                        trace?.stage = "读取响应"
                        val result = response.json(hop != 0, service)
                        check()
                        if (System.nanoTime() >= deadline) expired()
                        if (call.isCanceled()) cancelled()
                        trace?.stage = "完成"
                        return result
                    }
                    trace?.stage = "重定向授权"
                    if (redirect == "error" || hop == 8) fail()
                    if (response.code == 303) remainingBody = null
                    current = next(current, remainingBody, response.code, location)
                    hop++
                }
            } catch (failure: IOException) {
                check()
                val timedOut = System.nanoTime() >= deadline || failure is InterruptedIOException ||
                    failure is PluginTunnelFailure && failure.kind == PluginTunnelKind.Timeout
                if (call.isCanceled() && !timedOut) cancelled()
                // This is host evidence, not a new plugin error code. An OAuth profile
                // POST can only continue if it never got as far as writing a request.
                val resumable = hop == 0 && !signer && initial.url.isHttps && !targetIsLocal(initial.url) &&
                    getBody == null && initial.body !is PluginUpload && (initial.method in setOf("GET", "HEAD") ||
                    initial.method == "POST" && !recovery.enteredNetwork)
                if (!timedOut && (recovery.isolate(call, failure) ||
                        resumable && recovery.reconnect(call, transport, failure))) {
                    if (url(current.url.toString()) != current.url) fail()
                    continue
                }
                // The event listener also tracks TLS phase and route for calls without
                // a plugin health log. Keep the terminal diagnosis independent of logging.
                observer.failed(failure)
                if (failure is PluginFailure) throw failure
                val diagnosis = observer.diagnosis ?: diagnoseTransport(failure)
                NetworkEvents.failure(failure, if (signer) NetworkStage.Signing else NetworkStage.Request,
                    diagnosis = diagnosis, path = observer.path)
                throw PluginFailure(if (timedOut) "timeout" else "network",
                    if (timedOut) "插件网络请求超时" else "插件网络请求失败",
                    transport = diagnosis.fault, allowResume = resumable)
            } finally {
                active.remove(call)
                cancellation.close()
            }
        }
        fail()
    }

    private fun next(request: Request, getBody: RequestBody?, status: Int, location: String): Request {
        if ('\\' in location || location.any { it.code < 32 }) fail()
        val target = url(request.url.resolve(location)?.toString() ?: fail())
        val previous = request.url
        val sameOrigin = previous.host == target.host && previous.port == target.port && previous.scheme == target.scheme
        val convert = status == 303 && request.method != "HEAD" || status in 301..302 && request.method == "POST"
        // Do not replay uploads or other side effects. A GET body is scoped to its original origin.
        if (!convert && request.method !in setOf("GET", "HEAD") || getBody != null && !sameOrigin) fail()
        val result = request.newBuilder().url(target)
        if (convert) result.get()
        for (header in request.headers.names()) {
            val key = header.lowercase()
            if ((!sameOrigin && key !in SAFE_FORWARD) || (convert && key.startsWith("content-"))) result.removeHeader(header)
        }
        return result.build()
    }

    private fun Response.json(redirected: Boolean, service: ServiceSpec?): JSONObject {
        val signer = service != null
        val raw = body?.source()?.let {
            if (it.request(MAX_RESPONSE + 1)) throw PluginFailure("network", "插件网络响应过大")
            it.readByteArray()
        } ?: ByteArray(0)
        val bytes = if (service != null) PluginSignerRoute.result(service, raw, request) else raw
        val fields = JSONObject()
        val pairs = JSONArray()
        for (name in headers.names()) {
            val key = name.lowercase()
            if (signer) continue
            val values = headers(name)
            // Set-Cookie is not a comma list (Expires alone can contain a comma).
            fields.put(key, if (key == "set-cookie") values.firstOrNull() else values.joinToString(", "))
            if (key == "set-cookie") values.forEach { line ->
                val pair = line.substringBefore(';').trim()
                if (pair.indexOf('=') > 0) pairs.put(pair)
            }
        }
        if (signer) fields.put("content-type", "application/json; charset=utf-8")
        val reason = message.takeUnless { signer }.orEmpty().ifEmpty {
            if (code in 100..599) EnglishReasonPhraseCatalog.INSTANCE.getReason(code, Locale.US).orEmpty() else ""
        }
        return JSONObject().put("status", code).put("statusText", reason)
            .put("url", service?.route?.toString() ?: request.url.toString())
            .put("redirected", redirected).put("headers", fields).put("setCookies", pairs)
            .put("body", Base64.getEncoder().encodeToString(bytes))
    }

    private companion object {
        const val MAX_RESPONSE = 8L * 1024 * 1024
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        val SAFE_FORWARD = setOf("user-agent", "accept", "accept-language", "range")
        fun expired(): Nothing = throw PluginFailure("timeout", "插件网络请求超时")
        fun cancelled(): Nothing = throw PluginFailure("cancelled", "插件请求已取消")
        fun fail(): Nothing = throw PluginFailure("network", "插件网络请求失败")
    }
}
