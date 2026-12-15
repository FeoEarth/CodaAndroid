// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** No URLs, caller-supplied error text, header values, account identifiers or payloads. */
internal data class PluginNetworkEvent(
    val plugin: String, val operation: String, val stage: String, val host: String?,
    val status: Int?, val exception: String?, val elapsedMs: Long, val reason: String?, val route: String?, val serviceId: String? = null,
    val diagnosis: TransportDiagnosis? = null, val replay: TransportFault? = null,
    val dnsRetry: DnsStep? = null, val serviceError: String? = null, val serviceTokenPresent: Boolean? = null,
) {
    val outcome get() = when {
        CodaHostJob.Stop.entries.any { reason == it.label } || exception == "CancellationException" ||
            exception == "InterruptedException" || reason == "会话停止或授权变更" || reason == "调用方取消" -> PluginOutcome.Cancelled
        serviceError != null || exception != null || (status ?: 0) >= 400 -> PluginOutcome.Failed
        (replay != null || dnsRetry != null) && status in 200..399 -> PluginOutcome.Recovered
        else -> PluginOutcome.OK
    }
    fun summary() = listOfNotNull(plugin, operation, host, route, stage, status?.let { "HTTP $it" },
        exception, diagnosis?.cause?.name, diagnosis?.fault?.name, replay?.retrySummary(outcome, status),
        serviceTokenPresent?.serviceTokenSummary(),
        dnsRetry?.let { "DNS 重试 $it" }, reason, "${elapsedMs}ms").joinToString(" · ")
}

internal fun Boolean.serviceTokenSummary() = if (this) "服务令牌已配置" else "服务令牌未配置"

internal fun TransportFault.retrySummary(outcome: PluginOutcome, status: Int?): String {
    val first = if (this == TransportFault.HandshakeClosed) "初次握手关闭" else "首次传输 $name"
    val result = when {
        outcome == PluginOutcome.Cancelled -> "重试取消"
        status in 400..599 -> "重试收到错误响应"
        status in 200..399 && (outcome == PluginOutcome.OK || outcome == PluginOutcome.Recovered) -> "重试恢复"
        else -> "重试未完成"
    }
    return "$first，$result"
}

