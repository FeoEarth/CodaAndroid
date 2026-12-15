// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.SystemClock
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

internal data class ScriptLogin(val credentials: JSONObject, val profile: JSONObject, val revision: String) {
    override fun toString() = "ScriptLogin([redacted])"
}

internal enum class PluginLoginMethod(val label: String) { QR("扫码"), SMS("短信"), Web("网页") }

internal fun pluginLoginMethods(has: (String) -> Boolean) = buildList {
    if (has("createQr") && has("checkLogin")) add(PluginLoginMethod.QR)
    if (has("sendSmsCode") && has("smsLogin")) add(PluginLoginMethod.SMS)
    if (has("webLogin")) add(PluginLoginMethod.Web)
}

internal fun loginResponse(member: String, value: Any?): JSONObject = when {
    value is JSONObject -> value
    member == "sendSmsCode" && (value == null || value === JSONObject.NULL) -> JSONObject()
    else -> throw PluginFailure("invalid-response", "登录响应无效")
}

internal fun JSONObject.smsResendSeconds() = (opt("resendSeconds") as? Number)?.toDouble()
    ?.takeIf { it.isFinite() }?.toInt()?.coerceIn(1, 600) ?: 60

// Cleanup runs before releasing the per-provider lock, even on Compose disposal.
// A plugin with a stalled cancellation promise must not block the next login.
internal suspend fun cancelLoginCall(call: () -> Unit) {
    withContext(NonCancellable + Dispatchers.IO) {
        withTimeoutOrNull(1_500L) {
            try {
                runInterruptible { call() }
            } catch (_: Exception) {
                // The session may already have been revoked or disconnected.
            }
        }
    }
}

internal fun scriptValidity(response: Any?): AccountValidity = when ((response as? JSONObject)?.string("status") ?: response) {
    "valid" -> AccountValidity.Valid
    "invalid" -> AccountValidity.Expired
    else -> AccountValidity.Unknown
}

internal enum class ScriptQrStatus(val outcome: PluginOutcome) {
    Waiting(PluginOutcome.Waiting), Scanned(PluginOutcome.Scanned), Expired(PluginOutcome.Expired),
    Error(PluginOutcome.Rejected), Confirmed(PluginOutcome.OK), Unknown(PluginOutcome.Pending),
}

// Only SDK states may enter diagnostics. Unknown values keep polling like the upstream host.
internal fun scriptQrStatus(response: Any?) = when ((response as? JSONObject)?.string("status")) {
    "waiting" -> ScriptQrStatus.Waiting
    "scanned" -> ScriptQrStatus.Scanned
    "expired" -> ScriptQrStatus.Expired
    "error" -> ScriptQrStatus.Error
    "confirmed" -> ScriptQrStatus.Confirmed
    else -> ScriptQrStatus.Unknown
}

internal class ScriptAccounts(private val adapter: ScriptPlatformAdapter) {
    private val provider get() = adapter.provider
    @Volatile private var challengeOpen = false
    val manifest get() = provider.pluginManifest()

    fun status(): MusicAccountStatus {
        // The router inserts the current session's credentials into both calls.
        val validity = scriptValidity(runRequest { adapter.optional("auth@1", "validate") }.getOrNull())
        val member = if (validity == AccountValidity.Expired) null else runRequest {
            adapter.optional("auth@1", "getMembership") as? JSONObject
        }.getOrNull()
        val label = member?.text("name") ?: when (member?.commentFlag("isMember")) {
            true -> "会员"
            false -> "非会员"
            null -> null
        }
        return MusicAccountStatus(validity, label)
    }

    suspend fun scan(
        channel: String?,
        foreground: AccountLoginForeground,
        report: (AccountQrProgress) -> Unit,
    ): ScriptLogin = withLogin { scanLocked(channel, foreground, report) }

