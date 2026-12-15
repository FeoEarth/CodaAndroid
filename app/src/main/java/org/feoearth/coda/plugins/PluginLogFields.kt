// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

/** Values in this schema are reconstructed again on read. Plugin output and exception messages
 * are never accepted as free text by the store, viewer or exporter. */
internal enum class PluginStage(val label: String) {
    Read("读取包"), Review("安装审核"), Verify("核验包"), Install("安装"), Update("更新"), Activate("激活"),
    Enable("启用"), Disable("停用"), Uninstall("卸载"), Permission("权限变更"), Service("服务变更"),
    Start("运行时启动"), Stop("运行时停止"), Lost("运行时异常退出"), Recover("运行时恢复"),
    Call("能力调用"), QuickJS("脚本执行与等待"), Dispatch("IPC 发送"), Transfer("网络传输"),
    Login("登录操作"), QR("生成二维码"), Poll("扫码确认"), SMS("发送验证码"), Submit("提交验证码"),
    Web("网页登录"), PageClose("关闭隔离网页"), Confirm("凭据确认"), Profile("账号资料确认"), Save("账号保存"),
    Restore("会话恢复"), Renew("会话续期"), Validate("会话验证"), Logout("退出账号"), Switch("切换账号"),
    Search("搜索"), Home("推荐与探索"), Library("音乐库"), Lyrics("歌词"), Audio("取流"),
    Compare("音源优选"), Download("下载"), Route("能力路由"), Check("连接检查"), Import("导入与更新"),
}

internal enum class PluginOutcome { Started, OK, Recovered, Partial, Failed, Cancelled, Expired, Pending, Waiting, Scanned, Skipped, Rejected }

private val errorCodes = setOf(
    "connection", "proxy", "fake-ip", "permission-denied", "permission", "auth-required", "rejected", "cancelled", "network", "timeout",
    "package-size", "package-length", "package-kind", "package-hash", "package-archive",
    "package-identity", "package-index", "package-body", "page-script", "script-promise",
    "runtime_lost", "invalid-response", "host-error",
    "verification-required", "captcha", "rate-limited", "unsupported", "script", "invalid-argument", "crypto", "server", "busy",
    "login-session-expired", "page-lost", "code-expired", "otp-expired", "expired", "invalid-code",
    "webview-unavailable", "browser-unavailable", "callback-unavailable", "callback-invalid", "session-lost", "oauth-denied", "refused", "encryption-failed",
    "incorrect-code", "invalid-otp", "missing-cookie", "missing-credentials", "no-stream", "not-found",
    "membership-required", "decrypt", "decryption", "save-failed", "invalid-profile", "other", "io",
    "failed", "integrity", "conflict", "dns", "tls", "http", "blocked", "session-invalid", "invalid-state",
)

internal fun safePluginCode(raw: String) = if (raw in errorCodes || raw in signerProblems) raw else "other"

