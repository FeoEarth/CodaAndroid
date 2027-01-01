// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java9.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class PluginHost(
    private val context: Context,
    val access: PluginAccess,
    override val deviceId: String,
    private val onChange: (String) -> Unit,
    private val health: PluginHealth,
    pageScript: ((String) -> String)?,
    private val validating: Boolean = false,
    private val authenticating: Boolean = false,
) : CodaBridge {
    private val network = PluginNetwork(access, authenticating)
    private val interactions = PluginInteractions(context, access, pageScript)
    private val cancelled = AtomicBoolean()

    override fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        access.close()
        network.cancel()
        interactions.cancel()
    }

    // A login context executes one account operation at a time. Keep only evidence,
    // never a cookie, header, body, phone number or challenge.
    @Volatile var loginHttp: Int? = null
    @Volatile var loginCookieReturned: Boolean? = null

    override fun changed(source: String) = onChange(source)

    override fun callAsync(capability: String?, member: String?, method: String, args: JSONArray,
                           progress: (Long, Long) -> Unit): Any? {
        if (method == "ui.page" && (!authenticating || validating || capability != "auth@1" ||
                member !in setOf("createQr", "checkLogin", "cancelQr", "sendSmsCode", "smsLogin", "webLogin", "cancelLogin")))
            denyPlugin("只能在用户发起的登录流程中使用交互页面")
        if (method == "ui.webSession") {
            if (!authenticating || validating || capability != "auth@1" ||
                member !in setOf("webLogin", "sendSmsCode", "smsLogin", "createQr", "checkLogin"))
                denyPlugin("只能在用户发起的登录流程中打开网页")
            val timeout = if (member == "createQr" || member == "checkLogin") 285_000L
                else CodaCalls.authTimeoutMillis(member)
            return interactions.login(args.getJSONObject(0), timeout)
        }
        if (method != "net.fetch" && method != "net.upload") return call(method, args, progress)
        val operation = if (member == null) "启动或异步任务" else "$capability.$member"
        val trace = PluginRequestTrace(access.manifest.id, operation)
        try {
            val result = network.call(method, args, trace, progress)
            if (capability == "auth@1" && result is JSONObject && member?.let(::authStage)?.isLogin() == true) {
                loginHttp = result.optInt("status")
                if (member == "smsLogin") loginCookieReturned = loginCookieReturned == true ||
                    (result.optJSONArray("setCookies")?.length() ?: 0) > 0
            }
            health.record(trace.finish())
            return result
        } catch (e: Exception) {
            if (capability == "auth@1") loginHttp = trace.status
            health.record(trace.finish(e, cancelled.get()))
            throw e
        }
    }

    override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? {
        access.check()
        return when (method.substringBefore('.')) {
            "net", "cookies" -> network.call(method, args, progress)
            "storage", "secrets" -> access.stored(method, args)
            "files", "ui" -> if (validating) denyPlugin("验证账号时无法使用交互功能") else interactions.call(method, args)
            // Raw plugin logs may include credentials, signed requests and response bodies.
            "log" -> null
            else -> throw PluginFailure("unsupported", "未知插件调用")
        }.also { access.check() }
    }
}

