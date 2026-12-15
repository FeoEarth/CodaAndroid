// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/** Only validate the launch envelope here. No host grants, DNS, requests or credentials
 * are shared with the browser. The original URL, including PKCE fields, is opened verbatim. */
internal fun browserUrl(raw: String): HttpUrl {
    val url = raw.takeIf { it.length <= MAX_CALLBACK_LENGTH && it.none(Char::isWhitespace) }
        ?.let { parseNetworkAddress(it) }
    if (url == null || !url.isHttps || !(SourceAddresses.domain(url.host) ||
            SourceAddresses.literal(url.host)?.let(SourceAddresses::publicAddress) == true))
        throw PluginFailure("invalid-argument", "请使用有效的 HTTPS 登录地址")
    return url
}

internal class LoginDestination(options: JSONObject) {
    val raw = options.getString("url")
    val initial = browserUrl(raw)
    private val finish = options.optJSONObject("finish") ?: options.optJSONObject("finishWhen") ?: JSONObject()
    private fun list(key: String): List<String> = when (val value = finish.opt(key)) {
        is String -> listOf(value)
        is JSONArray -> {
            require(value.length() <= 64)
            List(value.length()) { value.getString(it) }
        }
        else -> emptyList()
    }.filter { it.isNotBlank() }
    val finishCookies = list("cookie").toSet()
    val declarations = list("urlPrefix")
    // Never let a manual challenge act as a substitute for a declared OAuth state or cookie.
    val confirmationLabel = (finish.opt("button") as? String)?.trim()
        ?.takeIf { declarations.isEmpty() && finishCookies.isEmpty() && it.isNotEmpty() }
        ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        ?.take(80)?.takeIf(String::isNotBlank)
    val confirmButton get() = confirmationLabel != null
    val callback = WebSessionCallback(initial, declarations)
    val browserTarget = callback.externalTarget?.takeIf {
        finishCookies.isEmpty() && (options.optJSONArray("cookies")?.length() ?: 0) == 0 &&
            options.optString("userAgent").isBlank()
    }
    init {
        require(confirmButton || finishCookies.isNotEmpty() || declarations.isNotEmpty())
        require(finishCookies.all { name -> name.length <= 128 && name.all { it in '!'..'~' && it !in "=;," } })
    }
}

internal enum class LoginRoute { Native, AuthTab, CustomTab, SystemBrowser }

internal fun loginRoute(target: URI?, customTabs: Boolean, authTab: Boolean, appLink: Boolean): LoginRoute = when {
    target == null -> LoginRoute.Native
    target.scheme != "http" && authTab && (target.scheme != "https" ||
        target.port in setOf(-1, 443) && !target.rawPath.isNullOrEmpty()) -> LoginRoute.AuthTab
    target.scheme == "http" || appLink -> if (customTabs) LoginRoute.CustomTab else LoginRoute.SystemBrowser
    // Never launch an external browser when the resulting redirect cannot get back to the app.
    else -> LoginRoute.Native
}

internal fun oauthError(raw: String): String? = runCatching {
    URI(raw).rawQuery?.splitToSequence('&')?.firstOrNull {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") == "error"
    }?.substringAfter('=')?.let { URLDecoder.decode(it, "UTF-8") }
}.getOrNull()

internal fun PluginWebRequest.returnCallback(raw: String) {
    if (result.isDone) return
    access.check()
    webEvent(if (oauthError(raw) == null) WebEvent.Callback else WebEvent.OAuthDenied)
    result.complete(JSONObject().put("url", raw).put("cookies", JSONArray()))
}
