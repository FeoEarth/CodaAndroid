// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Cookie
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject

/**
 * The backing store is bound to one plugin and login scope. Never use Android's WebView jar
 * or the application's HTTP client. Reload under the lock so parallel responses merge.
 */
internal class PluginCookies(
    private val read: () -> JSONArray,
    private val write: (JSONArray) -> Unit,
    private val allowed: (String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var cached: MutableList<Cookie>? = null

    @Synchronized
    fun call(method: String, args: JSONArray): Any? {
        val all = snapshot()
        val mutated = when (method) {
            "cookies.list" -> {
                val domain = (args.opt(0) as? String)?.let(::domain)
                val visible = all.filter {
                    domain == null || it.domain == domain || it.domain.endsWith(".$domain") || domain.endsWith("." + it.domain)
                }
                return JSONArray().also { result -> visible.forEach { result.put(json(it, false)) } }
            }
            "cookies.set" -> {
                val input = args.getJSONObject(0)
                val host = domain(input.getString("domain"))
                val cookie = Cookie.Builder().name(input.getString("name")).value(input.opt("value")?.toString().orEmpty())
                    .domain(host).path(input.optString("path", "/")).apply {
                        if (!input.isNull("expires")) expiresAt(input.getLong("expires"))
                    }.build()
                require(cookie.name.isNotEmpty() && cookie.name.none { it <= ' ' || it in ";=," })
                require(cookie.value.none { it.code < 32 || it.code == 127 || it == ';' })
                put(all, cookie)
            }
            "cookies.remove" -> {
                val name = args.opt(0) as? String
                val domain = (args.opt(1) as? String)?.let(::domain)
                all.removeAll { (name == null || it.name == name) && (domain == null || it.domain == domain) }
            }
            else -> throw PluginFailure("unsupported", "不支持的 Cookie 操作")
        }
        if (mutated) save(all)
        return null
    }

    private fun domain(raw: String): String {
        val domain = raw.trim('.').lowercase()
        if (domain.isBlank() || !allowed(domain)) throw PluginFailure("permission-denied", "插件无权访问此域的 Cookie")
        return domain
    }

    @Synchronized
    fun header(url: HttpUrl): String? = snapshot().filter { it.matches(url) }
        .sortedByDescending { it.path.length }.joinToString("; ") { "${it.name}=${it.value}" }.ifEmpty { null }

    @Synchronized
    fun receive(url: HttpUrl, headers: List<String>) {
        if (headers.isEmpty()) return
        val all = snapshot()
        var mutated = false
        for (line in headers) {
            val cookie = Cookie.parse(url, line) ?: continue
            if (allowed(cookie.domain) && put(all, cookie)) mutated = true
        }
        if (mutated) save(all)
    }

    private fun put(all: MutableList<Cookie>, cookie: Cookie): Boolean {
        val existingIndex = all.indexOfFirst { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
        val existing = if (existingIndex >= 0) all[existingIndex] else null
        val alive = cookie.expiresAt > now() && cookie.toString().length <= 8192
        if (!alive) {
            return if (existingIndex >= 0) {
                all.removeAt(existingIndex)
                true
            } else false
        }
        if (existing != null &&
            existing.value == cookie.value &&
            existing.expiresAt == cookie.expiresAt &&
            existing.hostOnly == cookie.hostOnly &&
            existing.secure == cookie.secure &&
            existing.httpOnly == cookie.httpOnly
        ) {
            return false
        }
        if (existingIndex >= 0) all.removeAt(existingIndex)
        all.add(cookie)
        return true
    }

    private fun snapshot(): MutableList<Cookie> {
        val currentNow = now()
        cached?.let { list ->
            list.removeAll { !allowed(it.domain) || it.expiresAt <= currentNow }
            return list
        }
        val data = read()
        val result = mutableListOf<Cookie>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val host = item.opt("domain") as? String ?: continue
            if (!allowed(host)) continue
            // A single malformed persisted entry must not poison every subsequent
            // fetch. Never suppress a vault read error or broaden the domain.
            val cookie = try {
                Cookie.Builder().name(item.getString("name")).value(item.getString("value"))
                    .path(item.getString("path")).apply {
                        if (item.optBoolean("hostOnly")) hostOnlyDomain(host) else domain(host)
                        if (item.optBoolean("secure")) secure()
                        if (item.optBoolean("httpOnly")) httpOnly()
                        if (!item.isNull("expires")) expiresAt(item.getLong("expires"))
                    }.build()
            } catch (_: org.json.JSONException) {
                continue
            } catch (_: IllegalArgumentException) {
                continue
            }
            if (cookie.expiresAt > currentNow) result.add(cookie)
        }
        cached = result
        return result
    }

    private fun save(all: MutableList<Cookie>) {
        // Stay within the encrypted cookie section quota, evicting oldest entries first.
        var remaining = 500 * 1024
        val entries = mutableListOf<JSONObject>()
        val kept = mutableListOf<Cookie>()
        for (cookie in all.asReversed().take(256)) {
            val item = json(cookie, true)
            remaining -= item.toString().toByteArray().size + 1
            if (remaining < 0) break
            entries.add(item)
            kept.add(cookie)
        }
        try {
            write(JSONArray(entries.asReversed()))
            all.clear()
            all.addAll(kept.asReversed())
            cached = all
        } catch (error: Throwable) {
            cached = null
            throw error
        }
    }

    private fun json(cookie: Cookie, internal: Boolean) = JSONObject()
        .put("name", cookie.name).put("value", cookie.value).put("domain", cookie.domain).put("path", cookie.path)
        .apply {
            if (cookie.persistent) put("expires", cookie.expiresAt)
            if (internal) put("hostOnly", cookie.hostOnly).put("secure", cookie.secure).put("httpOnly", cookie.httpOnly)
        }
}
