// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import com.whl.quickjs.wrapper.QuickJSException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.Base64
import java.util.Locale
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

internal class LxProgram(val text: String) {
    val fingerprint by lazy { Hashing.sha256Hex(text.toByteArray()) }
}

internal data class LxLoad(
    val capabilities: Map<String, List<String>>,
    val touchedHost: Boolean,
    val failure: String?,
)

internal data class LxUpdateNotice(val log: String, val url: String?)

/** Keeps a completion from being consumed until its submitted Future is registered. */
internal class LxHttpCompletionRegistry<C>(private val idOf: (C) -> String) {
    private val lock = Object()
    private val pending = linkedMapOf<String, Future<*>>()
    private val completions = java.util.ArrayDeque<C>()
    private var accepting = true

    fun submit(id: String, schedule: ((C) -> Unit) -> Future<*>): Future<*> = synchronized(lock) {
        val future = schedule(::complete)
        pending[id] = future
        future
    }

    private fun complete(completion: C) {
        synchronized(lock) {
            if (!accepting) return
            completions.addLast(completion)
            lock.notifyAll()
        }
    }

    fun take(): Pair<C, Future<*>>? = synchronized(lock) {
        val completion = completions.pollFirst() ?: return null
        val future = pending.remove(idOf(completion)) ?: return null
        completion to future
    }

    fun isEmpty(): Boolean = synchronized(lock) { pending.isEmpty() }

    fun await(timeoutMs: Long, shouldWait: () -> Boolean) {
        synchronized(lock) {
            if (completions.isEmpty() && shouldWait()) lock.wait(timeoutMs)
        }
    }

    fun wake() = synchronized(lock) { lock.notifyAll() }

    fun finish(): List<Future<*>> = synchronized(lock) {
        accepting = false
        completions.clear()
        pending.values.toList().also { pending.clear() }
    }
}

/** Main-process side of one authorized LX source. A fair, interruptible lock
 * serializes calls without keeping a player-process thread per imported script. */
