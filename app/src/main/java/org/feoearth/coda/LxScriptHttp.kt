// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Base64
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * One script HTTP exchange. Each step is its own short method so ART verifies
 * ordinary try/catch instead of the nested `repeat` / `use` / non-local return
 * control flow that previously failed verification of [LxScriptHost].
 */
internal object LxScriptHttp {
    private const val JSON = "application/json"
    private const val FORM = "application/x-www-form-urlencoded"
    private const val PLAIN = "text/plain"
    private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private val methods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE")
    fun exchange(
        input: JSONObject,
        id: String,
        authorize: (URI) -> Unit,
        beginCall: (URI, okhttp3.Call) -> Unit,
        endCall: (okhttp3.Call) -> Unit,
        track: (okhttp3.Call, Boolean) -> Unit,
        deadlineNs: () -> Long,
        label: String,
        onApproval: (CustomSourceApprovalRequired) -> Unit,
        client: okhttp3.OkHttpClient = lxScriptClient,
    ): JSONObject {
        val response = JSONObject().put("id", id)
        try {
            val payload = fetch(input, authorize, beginCall, endCall, track, deadlineNs, client)
            response.put("response", payload)
        } catch (error: CustomSourceApprovalRequired) {
            onApproval(error)
            response.put("error", error.message ?: "请先授权音源访问")
        } catch (error: SourceHttpBlocked) {
            // Preserve the policy error even if the script would replace it with a generic failure.
            throw error
        } catch (error: CustomSourceAccessDenied) {
            response.put("error", error.message ?: "已拒绝音源访问")
        } catch (error: LxServiceCoolingDown) {
            throw error
        } catch (error: LxRequestTimeout) {
            throw error
        } catch (error: LxServiceLimit) {
            throw error
        } catch (error: LxServiceUnavailable) {
            throw error
        } catch (error: LxQueryCancelled) {
            throw error
        } catch (error: IOException) {
            if (LxPriorityRequestScheduler.isTransientNetworkFailure(error)) throw error
            LxLog.failure("request", label, error)
            response.put("error", "音源网络请求失败")
        } catch (error: Exception) {
            LxLog.failure("request", label, error)
            response.put("error", "音源网络请求失败")
        }
        return response
    }

    /** The caller supplies a per-runtime authorization scope; request IDs are deliberately excluded. */
    fun requestKey(input: JSONObject, authorizationScope: String): String {
        val canonical = JSONObject()
        val fields = mutableListOf<String>()
        val names = input.keys()
        while (names.hasNext()) {
            val name = names.next()
            if (name != "id") fields += name
        }
        fields.sorted().forEach { name -> canonical.put(name, input.opt(name)) }
        return "lx-http:" + Hashing.sha256Hex((authorizationScope + "\n" + canonical).toByteArray())
    }

    // Build the same read-only request used by oneHop, before authorizing it.
    fun readRequest(input: JSONObject): Request? {
        val method = methodOf(input)
        if (method != "GET" && method != "HEAD") return null
        val target = lxNetworkUrl(input.getString("url"))
        val builder = Request.Builder().url(target.toASCIIString()).method(method, null)
        writeHeaders(builder, input.optJSONObject("headers"))
        return builder.build()
    }

    private fun fetch(
        input: JSONObject,
        authorize: (URI) -> Unit,
        beginCall: (URI, okhttp3.Call) -> Unit,
        endCall: (okhttp3.Call) -> Unit,
        track: (okhttp3.Call, Boolean) -> Unit,
        deadlineNs: () -> Long,
        client: okhttp3.OkHttpClient,
    ): JSONObject {
        var uri = lxNetworkUrl(input.getString("url"))
        authorize(uri)
        var method = methodOf(input)
        var body = requestBody(input, method)
        var headers = input.optJSONObject("headers")
        var hop = 0
        while (hop < 4) {
            val step = oneHop(uri, method, body, headers, input, authorize, beginCall, endCall, track, deadlineNs, client)
            val redirect = step.redirect
            if (redirect == null) return step.payload ?: throw IOException("音源网络请求失败")
            if (hop == 3) throw IOException("音源重定向次数过多")
            if (lxOrigin(uri) != lxOrigin(redirect)) {
                if (!step.switchToGet && body != null) throw IOException("不能跨域重发音源请求正文")
                headers = null
            }
            uri = redirect
            if (step.switchToGet) {
                method = "GET"
                body = null
            }
            hop += 1
        }
        throw IOException("音源重定向次数过多")
    }

