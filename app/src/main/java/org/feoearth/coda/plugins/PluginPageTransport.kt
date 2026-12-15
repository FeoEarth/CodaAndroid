// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import androidx.webkit.CookieManagerCompat
import androidx.webkit.WebViewFeature
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/** One origin plus the exact fetchHosts requested for this login, intersected with plugin grants. */
internal class PluginPagePolicy(hosts: Set<String>, reserved: List<ServiceSpec>, options: JSONObject, grants: PluginGrants? = null) {
    val web = PluginWebPolicy(hosts, JSONObject().put("url", options.getString("url")), reserved, interactive = true, grants = grants)
    val origin = web.initial
    val userAgent = agent(options)

    private fun agent(options: JSONObject) = (options.opt("userAgent") as? String)?.takeIf { it.isNotBlank() }?.also {
        if (it.length > 512 || it.any { c -> c.code !in 32..126 })
            throw PluginFailure("invalid-argument", "网页登录的 User-Agent 无效")
    }

    val fetchOrigins = buildSet {
        require(options.isNull("fetchHosts") || options.optJSONArray("fetchHosts") != null)
        val list = options.optJSONArray("fetchHosts") ?: return@buildSet
        require(list.length() <= 16)
        for (index in 0 until list.length()) {
            val host = list.getString(index).lowercase()
            val target = requireNotNull(networkOrigin(host, "https"))
            require(host == target.host || host == target.originKey().substringAfter("://") ||
                host.removeSuffix("/") == target.originKey())
            add(web.url(target.toString()).originKey())
        }
    }

    val allowed = fetchOrigins + origin.originKey()

    fun request(data: JSONObject, agent: String, bridge: Boolean = true): Request {
        val url = web.url(data.getString("url"))
        val origins = if (bridge) fetchOrigins else allowed
        if (url.originKey() !in origins || url.fragment != null || origin.isHttps && !url.isHttps) denyPlugin("网页请求超出允许范围")
        val method = (data.opt("method") as? String ?: "GET").uppercase()
        val body = data.opt("body") as? String
        require(method == "GET" || method == "POST" || !bridge && method == "HEAD")
        val content = if (method == "POST") body.orEmpty().toRequestBody() else null
        val request = Request.Builder().url(url).method(method, content)
            .header("Origin", origin.originKey()).header("Referer", origin.originKey() + "/")
            .header("User-Agent", this.agent(data) ?: agent)
        data.optJSONObject("headers")?.let { fields ->
            require(fields.length() <= 64)
            for (key in fields.keys()) {
                val name = key.toString().lowercase()
                if (name in setOf("content-type", "accept", "accept-language") ||
                    name.startsWith("x-") && !name.startsWith("x-forwarded") && name != "x-http-method-override")
                    request.header(name, fields.getString(key.toString()))
            }
        }
        return request.build()
    }
}

/** The private WebView profile is the only cookie jar. No routing to ordinary plugin sessions. */
internal class PluginPageTransport(
    private val policy: PluginPagePolicy, private val jar: CookieManager, private val agent: String,
    private val current: () -> Unit,
    observed: MutableSet<HttpUrl>,
) {
    private val network = WebLoginTransport(policy.web, jar, ::check, observed)
    private val closed = AtomicBoolean()

    fun stop() {
        closed.set(true)
        network.stop()
    }

    private fun check() {
        if (closed.get()) throw PluginFailure("cancelled", "登录网页已关闭")
        current()
    }

    // Only the programmable page uses the host transport. It cannot navigate or submit forms.
    fun resource(request: WebResourceRequest): WebResourceResponse = try {
        check()
        require(request.method in setOf("GET", "HEAD"))
        val target = policy.web.url(request.url.toString())
        require(!policy.origin.isHttps || target.isHttps)
        val builder = Request.Builder().url(target).method(request.method, null)
            .header("User-Agent", agent).header("Referer", policy.origin.originKey() + "/")
        request.requestHeaders.forEach { (key, value) ->
            if (key.lowercase() in setOf("accept", "accept-language", "origin")) builder.header(key, value)
        }
        network.execute(builder.build(), cookies = target.originKey() == policy.origin.originKey()) {
            it.webPageResponse()
        }
    } catch (_: Exception) {
        WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
    }

    fun fetch(data: JSONObject, bridge: Boolean): JSONObject {
        check()
        val request = policy.request(data, agent, bridge)
        // Return a redirect response to the bridge without sending a second request.
        return network.execute(request, followRedirects = !bridge) { response ->
            response.pageResult().also { check() }
        }
    }

    fun cookies(): JSONArray {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO))
            throw PluginFailure("unsupported", "请更新 Android System WebView 后重试")
        val rows = JSONArray()
        val seen = mutableSetOf<Triple<String, String, String>>()
        for (url in network.observed + policy.origin) {
            current()
            val fields = CookieManagerCompat.getCookieInfo(jar, url.toString())
            for (field in fields) {
                val cookie = Cookie.parse(url, field) ?: continue
                if (seen.add(Triple(cookie.name, cookie.domain, cookie.path)) && policy.web.exportable(url, cookie))
                    rows.put(JSONObject().put("name", cookie.name).put("value", cookie.value)
                        .put("domain", cookie.domain).put("path", cookie.path))
            }
        }
        return rows
    }
}

internal fun Response.pageResult(): JSONObject {
    val fields = JSONObject()
    for (name in headers.names()) {
        val key = name.lowercase()
        if (key != "set-cookie" && key != "set-cookie2") fields.put(key, headers.values(name).joinToString(", "))
    }
    val text = body?.source()?.let {
        require(!it.request(1_048_577))
        it.readUtf8()
    }.orEmpty()
    return JSONObject().put("status", code).put("url", request.url.toString())
        .put("headers", fields).put("body", text)
}