internal class LxScriptHost(
    pool: LxRuntimePool,
    private val authorize: (URI) -> Unit = {},
    private val beginCall: (URI, okhttp3.Call) -> Unit = { _, _ -> },
    private val endCall: (okhttp3.Call) -> Unit = {},
    private val label: String = "",
    private val initBudgetMs: Long = LxBudget.INIT_MS,
    private val callBudgetMs: Long = LxBudget.CALL_MS,
    private val httpClient: okhttp3.OkHttpClient = lxScriptClient,
    private val reviewRead: ((RuntimeOperation, Request) -> AutoCloseable?)? = null,
    private val onBroken: (LxScriptHost) -> Unit = {},
) : AutoCloseable {
    private var reload: (() -> LxProgram)? = null
    var fingerprint: String = ""
        private set
    @Volatile var broken = false
        private set
    @Volatile var updateNotice: LxUpdateNotice? = null
        private set

    private val serial = ReentrantLock(true)
    @Volatile var disconnected = false
        private set
    private val session = pool.Session {
        disconnected = true
        stop()
    }
    // Keep the Binder proxy only for the duration of a lease. An evicted
    // session retains its script identity but cannot pin the old process.
    private var link: LxLink? = null
    private var bootedOn = WeakReference<LxLink>(null)
    private var metadata = "{}"
    @Volatile private var waiting: LxHttpCompletionRegistry<HttpCompletion>? = null
    private val callsByRequest = mutableMapOf<String, MutableSet<okhttp3.Call>>()
    private val httpTaskLock = Any()
    private val httpTasksByRequest = mutableMapOf<String, Future<*>>()

    @Volatile private var closed = false
    private var authorizationScope = ""
    private var loaded: LxLoad? = null
    private var initialized: JSONObject? = null
    private var reply: JSONObject? = null
    private class RequestControl(val deadline: Long, val id: String = UUID.randomUUID().toString()) {
        @Volatile var cancelled = false
    }
    @Volatile private var activeRequest: RequestControl? = null
    private var touched = false
    @Volatile private var approval: CustomSourceApprovalRequired? = null
    private var totalOperations = 0
    private var deadline = Long.MAX_VALUE
    private val timers = PriorityQueue<Timer>(11, compareBy(Timer::at))
    private val requests = ArrayDeque<Pair<String, JSONObject>>()
    private val cancelled = mutableSetOf<String>()

    private data class Timer(val id: Int, val at: Long)
    private data class HttpCompletion(val id: String, val key: String, val response: JSONObject?, val error: Throwable?)

    val awaitingApproval: Boolean get() = approval != null

    fun load(
        source: String,
        info: JSONObject,
        deadlineNs: Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(initBudgetMs),
        requestPriority: LxRequestPriorityState = LxRequestPriorityState(LxRequestPriority.Initialize),
    ): LxLoad {
        val program = LxProgram(source)
        return load(program, info, deadlineNs, requestPriority) { program }
    }

    fun load(
        program: LxProgram,
        info: JSONObject,
        deadlineNs: Long,
        requestPriority: LxRequestPriorityState,
        readAgain: () -> LxProgram,
    ): LxLoad {
        return invoke(deadlineNs) { control, current ->
            check(fingerprint.isEmpty() || fingerprint == program.fingerprint) { "A session cannot change source" }
            loaded?.takeIf { bootedOn.get() === current }?.let { return@invoke it }
            fingerprint = program.fingerprint
            reload = readAgain
            // rawScript is installed from the same bytes used for JS_Eval in the worker.
            metadata = JSONObject().apply {
                info.keys().forEach { if (it != "rawScript") put(it, info.get(it)) }
            }.toString()
            initialize(program, current, requestPriority, control)
        }
    }

    private fun initialize(program: LxProgram, current: LxLink, priority: LxRequestPriorityState, control: RequestControl): LxLoad {
        reset()
        bootedOn = WeakReference(current)
        try {
            turn("load", program.text.toByteArray(), metadata)
        } catch (error: QuickJSException) {
            return scriptProblem(error, "脚本错误")
        }
        pump(priority, control) { initialized != null }
        if (!touched) throw NotAnLxScript()
        val capabilities = initialized?.let(::capabilitiesOf).orEmpty()
        if (capabilities.isEmpty()) approval?.let { throw it }
        if (initialized == null) return finishLoad(emptyMap(), "脚本未在限定时间内完成初始化")
        val failure = if (capabilities.isEmpty()) "脚本没有声明可用的平台" else null
        LxTrace.record(label, "init", if (failure == null) "ok" else "fail")
        return finishLoad(capabilities, failure)
    }

    fun musicUrl(
        platform: String,
        quality: String,
        musicInfo: JSONObject,
        requestPriority: LxRequestPriority = LxRequestPriority.Playback,
    ): String = musicUrl(platform, quality, musicInfo, LxRequestPriorityState(requestPriority))

    fun musicUrl(
        platform: String,
        quality: String,
        musicInfo: JSONObject,
        requestPriority: LxRequestPriorityState,
    ): String =
        invoke(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(callBudgetMs)) { control, current ->
            if (loaded == null || broken) throw IOException("音源脚本未加载")
            if (bootedOn.get() !== current) {
                val program = reload?.invoke() ?: throw LxDisconnected()
                if (program.fingerprint != fingerprint) throw LxDisconnected()
                initialize(program, current, requestPriority, control).failure?.let {
                    stop()
                    throw LxScriptException(it)
                }
            }
            reply = null
            approval = null
            totalOperations = 0
            val id = control.id
            val key = CustomSourceScript.scriptKey(platform, loaded?.capabilities.orEmpty().keys)
                ?: throw LxScriptException("脚本未声明该平台")
            val call = JSONObject().put("id", id).put("source", key).put("action", "musicUrl")
                .put("info", JSONObject().put("type", quality).put("musicInfo", musicInfo))
            try {
                dispatch("call", call.toString())
                pump(requestPriority, control) { reply != null }
            } catch (error: QuickJSException) {
                throw scriptException(error)
            }
            val result = reply ?: throw LxRequestTimeout()
            if (!result.optBoolean("ok")) {
                approval?.let { throw it }
                if (result.optBoolean("unavailable")) throw TrackUnavailable("所选音质没有可用音频")
                val reason = redactSecrets(result.optString("error").take(LxTrace.DETAIL_LIMIT)).ifBlank { "音源没有返回有效地址" }
                val failure = LxScriptException(reason)
                LxTrace.failure(label, "music-url", failure)
                throw failure
            }
            val url = result.getString("url")
            if (url.length > 4096) throw LxScriptException("音源没有返回有效地址")
            LxTrace.record(label, "music-url", "ok")
            url
        }

    override fun close() = stop()

    private val stopping = java.util.concurrent.atomic.AtomicBoolean()

    private fun stop() {
        if (!stopping.compareAndSet(false, true)) return
        closed = true
        broken = true
        waiting?.wake()
        try {
            session.close()
        } finally {
            try { cancelCalls() } finally { onBroken(this) }
        }
    }

    private fun cancelCalls() {
        val scheduled = synchronized(httpTaskLock) {
            httpTasksByRequest.values.toList().also { httpTasksByRequest.clear() }
        }
        scheduled.forEach { LxRequestScheduler.cancel(it) }
        val pending = synchronized(callsByRequest) {
            callsByRequest.values.flatten().also { callsByRequest.clear() }
        }
        pending.forEach { runCatching { it.cancel() } }
    }

    private fun cancelCallsForRequest(id: String) {
        val pending = synchronized(callsByRequest) { callsByRequest.remove(id).orEmpty().toList() }
        pending.forEach { runCatching { it.cancel() } }
    }

    private fun finishLoad(capabilities: Map<String, List<String>>, failure: String?): LxLoad =
        LxLoad(capabilities, touched, failure).also { loaded = it }

    private fun reset() {
        initialized = null
        reply = null
        touched = false
        approval = null
        loaded = null
        totalOperations = 0
        requests.clear()
        cancelled.clear()
        timers.clear()
        authorizationScope = UUID.randomUUID().toString()
        updateNotice = null
    }

    private fun <T> invoke(deadlineNs: Long, block: (RequestControl, LxLink) -> T): T {
        if (closed) throw LxStaleSession()
        // Cancellation while queued must never interrupt the current lease.
        try {
            if (!serial.tryLock(deadlineNs - System.nanoTime(), TimeUnit.NANOSECONDS)) throw LxRequestTimeout()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw LxQueryCancelled()
        }
        try {
            if (closed) throw LxStaleSession()
            deadline = deadlineNs
            val control = RequestControl(deadlineNs)
            activeRequest = control
            val detach = LxRequestCancellation.track {
                if (activeRequest === control) {
                    control.cancelled = true
                    stop()
                }
            }
            try {
                return session.useLink(deadlineNs) { current ->
                    link = current
                    val trace = CodaLogger.child()
                    if (trace == null) block(control, current)
                    else CodaLogger.withTrace(trace) { block(control, current) }
                }
            } finally {
                detach()
            }
        } catch (_: InterruptedException) {
            stop()
            Thread.currentThread().interrupt()
            throw LxQueryCancelled()
        } catch (error: Exception) {
            if (error is LxDisconnected || error is LxRequestTimeout || error is LxEngineFault ||
                error is LxQueryCancelled || broken) stop()
            if (activeRequest?.cancelled == true) throw LxQueryCancelled()
            throw error
        } catch (error: Throwable) {
            stop()
            throw LxEngineFault(error)
        } finally {
            activeRequest = null
            link = null
            initialized = null
            reply = null
            requests.clear()
            cancelled.clear()
            serial.unlock()
        }
    }

    private fun turn(kind: String, bytes: ByteArray, info: String = "") {
        checkTime()
        val current = link ?: throw LxDisconnected()
        val result = tracedTurn(current, kind, info, bytes, deadline)
        checkTime()
        LxEvents.read(result) { event, payload ->
            when (event) {
                "touch" -> touched = true
                "timer" -> {
                    if (++totalOperations > 256 || timers.size >= 256) throw LxRequestTimeout()
                    val id = payload.substringBefore(',').toIntOrNull() ?: throw LxDisconnected()
                    val at = payload.substringAfter(',').toLongOrNull() ?: throw LxDisconnected()
                    timers.add(Timer(id, at.coerceAtMost(System.nanoTime() + TimeUnit.SECONDS.toNanos(12))))
                }
                else -> accept(event, payload)
            }
        }
    }

    private fun accept(kind: String, payload: String) {
        val data = LxEvents.json(payload)
        when (kind) {
            "inited" -> initialized = data.optJSONObject("sources") ?: JSONObject()
            "reply" -> if (data.optString("id") == activeRequest?.id) reply = data
            "request" -> {
                if (++totalOperations > 64 || data.optString("id").toLongOrNull() == null) throw LxRequestTimeout()
                requests.addLast(LxScriptHttp.requestKey(data, authorizationScope) to data)
            }
            "cancel" -> {
                val id = data.optString("id")
                if (cancelled.size < 64) cancelled.add(id)
                val future = synchronized(httpTaskLock) { httpTasksByRequest.remove(id) }
                future?.let { LxRequestScheduler.cancel(it) }
            }
            "updateAlert" -> updateNotice = LxUpdateNotice(
                data.optString("log").take(1024),
                data.optString("updateUrl").takeIf { it.startsWith("https://") }?.take(1024),
            )
        }
    }

    private fun dispatch(kind: String, payload: String) {
        try {
            turn(kind, payload.toByteArray())
        } catch (error: QuickJSException) {
            when {
                isRuntimeLimit(error) -> throw limitFailure(error)
                error.message.orEmpty().contains("UnhandledPromiseRejectionException") -> {
                    LxLog.failure("rejection", label, error)
                    if (activeRequest != null && reply == null) {
                        reply = JSONObject().put("id", activeRequest!!.id).put("ok", false)
                            .put("error", redactSecrets(error.message.orEmpty().take(512).substringBefore('\n')))
                    }
                }
                else -> throw error
            }
        }
    }

    private fun pump(priority: LxRequestPriorityState, control: RequestControl, done: () -> Boolean) {
        val pending = LxHttpCompletionRegistry<HttpCompletion> { it.id }
        val action = RuntimeAccess.operation.get()
        waiting = pending
        val deferredStarts = mutableListOf<Future<*>>()
        // Limit distinct pending bodies, including completed responses still
        // waiting for JS. Identical requests share the same scheduler result.
        val outstanding = mutableMapOf<String, Int>()
        try {
            while (true) {
                checkTime()
                if (done()) {
                    requests.clear()
                    return
                }
                val next = requests.firstOrNull()
                if (next != null && (outstanding.size < LxRequestScheduler.MAX_CONCURRENT || next.first in outstanding)) {
                    val (key, task) = requests.removeFirst()
                    val id = task.optString("id")
                    if (closed) throw LxQueryCancelled()
                    if (id !in cancelled) {
                        outstanding[key] = (outstanding[key] ?: 0) + 1
                        val future = pending.submit(id) { enqueueCompletion ->
                            LxRequestScheduler.submitCoalescedDeferred(
                                key = key,
                                priority = priority,
                                deadlineNs = control.deadline,
                                onNoSubscribers = { cancelCallsForRequest(id) },
                                block = {
                                    if (closed || activeRequest !== control) throw LxQueryCancelled()
                                    val lease = if (action == null || reviewRead == null) null
                                        else LxScriptHttp.readRequest(task)?.let { reviewRead.invoke(action, it) }
                                    lease.use {
                                        if (closed || activeRequest !== control) throw LxQueryCancelled()
                                        http(task, id, control)
                                    }
                                },
                                onComplete = { result ->
                                    // Shallow copy the envelope. The coalesced response body is immutable.
                                    val response = result.getOrNull()?.let {
                                        JSONObject().put("id", id).put("error", it.opt("error")).put("response", it.opt("response"))
                                    }
                                    val failure = result.exceptionOrNull()
                                    val completion = when {
                                        response != null -> HttpCompletion(id, key, response, null)
                                        failure != null && LxPriorityRequestScheduler.isTransientNetworkFailure(failure) -> {
                                            LxLog.failure("request", label, failure)
                                            HttpCompletion(id, key, JSONObject().put("id", id).put("error", "音源网络请求失败"), null)
                                        }
                                        else -> HttpCompletion(id, key, null, failure ?: IOException("音源网络请求失败"))
                                    }
                                    enqueueCompletion(completion)
                                },
                            )
                        }
                        val cancelNow = synchronized(httpTaskLock) {
                            if (closed) true
                            else {
                                httpTasksByRequest[id] = future
                                false
                            }
                        }
                        if (cancelNow) LxRequestScheduler.cancel(future)
                        deferredStarts += future
                    }
                    continue
                }
                if (deferredStarts.isNotEmpty()) {
                    deferredStarts.forEach(LxRequestScheduler::startCoalesced)
                    deferredStarts.clear()
                    continue
                }
                val completed = pending.take()
                if (completed != null) {
                    val (completion, future) = completed
                    val remaining = outstanding.getValue(completion.key) - 1
                    if (remaining == 0) outstanding.remove(completion.key) else outstanding[completion.key] = remaining
                    synchronized(httpTaskLock) {
                        if (httpTasksByRequest[completion.id] === future) httpTasksByRequest.remove(completion.id)
                    }
                    if (closed) throw LxQueryCancelled()
                    if (completion.id in cancelled) continue
                    completion.error?.let { throw it }
                    dispatch("response", (completion.response ?: throw IOException("音源网络请求失败")).toString())
                    continue
                }
                val timer = timers.peek()
                if (timer != null && timer.at <= System.nanoTime()) {
                    timers.remove()
                    if (closed) throw LxQueryCancelled()
                    dispatch("timer", timer.id.toString())
                    continue
                }
                if (timer == null && pending.isEmpty()) return
                val wakeAt = minOf(timer?.at ?: deadline, deadline)
                val waitMs = TimeUnit.NANOSECONDS.toMillis(wakeAt - System.nanoTime()).coerceAtLeast(1)
                pending.await(waitMs) { !closed }
            }
        } finally {
            waiting = null
            pending.finish().forEach { LxRequestScheduler.cancel(it) }
            cancelCalls()
            requests.clear()
            cancelled.clear()
        }
    }

    private fun checkTime() {
        if (closed) throw LxDisconnected()
        if (Thread.interrupted()) throw InterruptedException()
        if (System.nanoTime() >= deadline) throw LxRequestTimeout()
    }

    private fun scriptProblem(error: QuickJSException, fallback: String): LxLoad {
        if (isRuntimeLimit(error)) throw limitFailure(error)
        val message = redactSecrets(error.message.orEmpty()).take(LxTrace.DETAIL_LIMIT)
        val kind = if (message.contains("SyntaxError")) "脚本编译失败" else fallback
        val reason = "$kind：$message".ifBlank { kind }
        LxTrace.failure(label, "init", error)
        return finishLoad(emptyMap(), reason)
    }

    private fun scriptException(error: QuickJSException): Exception {
        if (isRuntimeLimit(error)) return limitFailure(error)
        val reason = redactSecrets(error.message.orEmpty()).take(LxTrace.DETAIL_LIMIT).ifBlank { "脚本错误" }
        LxTrace.failure(label, "script", error)
        return LxScriptException(reason)
    }

    private fun isRuntimeLimit(error: QuickJSException): Boolean {
        val message = error.message.orEmpty()
        return message.contains("interrupted") || message.contains("microtask budget") ||
            message.contains("out of memory") || message.contains("stack overflow")
    }

    private fun limitFailure(error: QuickJSException): Exception {
        broken = true
        val message = error.message.orEmpty()
        return when {
            message.contains("out of memory") -> LxEngineFault(error)
            message.contains("stack overflow") -> LxEngineFault(error)
            else -> LxRequestTimeout()
        }
    }

    private fun http(input: JSONObject, id: String, control: RequestControl): JSONObject {
        val response = LxScriptHttp.exchange(
            input,
            id,
            authorize,
            beginCall,
            endCall,
            { call, add -> synchronized(callsByRequest) {
                if (add && (closed || activeRequest !== control)) throw LxQueryCancelled()
                val bucket = callsByRequest.getOrPut(id) { linkedSetOf() }
                if (add) bucket.add(call) else { bucket.remove(call); if (bucket.isEmpty()) callsByRequest.remove(id) }
            } },
            { control.deadline },
            label,
            { error -> if (activeRequest === control) approval = error },
            httpClient,
        )
        if (CodaLogger.enabled(LogLevel.ERROR)) {
            val status = response.optJSONObject("response")?.optInt("statusCode") ?: 0
            val failed = status !in 200..299 || response.optString("error").isNotBlank()
            CodaLogger.event(LogModule.SOURCE, "script.http",
                if (failed) LogLevel.WARN else LogLevel.DEBUG, value = status.toLong())
        }
        return response
    }

    companion object {
        private fun capabilitiesOf(sources: JSONObject): Map<String, List<String>> {
            val result = linkedMapOf<String, List<String>>()
            sources.keys().forEach { key ->
                if (!validCatalogId(key)) return@forEach
                val value = sources.optJSONObject(key) ?: return@forEach
                val actions = value.optJSONArray("actions") ?: JSONArray()
                val names = (0 until actions.length()).map { actions.optString(it) }
                if ("musicUrl" !in names) return@forEach
                val qualities = value.optJSONArray("qualitys") ?: JSONArray()
                // Coda 0.1.7 basicTokens apply only to a declared musicUrl action.
                result[key] = if (qualities.length() == 0) CustomSourceScript.basicTokens else
                    (0 until qualities.length()).mapNotNull { (qualities.opt(it) as? String)?.trim()
                        ?.takeIf { token -> token.length in 1..128 } }.distinct().ifEmpty { return@forEach }
            }
            return result
        }
    }
}

