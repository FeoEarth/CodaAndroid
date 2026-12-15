// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

internal data class PluginIndexEntry(
    val id: String,
    val name: String,
    val version: String,
    val description: String?,
    val author: String?,
    val url: String,
    val sha256: String?,
    val indexUrl: String?,
    val host: String? = null,
) {
    val compatible get() = runCatching { requirePluginHost(host) }.isSuccess
    fun json() = JSONObject().put("host", host).put("id", id).put("name", name).put("version", version)
        .put("description", description).put("author", author).put("url", url).put("sha256", sha256)

    companion object {
        fun parse(row: JSONObject, indexUrl: String?): PluginIndexEntry {
            val id = row.pluginString("id").also(::validatePluginId)
            val version = row.pluginString("version").also(::validatePluginVersion)
            val url = lxHttpsUrl(row.pluginString("url")).toASCIIString()
            val hash = row.pluginOptional("sha256")?.lowercase()
            require(hash == null || pluginHashPattern.matches(hash)) { "插件 $id 的 SHA-256 无效" }
            return PluginIndexEntry(
                id, row.pluginString("name"), version, row.pluginOptional("description"), row.pluginOptional("author"),
                url, hash, indexUrl, row.pluginOptional("host"),
            )
        }
    }
}

internal val pluginHashPattern = Regex("[0-9a-f]{64}")

internal data class PluginIndex(
    val url: String,
    val name: String,
    val entries: List<PluginIndexEntry>,
    val fetchedAt: Long,
) {
    fun json() = JSONObject().put("url", url).put("name", name).put("fetchedAt", fetchedAt)
        .put("plugins", JSONArray(entries.map { it.json() }))

    companion object {
        fun parse(url: String, json: JSONObject, fetchedAt: Long = System.currentTimeMillis()): PluginIndex {
            val fallback = if (url.startsWith("local:")) url.removePrefix("local:") else lxHttpsUrl(url).host
            val name = json.pluginOptional("name")?.takeIf { it.isNotBlank() } ?: fallback
            val rows = json.getJSONArray("plugins")
            require(rows.length() <= 2048) { "插件源条目过多" }
            val seen = mutableSetOf<String>()
            val entries = List(rows.length()) {
                val entry = PluginIndexEntry.parse(rows.getJSONObject(it), url)
                require(seen.add(entry.id)) { "插件源中 id 重复：${entry.id}" }
                entry
            }
            return PluginIndex(url, name, entries, fetchedAt)
        }
    }
}

/** Key by index URL, never by plugin id. Two subscriptions can independently offer the same id. */
internal class PluginSubscriptions(private val folder: File) {
    private val saved by lazy {
        val result = linkedMapOf<String, PluginIndex>()
        folder.listFiles().orEmpty().filter { it.extension == "json" }.sortedBy { it.name }.forEach { file ->
            require(file.length() <= PLUGIN_DOCUMENT_LIMIT * 2) { "插件源缓存超出限制" }
            val row = pluginDocument(file.readText())
            val index = PluginIndex.parse(row.pluginString("url"), row, row.getLong("fetchedAt"))
            require(file == target(index.url)) { "插件源缓存错误" }
            result[index.url] = index
        }
        result
    }

    @Synchronized
    fun list() = saved.values.sortedBy { it.fetchedAt }

    @Synchronized
    fun save(index: PluginIndex, replacing: PluginIndex? = null) {
        if (replacing != null) require(saved[index.url] === replacing) { "插件源已变更，请重新选择" }
        require(index.url in saved || saved.size < 64) { "最多订阅 64 个插件源" }
        require(folder.isDirectory || folder.mkdirs()) { "无法写入插件源" }
        val file = target(index.url)
        val payload = index.json().toString().toByteArray()
        val bytes = folder.listFiles().orEmpty().filter { it != file && it.extension == "json" }.sumOf { it.length() }
        require(payload.size <= PLUGIN_DOCUMENT_LIMIT * 2 && bytes + payload.size <= 8 * PLUGIN_DOCUMENT_LIMIT) {
            "插件源缓存超出限制"
        }
        val tmp = File.createTempFile("index", ".tmp", folder)
        try {
            tmp.outputStream().use { it.write(payload); it.fd.sync() }
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE)
            saved[index.url] = index
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun remove(url: String) {
        if (url !in saved) return
        Files.deleteIfExists(target(url).toPath())
        saved.remove(url)
    }

    private fun target(url: String) = File(folder, Hashing.sha256Hex(url) + ".json")
}
