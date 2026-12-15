// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal const val CODA_PLUGIN_HOST_VERSION = "0.1.8"
internal const val CODA_PLUGIN_FORMAT = 1

internal const val MAX_PLATFORM_GLYPH_LENGTH = 8192

internal data class PluginMark(val image: String?, val glyph: String?, val palette: List<String>)

internal data class PluginDeclaration(
    val id: String,
    val name: String,
    val requires: Set<String>,
    val shortName: String?,
    val enableNotice: String?,
    val mark: PluginMark?,
    val names: Set<String> = emptySet(),
)

/** The decoded view is localized. Keep the original translations for persistence and the JS host. */
@ConsistentCopyVisibility
internal data class PluginManifest private constructor(
    val id: String,
    val name: String,
    val version: String,
    val main: String,
    val permissions: Set<String>,
    val hosts: Set<String>,
    val sources: List<PluginDeclaration>,
    val author: String?,
    val description: String?,
    val updateURL: String?,
    val host: String?,
    val secrets: Set<String>,
    val locales: String?,
    val assets: String?,
    val repository: String?,
    val bugs: String?,
    private val document: String,
    val extensions: PluginExtensions = PluginExtensions(),
) {
    val services get() = extensions.services

    fun inspectEntry(text: String) = copy(extensions = PluginExtensions.inspect(this, text))

    fun toJson() = JSONObject(document)

    fun allowsHost(host: String): Boolean = hosts.any { pattern ->
        val base = pattern.removePrefix("*.")
        pattern == "*" || host.equals(base, true) || (pattern.startsWith("*.") && host.endsWith(".$base", true))
    }

    companion object {
        private val supported = setOf(
            "search@1", "songs@1", "playback.audio@1", "reports@1", "lyrics@1", "auth@1",
            "library@1", "catalog@1", "recommendations@1", "explore@1", "mutations@1", "covers@1",
            "coda.home@1", "coda.charts@1", "coda.browse@1", "coda.comments@1", "coda.cloud@1",
            "coda.stats@1", "coda.settingsSync@1",
        )
        private val allowedPermissions = setOf("net", "storage", "secrets", "ui.web", "files.pick")
        private val sourceId = Regex("[a-z0-9._-]{1,64}")
        private val domainLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")

        fun parse(json: JSONObject, hostVersion: String = CODA_PLUGIN_HOST_VERSION): PluginManifest {
            require(json.opt("coda") == CODA_PLUGIN_FORMAT) { "插件格式版本不受支持" }
            val id = json.pluginString("id").also(::validatePluginId)
            val version = json.pluginString("version").also(::parsePluginVersion)
            val main = json.pluginString("main")
            require(main.endsWith(".js") && ".." !in main && safePluginPath(main)) { "插件入口文件无效" }
            val host = json.pluginOptional("host")
            requirePluginHost(host, hostVersion)
            val permissions = json.strings("permissions").toSet()
            permissions.forEach { require(it in allowedPermissions) { "未知的权限：$it" } }
            val hosts = json.strings("hosts").mapNotNull { raw ->
                val pattern = raw.lowercase(Locale.ROOT)
                when {
                    pattern == "*" -> pattern
                    pattern.isOriginDeclaration() -> {
                        require(networkOrigin(pattern, "https") != null &&
                            pattern.substringAfter("://").removeSuffix("/").none { it in "/?#" }) { "插件网络地址无效" }
                        null // exact declarations must not grant the whole host
                    }
                    pattern.startsWith("*.") -> {
                        require(SourceAddresses.validHost(pattern.drop(2)) && SourceAddresses.literal(pattern.drop(2)) == null)
                        pattern
                    }
                    else -> {
                        require(pattern.none { it in "/?#" })
                        val host = networkOrigin(pattern, "https")?.host
                        require(host != null || pattern.length <= 253 && pattern.split('.').all(domainLabel::matches)) {
                            "插件网络地址无效"
                        }
                        host ?: pattern // historical unreachable host names confer no network access
                    }
                }
            }.toSet()
            val declarations = json.getJSONArray("sources")
            require(declarations.length() > 0) { "插件没有声明任何平台或音源" }
            val seen = mutableSetOf<String>()
            val sources = List(declarations.length()) { index ->
                val row = declarations.getJSONObject(index)
                val source = row.pluginString("id")
                require(sourceId.matches(source) && source !in setOf(".", "..", "local", "collection", "file", "content", "media", "http", "https", "unknown")) { "平台 id 无效：$source" }
                require(seen.add(source)) { "平台 id 重复：$source" }
                val requires = row.getJSONArray("requires").strictStrings().toSet()
                requires.forEach { require(it in supported) { "当前版本的 Coda 不支持能力 $it" } }
                val mark = row.optJSONObject("mark")?.let { mark ->
                    // An invalid optional drawing should not prevent using the source.
                    val glyph = (mark.opt("glyph") as? String)?.takeIf { it.length <= MAX_PLATFORM_GLYPH_LENGTH }
                    val palette = mark.optJSONArray("palette")?.takeIf { it.length() == 4 }?.let { colors ->
                        List(4) { colors.opt(it) as? String ?: "" }.takeIf { it.all(rgb::matches) }
                    }
                    val image = (mark.opt("image") as? String)?.takeIf(::safePluginPath)
                    PluginMark(image, glyph?.trim()?.ifEmpty { null }, palette.orEmpty())
                }
                PluginDeclaration(
                    source, row.localizedName(), requires,
                    row.localized("shortName"), row.localized("enableNotice"), mark,
                    row.platformNames() + if (declarations.length() == 1) json.platformNames() else emptySet(),
                )
            }
            val update = json.pluginOptional("updateURL")?.also { lxHttpsUrl(it) }
            val manifest = PluginManifest(
                id, json.localizedName(), version, main, permissions, hosts, sources, json.pluginOptional("author"),
                json.localized("description"), update, host, json.strings("secrets").toSet(), json.path("locales"),
                json.path("assets"), json.pluginOptional("repository"), json.pluginOptional("bugs"), json.toString(),
            )
            val extensions = PluginExtensions.declared(manifest, json)
            return manifest.copy(extensions = extensions.copy(network = NetworkTargets.inspect(json, "", extensions.services)))
        }
    }
}

