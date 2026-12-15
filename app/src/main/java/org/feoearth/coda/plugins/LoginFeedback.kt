// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.IOException
import org.json.JSONObject

internal enum class LoginReason(val label: String) {
    Access("权限不足"), Service("签名服务失败"), Network("网络异常"), Cancelled("已取消"),
    RateLimit("请求过于频繁"), WrongCode("验证码错误"), Expired("验证码失效"), Challenge("平台风控"),
    Refused("平台拒绝"), NoSession("未返回会话 Cookie"), MissingCredentials("缺少凭据"),
    BrowserUnavailable("无法打开浏览器"), CallbackUnavailable("无法接收授权回调"), InvalidCallback("授权回调无效"),
    AuthorizationDenied("授权被拒绝"), TokenExchange("令牌交换失败"),
    ExchangeDns("令牌服务域名解析失败"), ProfileDns("账号服务域名解析失败"),
    Profile("账号资料未确认"), SaveFailed("凭据保存失败"), SessionLost("登录会话中断"),
    Unsupported("当前环境不支持"), InvalidResponse("登录响应异常"),
}

internal class LoginIssue(
    message: String, val help: SettingsPage? = null, val reason: LoginReason = LoginReason.InvalidResponse,
    val retrySeconds: Int = 0, val platformCode: Int? = null, val errorCode: String? = null,
) : IOException(message + (platformCode?.let { "（$it）" } ?: "")) {
    val expired get() = reason == LoginReason.Expired || reason == LoginReason.SessionLost
    val wrongCode get() = reason == LoginReason.WrongCode
}

internal fun loginSaveIssue(error: Exception): LoginIssue =
    if (error is java.security.GeneralSecurityException || error is java.security.ProviderException)
        LoginIssue("无法加密保存账号，请检查设备安全设置后重试", SettingsPage.PluginDiagnostics,
            LoginReason.SaveFailed, errorCode = "encryption-failed")
    else LoginIssue("未能保存账号，请检查设备存储后重试", SettingsPage.PluginDiagnostics,
        LoginReason.SaveFailed, errorCode = "save-failed")

/** Never treat an arbitrary numeric string in script text, a user id or an OTP as a diagnostics code. */
internal fun PluginFailure.businessCode(): Int? {
    val value = (details as? JSONObject)?.opt("code") ?: code
    return when (value) {
        is Number -> value.toDouble().takeIf { it == it.toInt().toDouble() }?.toInt()
        is String -> value.takeIf { it.length <= 4 }?.toIntOrNull()
        else -> null
    }?.takeIf { it in -999..999 }
}