// External intents and cleartext requests never accept a virtual address.
internal val lxPublicDns: Dns = PluginRouting.publicDns

internal val lxScriptClient: OkHttpClient = SharedHttp.base.newBuilder()
    // Only the source-bound transport may handle HTTP, including on JVM hosts.
    .eventListenerFactory(HttpDiagnostics)
    .connectionSpecs(listOf(okhttp3.ConnectionSpec.MODERN_TLS))
    .followRedirects(false).followSslRedirects(false)
    .callTimeout(8, TimeUnit.SECONDS).build()

internal val lxMediaClient: OkHttpClient = lxScriptClient.newBuilder().callTimeout(0, TimeUnit.SECONDS)
    .readTimeout(12, TimeUnit.SECONDS)
    .addInterceptor { chain ->
        val request = chain.request()
        chain.proceed(if (request.header("User-Agent") == null) {
            request.newBuilder().header("User-Agent", "Coda Android").build()
        } else request)
    }.build()

internal data class PlaybackDataSourceContext(
    val resourceId: String,
    val requestScope: SourceRequestScope? = null,
)

internal const val PLAYBACK_DATA_SOURCE_CONTEXT_HEADER = "X-Coda-Playback-Context"
internal const val PLAYBACK_MAX_REDIRECTS = 4