internal class PluginSessions(
    private val context: Context,
    private val repository: PluginPersistence,
    private val packages: PluginPackages,
    private val activation: (PluginRecord, Throwable?) -> Unit,
    private val runtime: PluginEngine,
    private val onChange: (PluginRecord, String, JSONObject) -> Unit,
) {
    val signing = SigningRecommendations.load(context.resources)
    private val open = ConcurrentHashMap<String, Session>()
    private val observations = ConcurrentHashMap<String, PluginHealth>()
    private fun stamp(record: PluginRecord) = "${record.installation}/${record.revision}"
    fun health(record: PluginRecord) = observations.computeIfAbsent(stamp(record)) { PluginHealth(record.manifest) }
    fun retain(records: List<PluginRecord>) {
        val current = records.map(::stamp).toSet()
        observations.keys.forEach { if (it !in current) observations.remove(it) }
    }

    private val availability = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(2))
    private val loginLocks = Array(16) { Any() }
    private val startLock = Any()
    private val starting = ConcurrentHashMap<String, CompletableFuture<Session>>()

    // Callers may already occupy every Dispatchers.IO worker. Do not queue their
    // shared initialization behind them, or borrow a caller's interaction scope.
    private val activations = ThreadPoolExecutor(4, 4, 20, TimeUnit.SECONDS, ArrayBlockingQueue(16)) {
        task -> scriptThread(task, "coda-v1-start")
    }.apply { allowCoreThreadTimeOut(true) }

    inner class Session(
        val record: PluginRecord,
        val source: String,
        val login: Boolean,
        private val stillCurrent: () -> Boolean,
        val health: PluginHealth,
        private val validating: Boolean = false,
    ) {
        val key = pluginNonce()
        val access: PluginAccess
        val host: PluginHost
        val account = record.active(source).takeUnless { login }
        private val data: PluginData
        private val initialBinding: String?
        private var refreshAfter = 0L
        private val restoredCheckAfter: Long
        private val checking = AtomicBoolean()
        private val stopped = AtomicBoolean()
        private val cleanup = AtomicBoolean()

        fun claimCleanup(): Boolean = login && !stopped.get() && stillCurrent() &&
            runtime.running(key) && cleanup.compareAndSet(false, true)

        init {
            val credentials = if (account == null) emptyMap() else credentials(record, source, account)
            val namespace = JSONArray(listOf(source, account, when {
                login -> key
                account != null -> "script"
                else -> "guest"
            })).toString()
            data = if (login) PluginData(JSONObject()) { } else repository.state(record, namespace)
            // Never reuse a renewal after the original credentials rotate.
            initialBinding = if (account == null) null else binding(credentials)
            val renewal = data.read("renewal")
            val renewed = renewal.optJSONObject("credentials")?.takeIf {
                account != null && renewal.optString("binding") == initialBinding
            }?.pluginStringMap()
            // Automatic checks inherit the provider deadline only with this exact
            // login's renewed credentials. A clock rollback must not suppress checks.
            val remaining = if (renewed == null) 0L else renewal.optLong("nextCheckAt") - System.currentTimeMillis()
            restoredCheckAfter = if (remaining in 1..86_400_000L)
                android.os.SystemClock.elapsedRealtime() + remaining else 0L
            access = PluginAccess(record, source, account, renewed ?: credentials, data, signing, stillCurrent)
            host = PluginHost(context, access, record.installation, { changed ->
                if (changed == source && !login && stillCurrent()) refreshAvailability()
            }, health, if (login) { path -> packages.pageScript(record, path) } else null, validating, login)
        }

        private fun availabilitySnapshot(registration: JSONObject): JSONObject {
            if (login || registration.optJSONObject("")?.optBoolean("getAvailability") != true) return registration
            val response = try {
                invoke("", "getAvailability", JSONArray()) as? JSONObject
            } catch (e: PluginFailure) {
                if (e.code !in setOf("network", "timeout", "rate-limited", "signer-failed")) throw e
                // A transient check cannot permanently hide the source and its retry path.
                return JSONObject(registration.toString()).put("_availabilityUnknown", true)
            }
            val configured = response?.opt("configured") as? Boolean
                ?: throw PluginFailure("invalid-response", "插件未提供有效可用状态")
            return JSONObject(registration.toString()).put("_unavailable", !configured)
        }

        // changed() is synchronous inside a JS turn. Re-enter only from another
        // worker after returning to the caller. Bound duplicate notifications.
        private fun refreshAvailability() {
            if (!checking.compareAndSet(false, true)) return
            val initialSnapshot = runtime.registration(key, source)
            availability.launch {
                try {
                    access.check()
                    val current = runtime.registration(key, source) ?: return@launch
                    val snapshot = availabilitySnapshot(current)
                    access.check()
                    onChange(record, source, snapshot)
                } catch (_: Exception) {
                    // The member failure was recorded separately. Keep the last valid registration.
                } finally {
                    checking.set(false)
                    val latest = runtime.registration(key, source)
                    if (latest != null && stillCurrent() && latest.toString() != initialSnapshot?.toString()) refreshAvailability()
                }
            }
        }

        fun start(): JSONObject {
            access.check()
            val manifest = packages.verify(record.id, record.digest, record.signedBy)
            require(manifest.id == record.id && record.approved) { "插件内容已变更，请重新批准" }
            access.check()
            val registration = try {
                pluginSpan(manifest, PluginStage.Start) {
                    access.check()
                    try {
                        runtime.activate(key, manifest.toJson(), packages.directory(record.id, record.digest), host)
                    } finally {
                        // Revocation may have arrived just before activate registered its connection.
                        if (stopped.get() && runtime.running(key)) runtime.stop(key)
                    }
                }.also { actual ->
                    require(manifest.sources.all { actual.has(it.id) }) { "入口未完整注册插件平台" }
                }
            } catch (e: Exception) {
                if (!login && !e.pluginCancelled() && stillCurrent()) activation(record, e)
                throw e
            }
            if (!login && stillCurrent()) activation(record, null)
            if (account != null && registration.optJSONObject(source)?.optJSONObject("auth@1")
                    ?.optBoolean("restoreSession") == true) {
                invoke("auth@1", "restoreSession", JSONArray().put(JSONObject(sessionCredentials(access.credentials, account))))
                runtime.registration(key, source)?.let { registration.put(source, it) }
            }
            registration.put(source, availabilitySnapshot(registration.getJSONObject(source)))
            access.check()
            return registration
        }

        @Volatile private var waitingForSms = false

        fun invoke(capability: String, member: String, args: JSONArray): Any? {
            access.check()
            val sms = login && capability == "auth@1" && member == "smsLogin"
            if (login) {
                host.loginHttp = null
                host.loginCookieReturned = null
            }
            return CodaLogger.withTrace(CodaLogger.child()) {
                health.invoke(source, capability, member, { if (login) host.loginHttp else null },
                    guest = !login && account == null) {
                    if (login && capability == "auth@1" && member == "sendSmsCode") waitingForSms = false
                    if (sms && !waitingForSms) throw PluginFailure("login-session-expired", "登录会话已中断")
                    try {
                        val value = runtime.invoke(key, source, capability, member, args)
                        access.check()
                        if (login && capability == "auth@1") {
                            if (member == "sendSmsCode") waitingForSms = true
                            if (sms || member == "cancelLogin") waitingForSms = false
                        }
                        value
                    } catch (failure: PluginFailure) {
                        if (sms && host.loginCookieReturned == false && failure.code == "rejected")
                            throw PluginFailure(failure.code, failure.message.orEmpty(), failure.details, noResponseCookies = true)
                        throw failure
                    }
                }
            }
        }

        fun validationCredentials() = sessionCredentials(access.validationCredentials(), account)

        @Synchronized fun refresh(automatic: Boolean = false): JSONObject? {
            access.check()
            val now = android.os.SystemClock.elapsedRealtime()
            if (account == null || now < refreshAfter || (automatic && now < restoredCheckAfter)) return null
            // A transient failure must not delay an explicit status retry for an hour.
            refreshAfter = now + 30_000L
            val current = sessionCredentials(access.credentials, account)
            val result = invoke("auth@1", "refreshSession", JSONArray().put(JSONObject(current))) as? JSONObject
                ?: return null
            val delay = result.optLong("nextCheckSeconds", 3600L).coerceIn(60, 86400) * 1000
            val fields = result.optJSONObject("credentials")?.scriptCredentialFields()
            if (fields.isNullOrEmpty() || fields == access.credentials || fields == current) {
                refreshAfter = now + delay
                return null
            }
            if (!fields["userid"].isNullOrEmpty() && fields["userid"] != account && fields["userid"] != current["userid"])
                throw PluginFailure("invalid-profile", "续期返回的账号身份不符")
            val renewed = JSONObject(fields)
            if (binding(credentials(record, source, account)) != initialBinding)
                throw PluginFailure("cancelled", "账号登录信息已变更")
            access.check()
            data.edit("renewal") {
                it.put("binding", initialBinding).put("credentials", renewed)
                    .put("nextCheckAt", System.currentTimeMillis() + delay)
            }
            refreshAfter = now + delay
            return renewed
        }

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            pluginSpan(record.manifest, PluginStage.Stop) {
                try { runtime.stop(key) } finally { host.cancel() }
            }
        }
    }

    private fun binding(fields: Map<String, String>) = Hashing.sha256Hex(JSONObject(fields.toSortedMap()).toString())

    fun exportCredentials(record: PluginRecord, item: PluginLogin): Map<String, String> {
        val original = CookieSession.restore(JSONObject(item.credentials.value).pluginStringMap(), item.account)
        val namespace = JSONArray(listOf(item.source, item.account, "script")).toString()
        val data = repository.state(record, namespace)
        try {
            val renewal = data.read("renewal")
            val fields = renewal.optJSONObject("credentials")?.takeIf { renewal.optString("binding") == binding(original) }
                ?.pluginStringMap() ?: original
            // Only the two cookies cryptographically bound to this login can leave the session slot.
            if ("secrets" !in record.grants.permissions || "session" !in record.manifest.secrets) return fields
            val saved = data.read("secrets").opt("session") as? String ?: return fields
            return CookieSession.renewal(fields, item.account, saved)
        } finally { data.close() }
    }

    fun credentials(record: PluginRecord, source: String, account: String): Map<String, String> {
        if (!record.owns(source) || record.active(source) != account) denyPlugin("账号未启用")
        record.login(source, account)?.let {
            val fields = JSONObject(it.credentials.value).pluginStringMap()
            return CookieSession.restore(fields, account)
        }
        throw PluginFailure("auth-required", "请登录插件账号")
    }

    fun prepare(record: PluginRecord, current: () -> Boolean): Pair<Session, JSONObject> {
        val session = Session(record, record.modes.keys.first { record.owns(it) }, false, current, PluginHealth(record.manifest))
        try {
            return session to session.start()
        } catch (e: Throwable) {
            session.stop()
            throw e
        }
    }

    private fun slot(record: PluginRecord, source: String, login: Boolean) =
        "${record.installation}/${record.revision}/$source/$login"

    fun accept(session: Session) {
        observations[stamp(session.record)] = session.health
        open[slot(session.record, session.source, session.login)] = session
    }

    fun get(record: PluginRecord, source: String, login: Boolean, current: () -> Boolean): Session {
        if (!record.owns(source)) denyPlugin("平台已停用")
        val name = slot(record, source, login)
        val pending = synchronized(if (login) loginLocks[name.hashCode() and 15] else startLock) {
            if (!current() || Thread.currentThread().isInterrupted) throw PluginFailure("cancelled", "插件已更新")
            starting[name]?.let { return@synchronized it }
            val prior = open[name]
            if (prior != null && runtime.running(prior.key)) return prior
            // Login challenges belong to the caller and must die on cancellation.
            if (login) return start(name, record, source, true, current)
            val trace = CodaLogger.current()
            val future = try {
                CompletableFuture.supplyAsync({
                    CodaLogger.withTrace(trace) { start(name, record, source, false, current) }
                }, activations)
            } catch (_: RejectedExecutionException) {
                throw PluginFailure("busy", "插件启动请求过多")
            }
            starting[name] = future
            future.whenComplete { _, _ -> starting.remove(name, future) }
            future
        }
        // Interrupting a page request releases just that waiter. Peers still
        // need the same verified runtime, including restoration and availability.
        return try {
            pending.get().also { it.access.check() }
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private fun start(
        name: String, record: PluginRecord, source: String, login: Boolean, current: () -> Boolean,
    ): Session {
        if (!current()) throw PluginFailure("cancelled", "插件已更新")
        val session = Session(record, source, login, current, health(record))
        val prior = open.put(name, session)
        try {
            prior?.stop()
            val registration = if (prior == null) session.start()
                else pluginSpan(record.manifest, PluginStage.Recover) { session.start() }
            if (!login) onChange(record, source, registration.getJSONObject(source))
            return session
        } catch (e: Throwable) {
            open.remove(name, session)
            session.stop()
            throw e
        }
    }

    // Private validation workers also have to stop immediately when the grants change.
    fun <T> validateImport(record: PluginRecord, source: String, current: () -> Boolean, block: (Session) -> T): T {
        val session = Session(record, source, true, current, PluginHealth(record.manifest), validating = true)
        open[session.key] = session
        return try {
            session.access.check()
            block(session).also { session.access.check() }
        } finally {
            if (open.remove(session.key, session)) session.stop()
        }
    }

    // Poll, submit and cleanup belong to a live challenge. Never restart a dead
    // runtime just to send it a code or cancellation from an earlier context.
    fun pendingLogin(record: PluginRecord, source: String): Session =
        open[slot(record, source, true)]?.takeIf { runtime.running(it.key) }
            ?: throw PluginFailure("login-session-expired", "登录会话已中断")

    fun claimLoginCleanup(record: PluginRecord, source: String): Session? =
        open[slot(record, source, true)]?.takeIf { it.claimCleanup() }

    fun finishLogin(record: PluginRecord, source: String) {
        val name = slot(record, source, true)
        synchronized(loginLocks[name.hashCode() and 15]) { open.remove(name)?.stop() }
    }

    fun stop(id: String) {
        open.forEach { (slot, session) ->
            if (session.record.id == id && open.remove(slot, session)) session.stop()
        }
    }
}