    private fun oneHop(
        uri: URI,
        method: String,
        body: RequestBody?,
        headers: JSONObject?,
        input: JSONObject,
        authorize: (URI) -> Unit,
        beginCall: (URI, okhttp3.Call) -> Unit,
        endCall: (okhttp3.Call) -> Unit,
        track: (okhttp3.Call, Boolean) -> Unit,
        deadlineNs: () -> Long,
        client: okhttp3.OkHttpClient,
    ): Step {
        val ticket = LxServiceCooldown.block(uri, schedulerManaged = true)
        val builder = Request.Builder().url(uri.toASCIIString()).method(method, body).header("User-Agent", USER_AGENT)
        writeHeaders(builder, headers)
        val network = client.newCall(builder.build())
        network.timeout().timeout(callTimeoutMillis(input.optDouble("timeout", 0.0), deadlineNs()), TimeUnit.MILLISECONDS)
        track(network, true)
        var step: Step? = null
        var thrown: Throwable? = null
        try {
            beginCall(uri, network)
            val reply = network.execute()
            step = readAndClose(reply, uri, method, input, authorize, ticket)
        } catch (error: Throwable) {
            thrown = error
        }
        try {
            endCall(network)
        } catch (error: Throwable) {
            if (thrown == null) thrown = error else thrown.addSuppressed(error)
        }
        track(network, false)
        val failure = thrown
        if (failure != null) throw failure
        return step ?: throw IOException("音源网络请求失败")
    }

    private fun readAndClose(reply: Response, uri: URI, method: String, input: JSONObject, authorize: (URI) -> Unit, ticket: Long): Step {
        var step: Step? = null
        var thrown: Throwable? = null
        try {
            step = interpret(reply, uri, method, input, authorize, ticket)
        } catch (error: Throwable) {
            thrown = error
        }
        try {
            reply.close()
        } catch (error: Throwable) {
            if (thrown == null) thrown = error else thrown.addSuppressed(error)
        }
        val failure = thrown
        if (failure != null) throw failure
        return step ?: throw IOException("音源网络请求失败")
    }

    private fun interpret(reply: Response, uri: URI, method: String, input: JSONObject, authorize: (URI) -> Unit, ticket: Long): Step {
        val redirect = lxRedirect(reply.code, method, reply.header("Location"), uri, authorize)
        if (redirect != null) return Step(redirect.uri, redirect.switchToGet, null)
        if (reply.code == 429 || reply.code in 502..504) {
            LxServiceCooldown.note(uri, reply.code, reply.header("Retry-After"))
            throw LxServiceCooldown.denied(uri, reply.code)
        }
        if (reply.code in 200..299) LxServiceCooldown.recover(uri, ticket)
        return Step(null, false, responseJson(reply, input))
    }

    private fun methodOf(input: JSONObject): String {
        val method = input.optString("method", "GET").uppercase(Locale.ROOT)
        if (method !in methods) throw IOException("不支持的请求方法")
        return method
    }

    private fun requestBody(input: JSONObject, method: String): RequestBody? {
        if (method == "GET" || method == "HEAD") return null
        val formObject = input.optJSONObject("form") ?: input.optJSONObject("formData")
        val formValue = input.opt("formData")
        val formText = formValue as? String
        val raw = input.opt("body")
        val rawBody = if (raw == null || raw == JSONObject.NULL) null else raw
        if (formObject != null && rawBody == null) return encodedForm(formObject).toRequestBody(FORM.toMediaType())
        if (formText != null && rawBody == null) return formText.toRequestBody(FORM.toMediaType())
        if (rawBody is String) return rawBody.toRequestBody(PLAIN.toMediaType())
        if (rawBody != null) return rawBody.toString().toRequestBody(JSON.toMediaType())
        if (method == "POST" || method == "PUT" || method == "PATCH") return ByteArray(0).toRequestBody(null)
        return null
    }

    private fun encodedForm(form: JSONObject): String {
        val keys = form.keys()
        val out = StringBuilder()
        var first = true
        while (keys.hasNext()) {
            val key = keys.next()
            if (!first) out.append('&')
            first = false
            out.append(URLEncoder.encode(key, "UTF-8"))
            out.append('=')
            out.append(URLEncoder.encode(form.optString(key), "UTF-8"))
        }
        return out.toString()
    }