internal fun encodePlaybackDataSourceContext(context: PlaybackDataSourceContext): String {
    val scope = context.requestScope
    val json = JSONObject().put("resource", context.resourceId)
    if (scope != null) {
        val request = scope.requestContext
        json.put("scope", JSONObject()
            .put("kind", scope.kind.name)
            .put("track", scope.trackId)
            .put("source", scope.sourceId)
            .put("provider", scope.customProvider?.name)
            .put("quality", scope.requestedQuality?.wire)
            .put("token", scope.requestedToken)
            .put("discovery", scope.resourceDiscovery)
            .put("identity", scope.resourceIdentity)
            .put("request", request?.let { context -> JSONObject()
                .put("resource", context.resourceId)
                .put("slot", context.queueSlotId)
                .put("id", context.requestId)
            }))
    }
    return Base64.getUrlEncoder().withoutPadding().encodeToString(json.toString().toByteArray(Charsets.UTF_8))
}

internal fun decodePlaybackDataSourceContext(value: String?): PlaybackDataSourceContext? {
    return try {
        val encoded = value ?: return null
        val json = JSONObject(String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8))
        val resourceId = json.optString("resource").takeIf(String::isNotBlank) ?: return null
        val scopeJson = json.optJSONObject("scope")
        val scope = scopeJson?.let { row ->
            val kind = SourceResumeKind.entries.firstOrNull { it.name == row.optString("kind") } ?: return null
            val requestJson = row.optJSONObject("request")
            SourceRequestScope(
                kind = kind,
                trackId = row.optString("track").takeIf(String::isNotBlank),
                sourceId = row.optString("source").takeIf(String::isNotBlank),
                customProvider = MusicProvider.decode(row.string("provider")),
                requestedQuality = AudioQuality.parse(row.optString("quality")),
                requestedToken = row.optString("token").takeIf(String::isNotBlank),
                resourceDiscovery = row.optBoolean("discovery"),
                resourceIdentity = row.optString("identity").takeIf(String::isNotBlank),
                requestContext = requestJson?.let { request ->
                    PlaybackRequestContext(
                        request.optString("resource"),
                        request.optString("slot").takeIf(String::isNotBlank),
                        request.optString("id"),
                    )
                },
            )
        }
        PlaybackDataSourceContext(resourceId, scope)
    } catch (_: Exception) {
        null
    }
}

