// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

/** A one-session completion condition, never a navigation or network grant. */
internal class WebSessionCallback(initial: HttpUrl, declarations: List<String>) {
    private val state: String?
    private val consumed = AtomicBoolean()
    val externalTarget: URI?
    private val endpoints: Set<String>
    private val fixed: Map<String, String>
    private val requireFixed: Boolean
    var onRejected: (() -> Unit)? = null

    init {
        val states = initial.queryParameterValues("state")
        state = states.singleOrNull()
        val redirects = initial.queryParameterValues("redirect_uri")
        val responses = initial.queryParameterValues("response_type")
        if (declarations.isNotEmpty() && ("code" in responses || redirects.isNotEmpty() && states.isNotEmpty())) {
            require(responses.isEmpty() || responses == listOf("code"))
            require(!state.isNullOrBlank() && state.none(::unsafe))
            val redirect = requireNotNull(redirects.singleOrNull())
            val target = requireNotNull(parse(redirect))
            require(allowed(target) && target.rawFragment == null)
            val endpoint = redirect.substringBefore('?')
            // Some providers (including QQ) register fixed query fields but declare only the path.
            val finish = requireNotNull(declarations.singleOrNull())
            require(finish == endpoint || finish == "$endpoint?" || finish == redirect)
            fixed = requireNotNull(fields(target.rawQuery))
            require(fixed.keys.none { it in responseFields })
            requireFixed = finish == redirect
            endpoints = setOf(endpoint)
            externalTarget = target
        } else {
            // Older embedded pages can signal completion via a loopback navigation without OAuth.
            endpoints = declarations.mapNotNull { raw ->
                val target = parse(raw)?.takeIf { it.scheme == "http" && allowed(it) } ?: return@mapNotNull null
                require(target.rawQuery.isNullOrEmpty() && target.rawFragment == null && redirects.isEmpty())
                require(states.isEmpty() || !state.isNullOrBlank())
                raw.substringBefore('?')
            }.toSet()
            fixed = emptyMap()
            requireFixed = false
            externalTarget = null
        }
    }

    fun declared(raw: String): Boolean = endpoints.isNotEmpty() && raw.length <= MAX_CALLBACK_LENGTH &&
        raw.substringBefore('?').substringBefore('#') in endpoints

    fun complete(raw: String): Boolean {
        if (!declared(raw)) return false
        val actual = parse(raw)
        val query = actual?.let { fields(it.rawQuery) }
        if (actual == null || actual.rawFragment != null || query.isNullOrEmpty() || !validResponse(query) ||
            !consumed.compareAndSet(false, true)) {
            NetworkEvents.record(NetworkIssue.Callback, NetworkStage.OAuth)
            onRejected?.invoke()
            throw PluginFailure("refused", "授权回调与当前登录会话不符")
        }
        // Pass the original, unmodified URL (including OAuth errors) back to the plugin.
        return true
    }

    private fun validResponse(query: Map<String, String>): Boolean {
        if (state != null && query["state"] != state) return false
        // A provider may omit fixed fields outside the finish declaration, but may never change them.
        if (fixed.any { (key, value) -> (requireFixed || key in query) && query[key] != value }) return false
        if (query.any { (key, value) -> key in tokens || key in responseFields && value.isBlank() }) return false
        val outcomes = listOfNotNull(query["code"], query["error"]).size
        return outcomes == 1 || outcomes == 0 && externalTarget == null
    }

    private fun allowed(uri: URI): Boolean {
        val scheme = uri.scheme ?: return false
        if (uri.isOpaque || uri.rawUserInfo != null || scheme != scheme.lowercase() ||
            '%' in uri.rawPath || "//" in uri.rawPath || uri.rawPath.split('/').any { it == ".." || it == "." }) return false
        val host = uri.host
        if (host == null) {
            // RFC 8252 private-use redirects may have a single slash and no authority.
            return scheme !in reserved && uri.rawSchemeSpecificPart.startsWith('/') &&
                !uri.rawSchemeSpecificPart.startsWith("//")
        }
        val port = uri.port
        if (port != -1 && port !in 1..65535 || uri.rawAuthority != (if (port == -1) host else "$host:$port")) return false
        return when (scheme) {
            "http" -> host in setOf("127.0.0.1", "localhost", "[::1]") && port != -1 && uri.rawPath.startsWith('/')
            "https" -> true
            else -> scheme !in reserved
        }
    }

    private fun parse(raw: String): URI? = if (raw.length > MAX_CALLBACK_LENGTH) null else
        runCatching { URI(raw) }.getOrNull()

    // Decode once for comparison. A second spelling of the same key must not change what the plugin sees.
    private fun fields(query: String?): Map<String, String>? {
        if (query.isNullOrEmpty()) return emptyMap()
        val result = mutableMapOf<String, String>()
        for (pair in query.splitToSequence('&')) {
            val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            if (key.isBlank() || key.any(::unsafe) || value.any(::unsafe) || result.put(key, value) != null) return null
        }
        return result
    }

    private fun unsafe(c: Char) = c.isISOControl() || c == '\uFFFD'

    private companion object {
        val tokens = setOf("access_token", "id_token", "refresh_token")
        val responseFields = tokens + setOf("code", "error", "state")
        val reserved = setOf("http", "https", "file", "content", "intent", "javascript", "data", "about",
            "blob", "ftp", "ws", "wss", "android-app", "market", "mailto", "tel")
    }
}

internal const val MAX_CALLBACK_LENGTH = 32_768
