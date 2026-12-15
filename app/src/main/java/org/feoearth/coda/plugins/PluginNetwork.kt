// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Called on bridge workers, never on the JS thread. Each activation owns its HTTP calls and jar. */
internal class PluginNetwork(
    val access: PluginAccess,
    private val authenticating: Boolean = false,
    client: (HttpUrl, RequestBody?, () -> Unit) -> okhttp3.OkHttpClient = { url, body, check ->
        PluginNetworkPolicy.clientFor(url, body, access.grants.addresses.entry(url), check)
    },
) {
    // This IO worker owns just one fetch. Never apply its temporary permission to the
    // activation, subsequent script calls, cookie APIs, media or unrelated workers.
    private class Temporary(val snapshot: PluginGrants, val approved: PluginGrants)
    private val temporary = ThreadLocal<Temporary>()
    private val cookies = PluginCookies(access::readCookies, access::writeCookies, ::cookieHost)
    private val http = PluginHttp(cookies, ::url, access::check, { access.grants.addresses.entry(it)?.localIp != null }, { request, extraBody ->
        if (!request.url.isHttps) {
            url(request.url.toString())
            try {
                request.requireCleartextConsent(access.grants.addresses.entry(request.url),
                    authenticating || extraBody || access.account != null || access.credentials.isNotEmpty())
            } catch (failure: PluginFailure) {
                NetworkRequests.blocked(access.grants, request.url.originKey())
                throw failure
            }
        }
    }, client)

    fun cancel() = http.cancel()

    fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? =
        call(method, args, null, progress)

    fun call(method: String, args: JSONArray, trace: PluginRequestTrace?, progress: (Long, Long) -> Unit): Any? {
        try {
            access.check()
            access.requirePermission("net")
            return when (method) {
                "cookies.list", "cookies.set", "cookies.remove" -> cookies.call(method, args)
                "net.fetch", "net.upload" -> fetch(args, method == "net.upload", trace, progress)
                else -> throw PluginFailure("unsupported", "不支持的插件网络操作")
            }.also { access.check() }
        } catch (error: PluginFailure) {
            throw error
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw PluginFailure("cancelled", "插件请求已取消")
        } catch (e: org.json.JSONException) {
            trace?.failed(e)
            throw PluginFailure("invalid-argument", "插件网络参数无效")
        } catch (e: IllegalArgumentException) {
            trace?.failed(e)
            throw PluginFailure("invalid-argument", "插件网络参数无效")
        } catch (e: Exception) {
            trace?.failed(e)
            // Exception messages from HTTP, parsers and storage can include URLs and credentials.
            throw PluginFailure("host-error", "插件宿主未能处理请求")
        }
    }

    private fun url(raw: String): HttpUrl {
        val current = access.grants
        return authorized(raw, temporary.get()?.takeIf { it.snapshot === current }?.approved ?: current)
    }

    private fun authorized(raw: String, grants: PluginGrants) = PluginNetworkPolicy.url(
        raw, access::allowsHost, access.hosts, grants = grants,
    ).also { target ->
        if (access.manifest.services.any { it.reserves(target) }) denyPlugin("签名请求不能通过普通网络或重定向发送")
    }

    private fun cookieHost(host: String): Boolean = try {
        authorized(HttpUrl.Builder().scheme("https").host(host).build().toString(), access.grants).host == host
    } catch (_: Exception) { false }

    private fun reviewRequest(options: JSONObject, raw: String, post: Boolean) {
        val action = RuntimeAccess.operation.get() ?: return
        val target = parseNetworkAddress(raw) ?: return
        if (post && !target.isHttps || access.manifest.services.any { it.reserves(target) } ||
            target.originKey() in access.manifest.extensions.network.local) return
        val grants = access.grants
        val existing = grants.addresses.entry(target)
        // A host explicitly switched off in the editor stays off.
        if (access.manifest.allowsHost(target.host) && !access.allowsHost(target.host) &&
            existing?.publicAccess != true) return
        val allowed = existing?.publicAccess == true || access.allowsHost(target.host) &&
            (SourceAddresses.literal(target.host) == null || target.host in access.hosts)
        val proposed = runtimeAddress(target, existing, allowed,
            NetworkSettings.current.allowsHttp(existing?.cleartext == true, allowed)) ?: return
        if (!target.isHttps) {
            val sensitive = authenticating || access.account != null || access.credentials.isNotEmpty() ||
                options.optBoolean("cookies", true) && cookies.header(target) != null
            try {
                requestBuilder(options, target).build().requireCleartextConsent(existing, sensitive)
            } catch (failure: PluginFailure) {
                NetworkRequests.blocked(grants, target.originKey())
                throw failure
            }
        }
        val once = access.reviewAddress(action, existing, proposed, post) ?: return
        temporary.set(Temporary(grants, grants.copy(addresses = grants.addresses.changed(once))))
    }

    private fun fetch(args: JSONArray, upload: Boolean, trace: PluginRequestTrace?, progress: (Long, Long) -> Unit): JSONObject {
        try {
            return fetchOnce(args, upload, trace, progress)
        } finally {
            temporary.remove()
        }
    }

    private fun fetchOnce(args: JSONArray, upload: Boolean, trace: PluginRequestTrace?, progress: (Long, Long) -> Unit): JSONObject {
        val options = args.getJSONObject(0)
        val raw = options.getString("url")
        val timeout = options.optLong("timeout", 0).takeIf { it > 0 }
            ?.coerceAtMost(if (upload) 1_800_000L else 60_000L) ?: if (upload) 1_800_000L else 20_000L
        val bytes = if (upload || args.isNull(1)) null else Base64.getDecoder().decode(args.getString(1))
        val spec = access.manifest.services.firstOrNull { raw == it.route.toString() }
        if (spec != null) {
            require(!upload && bytes != null)
            trace?.serviceId = spec.id
            trace?.stage = "签名服务授权"
            try {
                return PluginSignerRoute.exchange(access, spec, options, bytes, timeout, trace) { request, remaining ->
                    http.execute(request, null, false, "error", remaining, service = spec, trace = trace)
                }
            } catch (failure: PluginFailure) {
                NetworkEvents.signing(failure, trace?.status)
                throw failure
            }
        }
        var verb = options.getString("method").uppercase()
        val target = try {
            // At this point no Call has been constructed or dispatched. This is the only
            // consent point, never a redirect, failure handler, upload or signing exchange.
            if (!upload && (verb == "POST" || bytes == null && (verb == "GET" || verb == "HEAD")))
                reviewRequest(options, raw, post = verb == "POST")
            url(raw)
        } catch (failure: PluginFailure) {
            // Never record a raw URL, parameters or a user-supplied header.
            if (failure.code == "permission-denied") raw.toHttpUrlOrNull()?.let { trace?.blocked(it) }
            throw failure
        }
        trace?.target(target)
        require(verb in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"))
        val body: RequestBody? = when {
            upload -> {
                access.requirePermission("files.pick")
                if (verb == "GET") verb = "POST"
                PluginUpload(access.file(options.getString("file")), options.optLong("offset", 0),
                    options.optLong("length", -1), http::check, progress)
            }
            bytes != null -> bytes.toRequestBody()
            verb in setOf("POST", "PUT", "PATCH") -> ByteArray(0).toRequestBody()
            else -> null
        }
        val request = requestBuilder(options, target).method(verb, if (verb == "GET") null else body).build()
        return http.execute(request, body.takeIf { verb == "GET" }, options.optBoolean("cookies", true),
            options.optString("redirect", "follow"), timeout, trace = trace)
    }

    private fun requestBuilder(options: JSONObject, target: HttpUrl): Request.Builder {
        val builder = Request.Builder().url(target)
            .header("User-Agent", options.opt("userAgent") as? String ?: DEFAULT_AGENT)
        options.optJSONObject("headers")?.let { headers ->
            for (item in headers.keys()) {
                val key = item as String
                if (!scriptHeaderAllowed(key)) continue
                builder.header(key, headers.getString(key))
            }
        }
        return builder
    }

    private companion object {
        const val DEFAULT_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
    }
}