    private fun writeHeaders(builder: Request.Builder, headers: JSONObject?) {
        if (headers == null) return
        val keys = headers.keys()
        var count = 0
        while (keys.hasNext() && count < 32) {
            val name = keys.next()
            count += 1
            if (scriptHeaderAllowed(name) && !name.equals("Cookie", true) && !name.equals("Cookie2", true))
                builder.header(name, headers.optString(name).take(4096))
        }
    }

    private fun responseJson(reply: Response, input: JSONObject): JSONObject {
        val stream = reply.body?.byteStream()
        val bytes = if (stream == null) ByteArray(0) else lxReadLimited(stream, 2_000_000)
        val headerMap = JSONObject()
        val grouped = reply.headers.toMultimap()
        val names = grouped.keys.iterator()
        while (names.hasNext()) {
            val name = names.next()
            val values = grouped[name].orEmpty()
            val joined = StringBuilder()
            var index = 0
            while (index < values.size) {
                if (index > 0) joined.append(", ")
                joined.append(values[index])
                index += 1
            }
            headerMap.put(name.lowercase(Locale.ROOT), joined.toString())
        }
        val payload = JSONObject().put("statusCode", reply.code).put("statusMessage", reply.message).put("headers", headerMap)
        if (input.optBoolean("binary")) payload.put("bodyBase64", Base64.getEncoder().encodeToString(bytes))
        else payload.put("body", bytes.toString(Charsets.UTF_8))
        return payload
    }

    private fun callTimeoutMillis(requested: Double, deadlineNs: Long): Long {
        var remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        if (remaining < 1) remaining = 1
        var budget = remaining
        if (requested > 0) {
            var limited = requested
            if (limited > 15_000.0) limited = 15_000.0
            budget = limited.toLong()
            if (remaining < budget) budget = remaining
        }
        if (budget > 15_000) budget = 15_000
        if (budget < 1) budget = 1
        return budget
    }

    private class Step(val redirect: URI?, val switchToGet: Boolean, val payload: JSONObject?)
}

internal class LxServiceLimit(val origin: String, val status: Int, message: String) : Exception(message)

internal class LxServiceUnavailable(val origin: String, val status: Int, message: String) : IOException(message) {
    constructor(origin: String, message: String) : this(origin, 503, message)
}

/** A preflight hold, not a network attempt; the scheduler waits without consuming retry budget. */
internal class LxServiceCoolingDown(val origin: String, val status: Int, message: String) : Exception(message)

internal class LxQueryCancelled(message: String = "音质查询已取消") : Exception(message)

/**
 * One cooldown per network origin, shared by every script runtime, platform,
 * and quality query. A 429 uses Retry-After when the server sends one.
 */