    suspend fun <T> withLogin(block: suspend ScriptAccounts.() -> T): T =
        scans.computeIfAbsent(provider) { Mutex() }.withLock {
            challengeOpen = false
            var completed = false
            try {
                block().also { completed = true }
            } finally {
                try {
                    if (!completed && challengeOpen) cancelLoginCall {
                        if (adapter.revision == PluginHub.revision(provider)) adapter.optional("auth@1", "cancelLogin")
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { PluginHub.finishLogin(provider, adapter.revision) }
                }
            }
        }

    private suspend fun request(member: String, vararg args: Any?) = runInterruptible(Dispatchers.IO) {
        if (adapter.revision != PluginHub.revision(provider)) throw LoginIssue("插件或授权已改变，请重新登录", reason = LoginReason.SessionLost)
        try {
            if (member == "sendSmsCode" || member == "webLogin" || member == "createQr") challengeOpen = true
            loginResponse(member, adapter.call("auth@1", member, *args))
        } catch (failure: PluginFailure) {
            if (failure.code == "permission-denied" && PluginHub.installed.value.any {
                    it.owns(provider.sourceId) && it.manifest.extensions.interactiveLogin && !it.grants.loginPage
                }) throw LoginIssue("请在插件权限中开启网络、网页会话和交互登录页面", SettingsPage.PluginPermissions, LoginReason.Access)
            throw loginIssue(failure)
        }
    }

    suspend fun sendCode(number: String, country: String): Int =
        request("sendSmsCode", JSONObject().put("phone", number).put("countryCode", country))
            .smsResendSeconds()

    suspend fun sms(number: String, country: String, code: String) =
        confirmed(request("smsLogin", JSONObject().put("phone", number).put("countryCode", country).put("code", code)))

    suspend fun web() = confirmed(request("webLogin"))

    private suspend fun confirmed(state: JSONObject): ScriptLogin =
        pluginAction(provider.pluginManifest(), PluginStage.Confirm) {
            val labels = manifest?.sources?.firstOrNull { it.id == provider.sourceId }?.profileLabels().orEmpty()
            confirmedPluginLogin(state, adapter.revision, provider.label, labels) { credentials ->
                if (adapter.has("auth@1", "getProfile")) request("getProfile", credentials) else null
            }.also { challengeOpen = false }
        }

    private suspend fun scanLocked(
        channel: String?,
        foreground: AccountLoginForeground,
        report: (AccountQrProgress) -> Unit,
    ): ScriptLogin {
        val revision = adapter.revision
        foreground.awaitActive()
        val qr = if (channel != null) request("createQr", channel) else request("createQr")
        val key = qr.string("key") ?: throw IOException("未能生成二维码")
        var accepted = false
        try {
            val image = qr.string("imageBase64")?.takeIf { it.length < 4_000_000 }?.let {
                try { Base64.getDecoder().decode(it).takeIf { bytes -> bytes.isNotEmpty() } }
                catch (_: IllegalArgumentException) { null }
            }
            val url = qr.string("url")?.takeIf { it.length < 4096 }
            if (image == null && url == null) throw IOException("二维码无效")
            val waiting = AccountQrProgress(QrLoginPhase.Waiting, qr.text("prompt").orEmpty(), url, image)
            var progress = waiting
            report(progress)
            val deadline = SystemClock.elapsedRealtime() + 300_000
            var failures = 0
            while (true) {
                foreground.awaitActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw LoginQrExpired()
                val state = try {
                    request("checkLogin", key).also { failures = 0 }
                } catch (issue: LoginIssue) {
                    // A brief loss of connectivity while switching to the scanner
                    // should not invalidate a code that the user has already scanned.
                    if (issue.reason != LoginReason.Network || issue.errorCode !in setOf("network", "timeout") ||
                        ++failures >= 15) throw issue
                    foreground.pause(3_000)
                    continue
                }
                val next = when (scriptQrStatus(state)) {
                    ScriptQrStatus.Waiting, ScriptQrStatus.Unknown -> waiting
                    ScriptQrStatus.Scanned -> AccountQrProgress(QrLoginPhase.Confirming,
                        state.text("message") ?: "请在${provider.label}内确认登录", url, image)
                    ScriptQrStatus.Expired -> throw LoginQrExpired()
                    ScriptQrStatus.Error -> throw IOException("扫码登录失败，请重新生成二维码")
                    ScriptQrStatus.Confirmed -> {
                        accepted = true
                        return confirmed(state)
                    }
                }
                if (next != progress) {
                    progress = next
                    report(progress)
                }
                foreground.pause(1500)
            }
        } finally {
            if (!accepted) cancelLoginCall {
                if (revision == PluginHub.revision(provider) && adapter.has("auth@1", "cancelQr")) {
                    challengeOpen = false
                    adapter.call("auth@1", "cancelQr", key)
                }
            }
        }
    }

    private companion object {
        val scans = ConcurrentHashMap<MusicProvider, Mutex>()
    }
}

// ScriptPlatform.credentials accepts string and number fields. Never round-trip an ID
// through Double, trim opaque cookies, or stringify a nested response as a credential.
internal fun JSONObject.scriptCredentialFields(): Map<String, String> = buildMap {
    for (key in keys()) {
        when (val value = opt(key)) {
            is String -> put(key, value)
            is Number -> if (value.toDouble().isFinite()) put(key, JSONObject.numberToString(value))
        }
    }
}

/** Add the confirmed profile identity to the SDK argument only. The original encrypted
 * credentials and the fingerprint binding existing renewals must remain unchanged. */
internal fun sessionCredentials(fields: Map<String, String>, account: String?): Map<String, String> =
    if (fields.isNotEmpty() && fields["userid"].isNullOrEmpty() && !account.isNullOrBlank())
        fields + ("userid" to account)
    else fields

/** A confirmed result can already contain the profile fetched by the plugin. Cookie aliases
 * alone are not a canonical identity. Let the plugin normalize them before falling back. */
internal suspend fun confirmedPluginLogin(
    state: JSONObject, revision: String, fallbackName: String, aliases: Set<String> = emptySet(),
    fetchProfile: suspend (JSONObject) -> JSONObject?,
): ScriptLogin {
    val credentials = state.optJSONObject("credentials")?.scriptCredentialFields()
        ?.takeIf { it.isNotEmpty() }?.let { JSONObject(it) }
        ?: throw LoginIssue("插件未返回登录凭据，请重新登录", reason = LoginReason.MissingCredentials,
            errorCode = "missing-credentials")
    val supplied = state.optJSONObject("profile")
    val confirmedId = supplied?.string("userId") ?: state.string("userId") ?: credentials.string("userId", "userid", "user_id")
    val labels = aliases + fallbackName
    val inline = AccountProfile.from(supplied, labels).filling(AccountProfile.from(state, labels))
        .filling(AccountProfile.from(credentials, labels))
    val fetched = if (confirmedId != null && inline.complete) null else try {
        fetchProfile(credentials)
    } catch (error: IOException) {
        // An optional display lookup must not invalidate a confirmed login on a temporary outage.
        // Refusal, missing identity, an expired session and cancellation still stop the login.
        val recoverable = when (error) {
            is LoginIssue -> error.reason in setOf(LoginReason.Network, LoginReason.ProfileDns,
                LoginReason.RateLimit, LoginReason.InvalidResponse) ||
                error.reason == LoginReason.Profile && error.errorCode in setOf("network", "timeout")
            is PluginFailure -> error.code in setOf("network", "timeout", "rate-limited", "invalid-response")
            else -> true
        }
        if (confirmedId == null || !recoverable || error.pluginCancelled()) throw error
        null
    }
    val fetchedId = fetched?.string("userId")
    if (confirmedId != null && fetchedId != null && confirmedId != fetchedId)
        throw LoginIssue("账号资料与登录身份不符，请重新登录", reason = LoginReason.Profile, errorCode = "invalid-profile")
    val id = confirmedId ?: fetchedId ?: credentials.string("uid", "uin")
        ?: throw LoginIssue("未能确认登录账号，请重新登录或改用其他方式", SettingsPage.PluginDiagnostics,
            LoginReason.Profile, errorCode = "invalid-profile")
    val profile = AccountProfile.from(fetched, labels).filling(inline)
    return ScriptLogin(credentials, JSONObject().put("userId", id)
        .put("nickname", profile.nickname).put("avatarUrl", profile.avatar), revision)
}