/**
 * Executes media redirects manually because the base client deliberately disables automatic redirects.
 * Each hop is revalidated as a public address and, for custom sources, reauthorized before it is requested.
 * The private request-context header is removed before the first network request and is never forwarded.
 */
internal fun followSafePlaybackRedirects(
    initial: Request,
    context: PlaybackDataSourceContext?,
    execute: (Request) -> okhttp3.Response,
    authorize: (PlaybackDataSourceContext, URI) -> Unit,
    reportHop: (PlaybackDataSourceContext?, URI, Int, String?) -> Unit = { _, _, _, _ -> },
    validateUrl: (String) -> URI = ::lxNetworkUrl,
    resolvePublicHost: (String) -> List<InetAddress> = { lxPublicDns.lookup(it) },
    maxRedirects: Int = PLAYBACK_MAX_REDIRECTS,
    isCancelled: () -> Boolean = { false },
    tlsTransport: OkHttpClient? = null,
): okhttp3.Response {
    require(maxRedirects in 0..PLAYBACK_MAX_REDIRECTS)
    var request = initial.newBuilder().removeHeader(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER).build()
    val custom = !context?.requestScope?.sourceId.isNullOrBlank()
    var currentUri: URI? = null
    var redirects = 0
    while (true) {
        if (isCancelled()) throw java.io.InterruptedIOException("播放请求已取消")
        val uri = currentUri ?: validateUrl(request.url.toString())
        if (uri.userInfo != null || (uri.scheme != "https" && !(custom && uri.scheme == "http"))) {
            throw IOException("播放音源只允许公网 HTTPS 地址")
        }
        if (uri.scheme == "http" && (!NetworkSettings.current.audio || NetworkSettings.current.http == HttpPolicy.Strict)) {
            NetworkEvents.record(NetworkIssue.Http, NetworkStage.Media)
            throw SourceHttpBlocked(lxOrigin(uri))
        }
        context?.let { authorize(it, uri) }
        // The guarded HTTPS socket resolves and pins every target itself. A
        // second public-only preflight would reject VPN mappings before then.
        val routedTls = tlsTransport != null && tlsTransport.socketFactory === PluginRouting.sockets &&
            tlsTransport.dns === PluginRouting.dns
        if (!routedTls) {
            val addresses = resolvePublicHost(uri.host)
            if (addresses.isEmpty() || addresses.any(::lxLocalAddress)) {
                throw UnknownHostException("音源域名没有可用的公网地址")
            }
        }
        if (isCancelled()) throw java.io.InterruptedIOException("播放请求已取消")

        val response = execute(request)
        reportHop(context, uri, response.code, request.header("Range"))
        if (response.code !in REDIRECT_STATUS_CODES) return response
        val location = response.header("Location")?.takeIf(String::isNotBlank)
            ?: run { response.close(); throw IOException("音源重定向缺少目标地址") }
        if (redirects >= maxRedirects) {
            response.close()
            throw IOException("音源重定向次数过多（最多 $maxRedirects 次）")
        }
        val nextUri = try {
            validateUrl(uri.resolve(location).toString())
        } catch (error: IllegalArgumentException) {
            throw IOException("音源重定向地址无效", error)
        } finally {
            response.close()
        }

        val sameOrigin = uri.scheme.equals(nextUri.scheme, ignoreCase = true) &&
            uri.host.equals(nextUri.host, ignoreCase = true) && effectivePort(uri) == effectivePort(nextUri)
        val builder = request.newBuilder().url(nextUri.toASCIIString()).afterSecureMedia(uri.scheme == "https")
        if (!sameOrigin) {
            if (request.body != null && response.code !in 301..303) throw IOException("禁止跨域转发播放正文")
            val safeHeaders = setOf("range", "if-range", "user-agent", "accept", "accept-encoding")
            request.headers.names().filterNot { it.lowercase(Locale.ROOT) in safeHeaders }
                .forEach(builder::removeHeader)
        }
        if (response.code == 303 && request.method != "HEAD" || response.code in 301..302 && request.method !in setOf("GET", "HEAD")) {
            builder.method("GET", null)
        }
        request = builder.build()
        currentUri = nextUri
        redirects += 1
    }
}

