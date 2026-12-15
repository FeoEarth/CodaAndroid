// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** These descriptions reserve dispatch routes. They never grant access to a network or an account. */
internal data class ServiceSpec(
    val id: String, val source: String, val protocol: String, val route: HttpUrl, val target: HttpUrl,
    val preset: String? = null,
) {
    val description get() = "$id · $source · $protocol\nPOST $route → $target" + (preset?.let { "\n插件建议地址 $it" } ?: "")

    fun reserves(url: HttpUrl) = url.host == route.host && url.port == route.port &&
        url.scheme == route.scheme && url.pathSegments == route.pathSegments
}

internal fun signerEndpoint(raw: String): HttpUrl? {
    val text = raw.trim()
    if (text.length !in 1..1024 || text.any { it.code !in 33..126 || it == '\\' }) return null
    val url = text.toHttpUrlOrNull() ?: return null
    if (!url.isHttps || url.query != null || url.fragment != null || url.toString() != text &&
        !(url.encodedPath == "/" && url.toString() == "$text/")) return null
    return runCatching { PluginNetworkPolicy.url(text, { it == url.host }, setOf(url.host)) }.getOrNull()
}

internal data class PluginExtensions(
    val services: List<ServiceSpec> = emptyList(),
    val preview: String? = null,
    val append: String? = null,
    val interactiveLogin: Boolean = false,
    val network: NetworkTargets = NetworkTargets(),
) {
    companion object {
        fun declared(manifest: PluginManifest, json: JSONObject): PluginExtensions {
            val android = if (json.has("android")) json.getJSONObject("android") else return PluginExtensions()
            val interactive = android.opt("interactiveLogin") == true
            if (!android.has("services")) return PluginExtensions(interactiveLogin = interactive)
            val rows = android.getJSONArray("services")
            require(rows.length() <= 16) { "签名服务过多" }
            val specs = List(rows.length()) { index ->
                val row = rows.getJSONObject(index)
                val spec = ServiceSpec(row.pluginString("id").also(::validatePluginId), row.pluginString("source"),
                    row.pluginString("protocol"), route(row.pluginString("route")), target(row.pluginString("target")),
                    row.pluginOptional("endpoint")?.let { target(it).toString() })
                checkSpec(manifest, spec)
                spec
            }
            require(specs.map { it.id }.distinct().size == specs.size &&
                specs.all { a -> specs.count { it.reserves(a.route) } == 1 }) { "重复的签名服务或请求地址" }
            return PluginExtensions(specs, interactiveLogin = interactive)
        }

        private fun route(text: String): HttpUrl {
            val url = text.takeIf { it.length <= 1024 }?.toHttpUrlOrNull()
            require(url != null && url.toString() == text && url.username.isEmpty() && url.password.isEmpty() &&
                url.fragment == null && url.query == null && '%' !in url.encodedPath) { "签名请求地址无效" }
            return url
        }

        private fun target(text: String) = requireNotNull(signerEndpoint(text)) { "需要完整的公网 HTTPS 地址" }

        private fun checkSpec(m: PluginManifest, s: ServiceSpec) {
            require(s.protocol == "sodam@1" || s.protocol == "http-signature@1") { "不支持该签名服务协议" }
            require("net" in m.permissions && m.sources.any { it.id == s.source } &&
                m.allowsHost(s.route.host) && m.allowsHost(s.target.host) &&
                !s.reserves(s.target) && (s.protocol != "sodam@1" || s.target.encodedPath == "/")) {
                "签名请求与声明的来源、域名或协议不符"
            }
        }

        private val binding = Regex("""\b([A-Za-z_][A-Za-z_0-9]{0,63})\s{0,24}\+\s{0,24}[A-Za-z_][A-Za-z_0-9]{0,63}\s{0,24}\+\s{0,24}['"]\?['"]""")
        private val dispatch = Regex("""\bcoda\.net\.fetch\(\s{0,24}([A-Za-z_][A-Za-z_0-9]{0,63})\s{0,24},""")
        private val literal = Regex("""\b(?:const|let|var)\s{1,32}([A-Za-z_][A-Za-z_0-9]{0,63})\s{0,32}=\s{0,32}['"](https?://[^'"\s]{1,1024})['"]""")
        // v1 entry points without extension metadata. Infer only bounded, unambiguous hints from
        // the verified entry. A script can forge these hints, never consent or an outbound endpoint.
        fun inspect(m: PluginManifest, script: String): PluginExtensions {
            val network = NetworkTargets.inspect(m.toJson(), script, m.services)
            val interactive = m.extensions.interactiveLogin || "coda.ui.openPage" in script
            val source = m.sources.singleOrNull() ?: return m.extensions.copy(interactiveLogin = interactive, network = network)
            val preview = "playback.audio@1" in source.requires && "item.data.preview" in script &&
                "previewUrl" in script && "url: preview" in script && "durationMs: 30000" in script
            val append = "mutations@1" in source.requires && "/playlist/media/" in script &&
                "'append'" in script && "'delete'" in script
            val inferred = if (m.services.isEmpty() && listOf("x-helios", "x-medusa", "ts_ms", "/luna/pc/")
                    .all { it in script }) runCatching {
                // Bind only an unambiguous literal dispatch and origin. No variable name is part of the protocol.
                val fields = literal.findAll(script).take(64).map { it.groupValues }.toList()
                val urls = binding.findAll(script).take(128).map { it.groupValues[1] }.toSet()
                val calls = dispatch.findAll(script).take(128).map { it.groupValues[1] }.toSet()
                val signer = route(fields.single { it[1] in calls && it[2].endsWith("/sign") }[2])
                val pc = target(fields.single { it[1] in urls && it[2].startsWith("https://") }[2])
                ServiceSpec("signer", source.id, "sodam@1", signer, pc).also { checkSpec(m, it) }
            }.getOrNull() else null
            return PluginExtensions(m.services + listOfNotNull(inferred), source.id.takeIf { preview },
                source.id.takeIf { append }, interactive, network)
        }
    }
}
