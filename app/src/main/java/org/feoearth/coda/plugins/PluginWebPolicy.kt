// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

internal class PluginWebPolicy(
    private val hosts: Set<String>, options: JSONObject, private val reserved: List<ServiceSpec> = emptyList(),
    private val interactive: Boolean = false, private val grants: PluginGrants? = null,
    val login: LoginDestination? = if (interactive) null else LoginDestination(options),
) {
    fun url(raw: String): HttpUrl {
        // A native session may navigate to other identity providers. Only an explicitly
        // allowed origin may seed cookies or supply a non-OAuth result to a script.
        if (!interactive) {
            val target = browserUrl(raw)
            val rule = grant(target)
            if (rule?.publicAccess == false || rule?.localIp != null ||
                !(rule?.publicAccess == true || target.port == 443 && hosts.coversHost(target.host)) ||
                reserved.any { it.reserves(target) }) denyPlugin("登录结果地址未获授权")
            return target
        }
        val url = try {
            PluginNetworkPolicy.url(raw, hosts::coversHost, hosts, grants).also {
                if (!it.isHttps && grant(it)?.credentials != true) {
                    NetworkEvents.record(NetworkIssue.Credentials, NetworkStage.Web)
                    NetworkRequests.blocked(grants, raw)
                    denyPlugin("网页登录需要单独授权明文凭证")
                }
            }
        } catch (e: PluginFailure) {
            if (e.code != "permission-denied" || networkOrigin(raw) == null) throw e
            denyPlugin("登录地址未获授权，请在插件网络权限中添加该地址")
        }
        if (reserved.any { it.reserves(url) }) denyPlugin("签名请求不能从网页发送")
        return url
    }

    fun grant(url: HttpUrl) = grants?.addresses?.entry(url)

    // A parent-domain cookie may be necessary inside the isolated browser. Only
    // export domains explicitly available to this plugin, never the whole jar.
    fun exportable(url: HttpUrl, cookie: Cookie): Boolean = cookie.matches(url) &&
        (cookie.domain == url.host || hosts.coversHost(cookie.domain) &&
            grant(url.newBuilder().host(cookie.domain).build())?.publicAccess != false)

    val initial = url(options.getString("url"))

    val finishCookies = login?.finishCookies.orEmpty()
    val callback = login?.callback ?: WebSessionCallback(initial, emptyList())
    private val prefixes = login?.declarations.orEmpty().filterNot(callback::declared).map(::url)
    val confirmButton = login?.confirmButton == true

    fun reached(target: HttpUrl) = prefixes.any {
        it.scheme == target.scheme && it.host == target.host && it.port == target.port &&
            target.encodedPath.startsWith(it.encodedPath) &&
            (it.encodedQuery == null || target.encodedQuery?.startsWith(it.encodedQuery!!) == true) &&
            (it.encodedFragment == null || target.encodedFragment?.startsWith(it.encodedFragment!!) == true)
    }

    val seeds = options.optJSONArray("cookies")?.let { array ->
        require(array.length() <= 128)
        List(array.length()) { i ->
            val item = array.getJSONObject(i)
            val domain = item.optString("domain", initial.host).trimStart('.').lowercase()
            val target = url(initial.newBuilder().host(domain).encodedPath("/").query(null).fragment(null).build().toString())
            val cookie = Cookie.Builder().domain(domain).name(item.getString("name"))
                .value(item.getString("value")).path(item.optString("path", "/")).apply { if (target.isHttps) secure() }.build()
            require((target.host == initial.host || initial.host.endsWith(".$domain")) && target.host == domain && cookie.name.isNotEmpty() && cookie.name.none { it <= ' ' || it in ";=," })
            require(cookie.toString().length <= 4096 &&
                (cookie.value + cookie.path).none { it.code < 32 || it.code == 127 || it == ';' })
            target to cookie
        }
    }.orEmpty()
}