internal class PluginRequestTrace(
    private val plugin: String, private val operation: String,
) : EventListener() {
    private val started = System.nanoTime()
    private var host: String? = null
    var stage = "授权"
    var status: Int? = null
    var serviceId: String? = null
    var serviceTokenPresent: Boolean? = null
    private var exception: String? = null
    private var reason: String? = null
    private var route: String? = null
    private var fresh = false
    var routeRevision: Long? = null
        private set
    var reusedHttp11 = false
        private set
    private var isolated = false

    fun isolatedReplay() { isolated = true }
    fun handshakeBackoff() { route = route?.let { "$it 协商退避" } }
    var protocols: List<Protocol> = emptyList()
    var handshaking = false
        private set
    private var replay: TransportFault? = null
    private var dnsRetry: DnsStep? = null
    val retriedDns get() = dnsRetry != null
    fun retryDns(step: DnsStep): Boolean {
        if (dnsRetry != null) return false
        dnsRetry = step
        return true
    }
    var path: TransportPath? = null
        private set
    var diagnosis: TransportDiagnosis? = null
        private set

    fun retry(fault: TransportFault) {
        replay = fault
        path = null
        routeRevision = null
        route = null
        fresh = false
        stage = "连接"
    }

    fun blocked(url: HttpUrl) {
        if (url.isHttps) {
            stage = "网络地址授权"
            reason = "请检查网络权限"
        } else blockedHttp(url)
    }

    fun blockedHttp(url: HttpUrl) {
        host = url.host
        stage = "网络地址授权"
        reason = "已阻止明文连接，请在网络权限中核对该地址"
    }

    fun target(url: HttpUrl) {
        host = url.host
        route = null
        path = null
        routeRevision = null
        fresh = false
        isolated = false
        reusedHttp11 = false
        handshaking = false
        status = null
        stage = "构造请求"
    }

    override fun dnsStart(call: Call, domainName: String) { stage = "DNS" }
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        stage = "连接"
        route = null
        path = null
        routeRevision = null
        fresh = true
        handshaking = false
    }

    // The socket selects the real system proxy, not OkHttp. A failed CONNECT
    // or TLS handshake never reaches connectionAcquired.
    fun routeSelected(target: InetSocketAddress, viaProxy: Boolean, vpn: Boolean) {
        fresh = true
        routeRevision = AndroidSourceNetworks.routes.revision
        path = path(target, viaProxy, vpn)
        if (viaProxy) stage = "系统代理"
        route = routeLabel(target, null)
    }

    override fun secureConnectStart(call: Call) {
        handshaking = true
        stage = "TLS"
        // Client configuration only. A closed handshake is no evidence of
        // the peer's chosen protocol or which intermediary closed the socket.
        val configured = when (protocols) {
            listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) -> "h2+http/1.1"
            listOf(Protocol.HTTP_1_1) -> "http/1.1"
            else -> return
        }
        route = route?.let { "$it 配置 $configured" }
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        handshaking = false
        stage = "连接"
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        val target = connection.route().socketAddress
        connected(target, connection.socket().remoteSocketAddress != target, connection.handshake()?.tlsVersion?.javaName)
        val protocol = connection.protocol()
        reusedHttp11 = !fresh && protocol == Protocol.HTTP_1_1
        if (protocol == Protocol.HTTP_2 || protocol == Protocol.HTTP_1_1) route = "$route 使用 $protocol"
    }

    private fun path(target: InetSocketAddress, viaProxy: Boolean, vpn: Boolean) = when {
        target.address?.let(SourceAddresses::synthetic) == true ->
            if (viaProxy) TransportPath.FakeProxy else TransportPath.FakeVpn
        vpn -> if (viaProxy) TransportPath.VpnProxy else TransportPath.Vpn
        viaProxy -> TransportPath.Proxy
        else -> TransportPath.Direct
    }

    private fun routeLabel(target: InetSocketAddress, tls: String?): String {
        val family = if (target.address is java.net.Inet6Address) "IPv6" else "IPv4"
        return listOfNotNull(path?.logName, family, tls, if (isolated) "隔离新建" else if (fresh) "新建" else "复用").joinToString(" ")
    }

    fun connected(target: InetSocketAddress, viaProxy: Boolean, tls: String?) {
        if (path == null) path = path(target, viaProxy, AndroidSourceNetworks.routes.status.value.link?.vpn == true)
        route = routeLabel(target, tls)
    }
    override fun requestHeadersStart(call: Call) { stage = "发送请求" }
    override fun requestHeadersEnd(call: Call, request: Request) { stage = "等待响应" }
    override fun requestBodyStart(call: Call) { stage = "上传" }
    override fun requestBodyEnd(call: Call, byteCount: Long) { stage = "等待响应" }
    override fun responseHeadersEnd(call: Call, response: Response) { status = response.code }

    fun failed(error: Throwable) {
        if (exception != null) return
        if (error is java.io.IOException && error !is PluginFailure && error !is CustomSourceAccessDenied)
            diagnosis = diagnoseTransport(error, stage == "TLS")
        exception = diagnosis?.type?.name ?: error.javaClass.simpleName
        when (error) {
            is PluginTunnelFailure -> {
                stage = "系统代理"
                status = error.status
                reason = "代理未能建立公网隧道"
            }
            is PluginDnsBlocked -> {
                stage = "DNS"
                reason = error.reason
            }
            is java.net.UnknownHostException -> stage = "DNS"
            is javax.net.ssl.SSLException -> if (stage == "连接") stage = "TLS"
        }
    }

    fun finish(error: Throwable? = null, stopped: Boolean = false): PluginNetworkEvent {
        if (error != null) {
            failed(error)
            if ((error as? PluginFailure)?.code == "cancelled") {
                reason = CodaHostJob.cancellationReason() ?: if (stopped) "会话停止或授权变更" else "调用方取消"
            } else if (reason == null) reason = pluginProblem(error)
        }
        return PluginNetworkEvent(plugin, operation, stage, host, status, exception,
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), reason, route, serviceId, diagnosis, replay, dnsRetry,
            (error as? PluginFailure)?.code?.takeIf { serviceId != null && (it in signerProblems || it == "rate-limited" || it == "permission-denied") },
            serviceTokenPresent.takeIf { serviceId != null })
    }
}

internal data class PluginHealthState(
    val accounts: Map<String, String> = emptyMap(),
    val problems: Map<String, String> = emptyMap(),
    val recovery: Map<String, SettingsPage> = emptyMap(),
    val events: List<PluginNetworkEvent> = emptyList(),
)