internal fun playbackMediaHttpClient(
    authorize: (PlaybackDataSourceContext, URI) -> Unit,
    reportHop: (PlaybackDataSourceContext?, URI, Int, String?) -> Unit = { _, _, _, _ -> },
    validateUrl: (String) -> URI = ::lxNetworkUrl,
    resolvePublicHost: ((String) -> List<InetAddress>)? = null,
    baseClient: OkHttpClient = lxMediaClient,
    sources: LxSource? = null,
    fixedContext: PlaybackDataSourceContext? = null,
): OkHttpClient = baseClient.newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    .addInterceptor { chain ->
        val request = chain.request()
        val encoded = request.header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER)
        val context = fixedContext ?: encoded?.let {
            decodePlaybackDataSourceContext(it) ?: throw IOException("无效的播放请求身份")
        }
        followSafePlaybackRedirects(
            initial = request,
            context = context,
            execute = { next ->
                val sourceId = context?.requestScope?.sourceId
                when {
                    sourceId != null && sources != null -> sources.http.mediaHop(sourceId, chain, next)
                    next.url.isHttps -> chain.proceed(next)
                    else -> throw SourceHttpBlocked(next.url.originKey())
                }
            },
            authorize = authorize,
            reportHop = reportHop,
            validateUrl = validateUrl,
            resolvePublicHost = resolvePublicHost ?: lxPublicDns::lookup,
            tlsTransport = baseClient.takeIf { resolvePublicHost == null },
            isCancelled = { chain.call().isCanceled() },
        )
    }
    .build()