internal fun validatePluginId(id: String) {
    require(id.matches(Regex("[a-z0-9-]{1,64}"))) { "插件 id 无效：$id" }
}

internal fun safePluginPath(path: String): Boolean =
    path.length in 1..4096 && path.none { it.isISOControl() || it == '\\' || it == ':' } &&
        path.split('/').all { it.isNotEmpty() && !it.startsWith('.') }

private fun JSONObject.path(key: String): String? = pluginOptional(key)?.also {
    require(safePluginPath(it)) { "插件包含不安全的路径：$key" }
}

internal fun JSONObject.pluginString(key: String): String =
    (opt(key) as? String)?.takeIf { it.isNotBlank() } ?: error("缺少或无效的插件字段：$key")

internal fun JSONObject.pluginOptional(key: String): String? =
    if (isNull(key)) null else opt(key) as? String ?: error("插件字段类型无效：$key")

private val rgb = Regex("#[0-9a-fA-F]{6}")

private fun JSONArray.strictStrings(): List<String> = List(length()) { opt(it) as? String ?: error("插件字段应为字符串") }

private fun JSONObject.strings(key: String): List<String> =
    if (isNull(key)) emptyList() else getJSONArray(key).strictStrings()

// Retain other locales for brand recognition and legacy account placeholders after a language change.
private fun JSONObject.platformNames() = buildSet {
    for (key in listOf("name", "shortName", "englishName", "nameEn")) {
        when (val field = opt(key)) {
            is String -> add(field.trim())
            is JSONObject -> field.keys().asSequence().take(64).forEach {
                (field.opt(it) as? String)?.let { name -> add(name.trim()) }
            }
        }
    }
    remove("")
}

private fun JSONObject.localizedName(): String =
    localized("name")?.takeIf { it.isNotBlank() } ?: error("缺少插件或平台名称")

private fun JSONObject.localized(key: String): String? {
    val values = opt(key) as? JSONObject ?: return pluginOptional(key)
    val languages = values.keys().asSequence().map { it.toString() }.sorted().toList()
    require(languages.all { values.opt(it) is String }) { "多语言文本类型无效：$key" }
    val locale = Locale.getDefault()
    val language = languages.firstOrNull { it == locale.toLanguageTag() }
        ?: languages.firstOrNull { it.substringBefore('-') == locale.language }
        ?: languages.firstOrNull { it == "" || it == "zh-Hans" }
        ?: languages.firstOrNull()
    return language?.let { values.getString(it) }
}

/** Coda compares one to three numeric components, ignoring a prerelease suffix. */
private data class PluginVersion(val major: Long, val minor: Long, val patch: Long) : Comparable<PluginVersion> {
    override fun compareTo(other: PluginVersion) = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })
}

private fun parsePluginVersion(text: String): PluginVersion {
    val parts = text.trim().substringBefore('-').split('.', limit = 4)
    require(parts.size <= 3 && parts.all { part -> part.isNotEmpty() && part.all { it in '0'..'9' } && part.toLongOrNull() != null }) {
        "版本号无效：$text"
    }
    return PluginVersion(parts.first().toLong(), parts.getOrNull(1)?.toLong() ?: 0, parts.getOrNull(2)?.toLong() ?: 0)
}

internal fun validatePluginVersion(text: String) { parsePluginVersion(text) }

internal fun isNewerPluginVersion(offered: String, installed: String): Boolean =
    parsePluginVersion(offered) > parsePluginVersion(installed)

internal fun requirePluginHost(range: String?, version: String = CODA_PLUGIN_HOST_VERSION) {
    if (range != null && !acceptsVersion(version, range)) {
        NetworkEvents.record(NetworkIssue.Host, NetworkStage.Install)
        throw IllegalArgumentException("插件宿主版本不兼容，需要 Coda $range，当前 $version")
    }
}

private fun acceptsVersion(version: String, range: String): Boolean {
    val current = parsePluginVersion(version)
    return range.split(' ').all { term ->
        if (term.isEmpty() || term == "*") return@all true
        val operator = listOf(">=", "<=", ">", "<", "=").firstOrNull { term.startsWith(it) }.orEmpty()
        val bound = parsePluginVersion(term.removePrefix(operator))
        when (operator) {
            ">=" -> current >= bound
            "<=" -> current <= bound
            ">" -> current > bound
            "<" -> current < bound
            else -> current == bound
        }
    }
}
