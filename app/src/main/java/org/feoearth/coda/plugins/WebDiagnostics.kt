// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl

internal enum class WebEvent {
    Started, Redirect, Committed, Finished, Visible, LoadError, LoadTimeout, Retry, Cancelled,
    Closed, RendererGone, Callback, ScriptError, ContentBlocked, ResourceError, Response,
    SyntaxError, TypeError, ReferenceError, PromiseRejected,
    AddressBlocked, CorsBlocked, PermissionRevoked, Interrupted,
    AuthTab, CustomTab, SystemBrowser, NativeView, BrowserUnavailable, VerificationFailed,
    CallbackUnavailable, StateRejected, OAuthDenied, SessionLost, SessionTimeout
}

internal class WebDiagnostics {
    val trace = CodaLogger.child()
    private val seen = mutableSetOf<String>()
    @Synchronized fun first(key: String) = seen.size < 80 && seen.add(key)
}

/** Untrusted JS, paths, query strings, OAuth state, and HTTP bodies are never log fields. */
internal fun PluginWebRequest.webEvent(
    event: WebEvent, url: HttpUrl? = null, method: String? = null, status: Int? = null, main: Boolean = true,
) {
    val parent = diagnostics.trace ?: return
    val result = when (event) {
        WebEvent.Cancelled, WebEvent.Interrupted -> PluginOutcome.Cancelled
        WebEvent.Started -> PluginOutcome.Started
        WebEvent.ContentBlocked, WebEvent.AddressBlocked, WebEvent.StateRejected, WebEvent.OAuthDenied,
        WebEvent.CorsBlocked,
        WebEvent.PermissionRevoked -> PluginOutcome.Rejected
        WebEvent.BrowserUnavailable, WebEvent.VerificationFailed, WebEvent.CallbackUnavailable,
        WebEvent.SessionTimeout, WebEvent.SessionLost, WebEvent.Closed, WebEvent.LoadError, WebEvent.LoadTimeout, WebEvent.ResourceError,
        WebEvent.RendererGone, WebEvent.ScriptError, WebEvent.SyntaxError, WebEvent.ReferenceError,
        WebEvent.TypeError, WebEvent.PromiseRejected -> PluginOutcome.Failed
        else -> if ((status ?: 0) >= 400) PluginOutcome.Failed else PluginOutcome.OK
    }
    val level = if (result == PluginOutcome.Failed || result == PluginOutcome.Rejected) LogLevel.WARN else LogLevel.INFO
    if (!CodaLogger.enabled(level)) return
    val verb = when (method) { "GET", "HEAD", "POST", "OPTIONS" -> ".$method"; else -> "" }
    val member = (if (main) "web.page" else "web.resource") + verb + "@1." + event.name
    if (!main && !diagnostics.first("$member/${url?.host}/$status")) return
    val host = url?.host?.takeIf(SourceAddresses::domain)
    val fields = PluginLogFields.create(access.manifest, PluginStage.Web, result, member,
        network = PluginNetworkEvent(access.manifest.id, member, "网页登录", host, status, null, 0, null, null))
    CodaLogger.plugin(LogModule.NETWORK, fields, level, 0, CodaLogger.child(parent) ?: return)
}