private fun effectivePort(uri: URI): Int = if (uri.port >= 0) uri.port else if (uri.scheme == "https") 443 else 80

private val REDIRECT_STATUS_CODES = setOf(300, 301, 302, 303, 307, 308)

// Script installation and updates always require TLS, even for an authorized source.
internal fun lxHttpsUrl(value: String): URI = lxNetworkUrl(value).also {
    if (it.scheme != "https" || SourceAddresses.localName(it.host)) throw IOException("音源脚本只支持公网 HTTPS 地址")
}

internal fun lxNetworkUrl(value: String): URI {
    val url = parseNetworkAddress(value.trim()) ?: throw IOException("音源网络地址无效")
    return url.toUri()
}

internal fun lxOrigin(uri: URI): String = uri.toASCIIString().toHttpUrlOrNull()?.originKey()
    ?: throw IOException("音源地址无效")

internal fun lxReadLimited(input: InputStream, max: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) return output.toByteArray()
        if (output.size() + count > max) throw IOException("音源数据超过大小限制")
        output.write(buffer, 0, count)
    }
}

internal fun lxDownload(uri: URI): ByteArray {
    var current = lxHttpsUrl(uri.toASCIIString())
    repeat(5) {
        lxScriptClient.newCall(Request.Builder().url(current.toASCIIString())
            .header("User-Agent", "Mozilla/5.0").build()).execute().use { response ->
            if (response.code in 300..399) {
                val location = response.header("Location") ?: throw IOException("音源下载失败（HTTP ${response.code}）")
                current = lxHttpsUrl(current.resolve(location).toString())
                return@use
            }
            if (!response.isSuccessful) throw IOException("音源下载失败（HTTP ${response.code}）")
            val stream = response.body?.byteStream() ?: throw IOException("音源为空")
            return lxReadLimited(stream, CustomSourceScript.MAX_BYTES)
        }
    }
    throw IOException("音源重定向次数过多")
}

internal fun lxLocalAddress(address: InetAddress): Boolean = !SourceAddresses.publicAddress(address)