internal class PluginLogFields private constructor(
    val id: String, val version: String, val stage: PluginStage, val outcome: PluginOutcome,
    val member: String?, val code: String?, val businessCode: Int?, val reason: LoginReason?,
    val host: String?, val http: Int?, val phase: String?, val exception: String?, val route: String?,
    val fault: TransportFault?, val cause: TransportType?, val replay: TransportFault?,
    val dnsRetry: DnsStep?, val serviceTokenPresent: Boolean?, val maskedBusinessCode: String?,
) {
    fun summary() = listOfNotNull(id, version, member, stage.label, outcome.name, phase, host, route,
        http?.let { "HTTP $it" }, exception, cause?.name, fault?.name, replay?.retrySummary(outcome, http),
        dnsRetry?.let { "DNS 重试 $it" }, serviceTokenPresent?.serviceTokenSummary(), code,
        (businessCode?.toString() ?: maskedBusinessCode)?.let { "业务码 $it" }, reason?.label).joinToString(" · ")

    fun json() = JSONObject().put("id", id).put("version", version).put("stage", stage.name)
        .put("outcome", outcome.name).put("member", member).put("code", code)
        .put("businessCode", businessCode).put("reason", reason?.name).put("host", host)
        .put("http", http).put("phase", phase).put("exception", exception).put("route", route)
        .put("fault", fault?.name).put("cause", cause?.name).put("replay", replay?.name)
        .put("dnsRetry", dnsRetry?.name).put("serviceTokenPresent", serviceTokenPresent)
        .put("maskedBusinessCode", maskedBusinessCode)

    companion object {
        private val maskedCode = Regex("-?[1-9][0-9][*]{2,7}")
        private val longCode = Regex("-?[1-9][0-9]{3,8}")

        // Only classify structured non-auth errors. Longer numeric fields could be
        // account identifiers or verification codes, never write them verbatim.
        private fun maskedCode(error: PluginFailure?, member: String?): String? {
            if (error == null || (error.code != "refused" && error.code != "rejected") ||
                member == null || "@1." !in member || member.startsWith("auth@")) return null
            val details = error.details as? JSONObject ?: return null
            val raw = (details.opt("code") ?: details.opt("error_code") ?: details.opt("status_code"))
            if (raw !is Number && raw !is String) return null
            val text = raw.toString().takeIf { it.length <= 10 && longCode.matches(it) } ?: return null
            val keep = if (text.startsWith('-')) 3 else 2
            return text.take(keep) + "*".repeat(text.length - keep)
        }

        private val identifier = Regex("[a-z0-9-]{1,64}")
        private val versionFormat = Regex("[0-9]{1,6}(?:[.][0-9]{1,6}){0,3}")
        private val operation = Regex("(?:[a-zA-Z.]{1,36}@[1-9][0-9]?[.])?[a-zA-Z][a-zA-Z0-9]{0,55}")
        private val routeFormat = Regex("(?:可信代理 Fake-IP|VPN Fake-IP|VPN 系统代理|VPN|系统代理|直连) IPv[46](?: TLSv1(?:[.][0-3])?)?(?: 新建| 隔离新建| 复用)?(?:(?: 配置 (?:h2[+])?http/1[.]1(?: 协商退避)?)|(?: 使用 (?:h2|http/1[.]1)))?")
        private val domain = Regex("[a-z0-9.-]{1,253}")
        private val numberRun = Regex("[0-9]{4,}")
        private fun safeHost(value: String?) = clean(value, domain)?.takeUnless { numberRun.containsMatchIn(it) }
        private val privateText = Regex("(?i)(?:password|bearer|authorization|token|secret|[0-9]{7,}|[a-z0-9]{32,})")
        private val exceptionName = Regex("[A-Za-z]{1,56}(?:Exception|Error|Failure|Blocked)")
        private val phases = setOf("网页登录", "DNS", "网络地址授权", "TLS", "上传", "保存 Cookie", "发送请求", "完成",
            "授权", "构造请求", "等待响应", "签名服务授权", "系统代理", "读取 Cookie", "读取响应", "连接",
            "重定向授权", "签名服务", "响应") + PluginCryptoStep.entries.map { it.label }

        private fun clean(value: String?, grammar: Regex) = value?.takeIf {
            it.length <= 253 && grammar.matches(it) && !privateText.containsMatchIn(it)
        }

        fun create(
            manifest: PluginManifest?, stage: PluginStage, outcome: PluginOutcome, member: String? = null,
            error: Throwable? = null, login: LoginIssue? = null, network: PluginNetworkEvent? = null,
            status: Int? = null, recoveredCrypto: PluginCryptoStep? = null,
        ): PluginLogFields {
            val failure = error as? PluginFailure
            val pkg = error as? PackageReadFailure
            val script = login ?: error as? LoginIssue
            val code = when {
                outcome == PluginOutcome.Cancelled -> "cancelled"
                script?.errorCode != null -> safePluginCode(script.errorCode)
                failure != null -> safePluginCode(failure.code)
                pkg != null -> safePluginCode(pkg.code)
                outcome == PluginOutcome.Expired -> "session-invalid"
                network?.serviceError != null -> safePluginCode(network.serviceError)
                network?.diagnosis != null -> network.diagnosis.code
                network?.stage == "网络地址授权" -> "blocked"
                network?.exception != null -> when (network.stage) { "TLS" -> "tls"; "DNS" -> "dns"; else -> "network" }
                network != null && (network.status ?: 0) >= 400 -> "http"
                error is java.net.SocketTimeoutException -> "timeout"
                error is java.io.IOException -> "io"
                error != null && stage == PluginStage.Verify -> "integrity"
                error != null -> "failed"
                else -> null
            }
            // The base itself is also valid for a wildcard grant. A service target has
            // its own explicit grant. Never store paths, query values or numeric labels.
            val raw = network?.host
            val host = if (network == null || raw == null || manifest == null) null else {
                val declared = manifest.hosts.any { entry ->
                    val base = entry.removePrefix("*.")
                    raw == base || entry.startsWith("*.") && raw.endsWith(".$base")
                }
                if (declared || network.serviceId != null) safeHost(raw)
                else if (stage == PluginStage.Web && SourceAddresses.domain(raw))
                    safeHost(okhttp3.HttpUrl.Builder().scheme("https").host(raw).build().topPrivateDomain())
                else null
            }
            return PluginLogFields(clean(manifest?.id ?: pkg?.pluginId, identifier) ?: "unknown",
                (manifest?.version ?: pkg?.pluginVersion)?.takeIf(versionFormat::matches) ?: "0", stage, outcome, clean(member, operation), code,
                script?.platformCode ?: failure?.businessCode(), script?.reason, host,
                (network?.status ?: status ?: pkg?.status ?: failure?.responseStatus)?.takeIf { it in 100..599 },
                network?.stage?.takeIf { it in phases } ?: (failure?.cryptoStep ?: recoveredCrypto)?.label,
                clean(network?.exception ?: error?.javaClass?.simpleName, exceptionName),
                clean(network?.route, routeFormat), network?.diagnosis?.fault, network?.diagnosis?.cause, network?.replay,
                network?.dnsRetry, network?.serviceTokenPresent?.takeIf { network.serviceId != null },
                maskedCode(failure, member))
        }

        fun read(row: JSONObject): PluginLogFields {
            fun value(key: String) = if (row.has(key)) row.getString(key) else null
            fun number(key: String) = if (row.has(key)) row.getInt(key) else null
            return PluginLogFields(requireNotNull(clean(value("id"), identifier)),
                row.getString("version").also { require(versionFormat.matches(it)) },
                PluginStage.valueOf(row.getString("stage")), PluginOutcome.valueOf(row.getString("outcome")),
                clean(value("member"), operation), value("code")?.let(::safePluginCode),
                number("businessCode")?.takeIf { it in -999..999 }, value("reason")?.let(LoginReason::valueOf),
                safeHost(value("host")), number("http")?.takeIf { it in 100..599 },
                value("phase")?.takeIf { it in phases }, clean(value("exception"), exceptionName),
                clean(value("route"), routeFormat),
                TransportFault.entries.find { it.name == value("fault") },
                TransportType.entries.find { it.name == value("cause") },
                TransportFault.entries.find { it.name == value("replay") },
                DnsStep.entries.find { it.name == value("dnsRetry") }, row.opt("serviceTokenPresent") as? Boolean,
                value("maskedBusinessCode")?.takeIf(maskedCode::matches))
        }
    }
}