internal object LxServiceCooldown {
    private const val MAX_ENTRIES = 256
    private const val ENTRY_TTL_MS = 15 * 60_000L
    private const val FLOOR_MS = 1_000L
    private const val RETRY_AFTER_DATE_FORMAT = "EEE, dd MMM yyyy HH:mm:ss zzz"
    private data class State(
        var untilMs: Long = 0L, var status: Int = 0, var message: String = "",
        var strikes: Int = 0, var epoch: Long = 0L, var updatedAtMs: Long = 0L,
    )
    private val gate = Any()
    private val states = LinkedHashMap<String, State>(MAX_ENTRIES, 0.75f, true)
    private val bootNs = System.nanoTime()
    var clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bootNs) }
    var wallClockMs: () -> Long = { System.currentTimeMillis() }

    fun block(uri: URI, schedulerManaged: Boolean = false): Long {
        val key = key(uri)
        synchronized(gate) {
            cleanupLocked(clockMs())
            val state = states[key] ?: return 0L
            if (state.untilMs <= clockMs()) return state.epoch
            if (schedulerManaged) throw LxServiceCoolingDown(key, state.status, state.message)
            if (state.status == 429) throw LxServiceLimit(key, 429, state.message)
            throw LxServiceUnavailable(key, state.status, state.message)
        }
    }

    fun note(uri: URI, status: Int, retryAfter: String?) {
        val key = key(uri)
        val now = clockMs()
        val wait = waitMs(key, status, retryAfter)
        val message = if (status == 429) "服务限流 HTTP 429，${wait / 1000} 秒内不再请求 $key"
            else "服务暂时不可用 HTTP $status，$key"
        synchronized(gate) {
            cleanupLocked(now)
            val state = stateLocked(key)
            val candidateUntil = safeAdd(now, wait)
            if (candidateUntil > state.untilMs) {
                state.untilMs = candidateUntil
                state.status = status
                state.message = message
            }
            state.updatedAtMs = now
            state.epoch += 1
        }
        CodaLogger.event(LogModule.NETWORK, "http.throttled", LogLevel.WARN, value = status.toLong())
    }

    fun denied(uri: URI, status: Int): Exception {
        return denied(key(uri), status)
    }

    fun denied(origin: String, status: Int): Exception {
        val message = synchronized(gate) { states[origin]?.message }
            ?: if (status == 429) "服务限流 HTTP 429" else "服务暂时不可用 HTTP $status"
        return if (status == 429) LxServiceLimit(origin, status, message) else LxServiceUnavailable(origin, status, message)
    }

    fun remainingMs(origin: String): Long = synchronized(gate) {
        val state = states[origin] ?: return@synchronized 0L
        safeSubtract(state.untilMs, clockMs())
    }

    fun recover(uri: URI, ticket: Long) {
        val key = key(uri)
        synchronized(gate) {
            val state = states[key] ?: return
            if (state.epoch != ticket) return
            state.untilMs = 0L
            state.status = 0
            state.message = ""
            state.strikes = 0
            state.updatedAtMs = clockMs()
        }
    }

    fun clear() = synchronized(gate) {
        states.clear()
        clockMs = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - bootNs) }
        wallClockMs = { System.currentTimeMillis() }
    }

    private fun waitMs(key: String, status: Int, retryAfter: String?): Long {
        val header = if (status == 429) retryAfterMs(retryAfter) else null
        if (header != null) return header.coerceAtLeast(FLOOR_MS)
        val strike = synchronized(gate) {
            val state = stateLocked(key)
            state.strikes += 1
            state.strikes
        }
        val base = if (status == 429) 2_000L else 1_000L
        val cap = if (status == 429) 30_000L else 8_000L
        return (base shl (strike - 1).coerceAtMost(4)).coerceAtMost(cap)
    }

    private fun retryAfterMs(header: String?): Long? {
        val text = header?.trim().orEmpty()
        text.toLongOrNull()?.let { return safeMultiply(it, 1_000L) }
        return try {
            val date = java.text.SimpleDateFormat(RETRY_AFTER_DATE_FORMAT, Locale.US).apply { isLenient = false }.parse(text) ?: return null
            safeSubtract(date.time, wallClockMs())
        } catch (_: Exception) {
            null
        }
    }

    private fun stateLocked(key: String): State {
        states[key]?.let { return it }
        if (states.size >= MAX_ENTRIES) {
            val now = clockMs()
            val removable = states.entries.firstOrNull { (_, state) ->
                state.untilMs <= now && state.updatedAtMs > 0 && safeSubtract(now, state.updatedAtMs) >= ENTRY_TTL_MS
            }
            if (removable != null) states.remove(removable.key)
            // Active service holds are never evicted. A short-lived overflow is safer
            // than silently allowing a throttled origin through.
        }
        return State().also { states[key] = it }
    }

    private fun cleanupLocked(now: Long) {
        val iterator = states.entries.iterator()
        while (iterator.hasNext()) {
            val state = iterator.next().value
            if (state.untilMs <= now && state.updatedAtMs > 0 &&
                safeSubtract(now, state.updatedAtMs) >= ENTRY_TTL_MS) iterator.remove()
        }
    }

    private fun key(uri: URI): String {
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty().ifBlank { "unknown" }
        val port = if (uri.port in 1..65535) uri.port else when (scheme) { "http" -> 80; "https" -> 443; else -> -1 }
        return "$scheme://$host:$port"
    }

    private fun safeMultiply(value: Long, factor: Long): Long = if (value <= 0L) 0L else if (value > Long.MAX_VALUE / factor) Long.MAX_VALUE else value * factor
    private fun safeSubtract(left: Long, right: Long): Long = if (left <= right) 0L else left - right
    private fun safeAdd(left: Long, right: Long): Long = if (right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right
}

internal class LxRedirect(val uri: URI, val switchToGet: Boolean)

internal fun lxRedirect(code: Int, method: String, location: String?, current: URI, authorize: (URI) -> Unit): LxRedirect? {
    if (code !in 300..399) return null
    if (location.isNullOrEmpty()) throw IOException("音源重定向无效")
    val next = lxNetworkUrl(current.resolve(location).toString())
    authorize(next)
    val switchToGet = code == 303 && method != "HEAD" || code == 302 && method == "POST"
    return LxRedirect(next, switchToGet)
}