/** Scoped to one installation revision. Candidate and retired sessions never mutate a new owner's status. */
internal class PluginHealth(private val manifest: PluginManifest? = null) {
    private val mutable = MutableStateFlow(PluginHealthState())
    val state = mutable.asStateFlow()

    fun record(event: PluginNetworkEvent) {
        mutable.update { it.copy(events = (it.events.takeLast(31) + event)) }
        if (manifest != null) logPluginNetwork(manifest, event)
    }

    // Only the settled JS invocation can publish a business error. A rejected fetch
    // inside Promise.any, or a failed first endpoint followed by a fallback, cannot.
    fun <T> invoke(
        source: String, capability: String, member: String, httpStatus: () -> Int? = { null },
        guest: Boolean = false, action: () -> T,
    ): T {
        val stage = if (capability == "auth@1") authStage(member) ?: PluginStage.Call else PluginStage.Call
        val started = if (CodaLogger.enabled(LogLevel.ERROR)) System.nanoTime() else 0L
        val key = "$source · $capability.$member"
        try {
            val result = action()
            if (started != 0L) {
                val outcome = when {
                    stage == PluginStage.Validate && scriptValidity(result) == AccountValidity.Expired -> PluginOutcome.Expired
                    stage == PluginStage.Poll -> scriptQrStatus(result).outcome
                    else -> PluginOutcome.OK
                }
                pluginResult(manifest, stage, "$capability.$member", started = started, outcome = outcome,
                    final = stage != PluginStage.Poll || outcome != PluginOutcome.Expired, status = httpStatus())
            }
            val account = if (capability == "auth@1") when (member) {
                "restoreSession" -> "会话已恢复，待验证"
                "refreshSession" -> "续期检查完成，待验证"
                "validate" -> when (scriptValidity(result)) {
                    AccountValidity.Valid -> "验证有效"
                    AccountValidity.Expired -> "已失效，请重新登录"
                    AccountValidity.Checking, AccountValidity.Unknown -> "有效性未知"
                }
                else -> null
            } else null
            mutable.update {
                if (key !in it.problems && account == null) it else it.copy(problems = it.problems - key, recovery = it.recovery - key,
                    accounts = if (account == null) it.accounts else it.accounts + (source to account))
            }
            return result
        } catch (e: Exception) {
            if (guest && capability in discoveryCapabilities && e.guestLoginRequired(null)) {
                if (started != 0L) pluginResult(manifest, stage, "$capability.$member", e, started,
                    outcome = PluginOutcome.Pending)
                mutable.update { old ->
                    if (key !in old.problems) old else old.copy(problems = old.problems - key, recovery = old.recovery - key)
                }
                throw e
            }
            if (started != 0L) pluginResult(manifest, stage, "$capability.$member", e, started,
                final = capability !in setOf("playback.audio@1", "lyrics@1") && member !in setOf("cancelQr", "cancelLogin", "suggestions"),
                status = httpStatus())
            if (e !is InterruptedException && e !is java.util.concurrent.CancellationException &&
                (e as? PluginFailure)?.code != "cancelled") {
                mutable.update { old ->
                    val problems = (old.problems - key).entries.toList().takeLast(7).associate { it.toPair() }
                    val page = when ((e as? PluginFailure)?.code) {
                        "permission", "permission-denied" -> SettingsPage.PluginPermissions
                        in signerProblems -> SettingsPage.PluginService
                        "auth-required", "verification-required" -> SettingsPage.PluginDetail
                        else -> SettingsPage.PluginDiagnostics
                    }
                    val session = when (stage) {
                        PluginStage.Restore, PluginStage.Renew, PluginStage.Validate ->
                            if (e is PluginFailure && e.code == "auth-required") "会话已失效，请重新登录"
                            else "${stage.label}未完成，可重试"
                        else -> null
                    }
                    val reason = if (e is PluginFailure && stage.isLogin()) loginIssue(e).message else null
                    old.copy(problems = problems + (key to (reason ?: pluginProblem(e))),
                        recovery = old.recovery.filterKeys { it in problems } + (key to page),
                        accounts = if (session == null) old.accounts else old.accounts + (source to session))
                }
            }
            throw e
        }
    }
}