/** Only classify script text, never echo its response, URL, credentials or body. */
internal fun loginIssue(error: PluginFailure): LoginIssue {
    val text = error.message.orEmpty().take(512)
    val code = error.businessCode()
    val details = error.details as? JSONObject
    fun contains(vararg hints: String) = hints.any { text.contains(it, ignoreCase = true) }
    fun issue(reason: LoginReason, label: String, help: SettingsPage? = null, retry: Int = 0) =
        LoginIssue(label, help, reason, retry, code, safePluginCode(error.code))
    return when {
        error.code in setOf("permission-denied", "permission") ->
            issue(LoginReason.Access, "登录访问被阻止，请检查网络地址授权和网页会话权限", SettingsPage.PluginPermissions)
        error.code in signerProblems ->
            issue(LoginReason.Service, pluginProblem(error), SettingsPage.PluginService)
        error.code == "cancelled" -> issue(LoginReason.Cancelled, "已取消登录")
        error.code == "browser-unavailable" -> issue(LoginReason.BrowserUnavailable, pluginProblem(error))
        error.code == "callback-unavailable" -> issue(LoginReason.CallbackUnavailable, pluginProblem(error), SettingsPage.PluginDiagnostics)
        error.code == "callback-invalid" -> issue(LoginReason.InvalidCallback, pluginProblem(error), SettingsPage.PluginDiagnostics)
        error.code == "oauth-denied" -> issue(LoginReason.AuthorizationDenied, pluginProblem(error))
        error.code == "page-script" -> issue(LoginReason.InvalidResponse, "登录页面脚本执行失败，请重试或检查插件更新", SettingsPage.PluginDiagnostics)
        error.code == "page-lost" -> issue(LoginReason.SessionLost, "登录页面已中断，请重新打开", SettingsPage.PluginDiagnostics)
        error.code in setOf("session-lost", "login-session-expired") -> issue(LoginReason.SessionLost, pluginProblem(error))
        code == -460 || code == -462 || error.code in setOf("verification-required", "captcha") ||
            contains("风控", "安全验证", "账号受限", "设备数已到上限") ->
            issue(LoginReason.Challenge, "平台安全策略拦截登录，请在平台应用内完成验证或改用其他方式")
        error.code == "rate-limited" || details?.optInt("status") == 429 || code == 429 ||
            contains("太频繁", "过于频繁", "频率限制", "次数过多", "too many") ->
            issue(LoginReason.RateLimit, "操作过于频繁，请稍后重试",
                retry = (details?.optInt("retryAfter", 60) ?: 60).coerceIn(1, 3600))
        error.transport != null && (error.codeExchange || error.verifyingProfile) -> {
            val exchange = error.codeExchange
            val cause = error.transport.issue
            val stage = if (exchange) "换取登录令牌" else "获取账号资料"
            val reason = when {
                cause == NetworkIssue.Dns -> if (exchange) LoginReason.ExchangeDns else LoginReason.ProfileDns
                exchange -> LoginReason.TokenExchange
                else -> LoginReason.Profile
            }
            val label = when (cause) {
                NetworkIssue.Dns -> if (error.transport == TransportFault.DnsBlocked) "DNS 返回的地址不在授权范围"
                    else "域名解析失败，请检查网络或 VPN"
                NetworkIssue.Proxy -> "系统代理连接失败"
                NetworkIssue.FakeIp -> "当前网络无法使用 Fake-IP"
                NetworkIssue.Tls -> "无法建立安全连接，请检查网络和证书"
                NetworkIssue.Timeout -> "请求超时"
                else -> "连接中断，请检查网络"
            }
            LoginIssue("${stage}失败，$label", SettingsPage.NetworkStatus, reason,
                errorCode = TransportDiagnosis(error.transport, null, null).code)
        }
        error.verifyingProfile && error.code in setOf("network", "timeout", "refused", "rejected") ->
            issue(LoginReason.Profile, "平台未能返回账号资料，请稍后重试", SettingsPage.PluginDiagnostics)
        error.codeExchange && error.code in setOf("refused", "rejected", "auth-required") ->
            issue(LoginReason.TokenExchange, "平台未接受令牌交换请求，请重新授权", SettingsPage.PluginDiagnostics)
        error.codeExchange && error.code in setOf("network", "timeout", "invalid-response", "not-found") ->
            issue(LoginReason.TokenExchange, when (error.code) {
                "timeout" -> "换取登录令牌超时，请重新授权"
                "network" -> "换取登录令牌时网络异常，请检查网络后重新授权"
                else -> "未能换取登录令牌，请检查插件更新后重新授权"
            }, SettingsPage.PluginDiagnostics)
        error.code in setOf("network", "timeout", "runtime_lost", "host-error") ->
            issue(LoginReason.Network, pluginProblem(error), SettingsPage.PluginDiagnostics)
        error.code in setOf("code-expired", "otp-expired", "expired") ||
            contains("验证码过期", "验证码已失效", "验证码已过期", "验证码失效", "code expired", "请先获取验证码") ->
            issue(LoginReason.Expired, "验证码已失效，请重新获取")
        error.code in setOf("invalid-code", "incorrect-code", "invalid-otp") ||
            contains("验证码错误", "验证码有误", "验证码不正确", "验证码不匹配", "验证码无效", "incorrect code", "invalid captcha") ->
            issue(LoginReason.WrongCode, "验证码不正确，请核对后重试")
        error.code == "auth-required" -> issue(LoginReason.Profile, "平台未确认登录账号，请重新登录或改用其他方式")
        error.code == "missing-cookie" || contains("缺少 Cookie", "cookie missing") ||
            (error.noResponseCookies && error.code == "rejected" && details?.has("code") != true) ->
            issue(LoginReason.NoSession, "登录被拒绝，响应未返回会话 Cookie，请重新登录或改用其他方式")
        error.code == "missing-credentials" || contains("没有返回登录凭证", "未返回登录凭证", "登录信息无效") ->
            issue(LoginReason.MissingCredentials, "未获得有效登录凭据，请重试或改用其他方式")
        error.code in setOf("rejected", "refused") -> issue(LoginReason.Refused, "平台拒绝了本次登录，请核对输入或改用其他方式")
        error.code == "webview-unavailable" -> issue(LoginReason.Unsupported, "当前 WebView 无法隔离登录数据，请更新系统 WebView 或更换登录方式")
        error.code == "unsupported" -> issue(LoginReason.Unsupported, "当前环境不支持此验证方式，请检查 WebView 或更换方式", SettingsPage.PluginInformation)
        else -> issue(LoginReason.InvalidResponse, pluginProblem(error), SettingsPage.PluginDiagnostics)
    }
}

internal fun loginDigits(text: String, maximum: Int): String = buildString {
    for (c in text) {
        if (length == maximum) break
        c.digitToIntOrNull()?.let { append(it) }
    }
}

internal fun loginPhone(country: String, text: String): String {
    val digits = loginDigits(text, 16)
    return when {
        country == "86" && digits.length == 15 && digits.startsWith("0086") -> digits.drop(4)
        country == "86" && digits.length == 13 && digits.startsWith("86") -> digits.drop(2)
        text.trimStart().startsWith("+") && country.isNotBlank() -> digits.removePrefix(country)
        else -> digits
    }
}

internal fun validLoginPhone(country: String, number: String) =
    if (country == "86") number.length == 11 && number.startsWith("1")
    else country.isNotBlank() && number.length >= 5

private val otp = Regex("""\p{Nd}{4,12}""")
internal fun otpInput(text: String): String {
    val value = text.take(512)
    // Accept a pasted SMS containing a single unambiguous code. Never join unrelated numbers.
    if (value.any { it.isLetter() }) return otp.findAll(value).singleOrNull()?.let { loginDigits(it.value, 12) }.orEmpty()
    return loginDigits(value, 12)
}
