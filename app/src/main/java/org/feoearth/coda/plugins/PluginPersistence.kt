// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun JSONObject.pluginStringMap() =
    keys().asSequence().associateWith { getString(it) }

private fun JSONObject.strings(field: String): Set<String> {
    val items = getJSONArray(field)
    return (0 until items.length()).mapTo(linkedSetOf()) { items.getString(it) }
}

internal fun PluginRecord.encodeRecord(): JSONObject = JSONObject()
    .put("manifest", manifest.toJson()).put("digest", digest).put("signature", signedBy)
    .put("origin", origin).put("index", indexUrl).put("approved", approved)
    .put("syncedApproval", syncedApproval)
    .put("enabled", enabled).put("modes", JSONObject(modes.mapValues { it.value.name }))
    .put("installation", installation).put("state", dataId).put("revision", revision)
    .put("permissions", JSONArray(grants.permissions)).put("hosts", JSONArray(grants.hosts))
    .put("loginPage", grants.loginPage).put("dynamicMedia", grants.dynamicMedia)
    .put("networkAddresses", grants.addresses.encodeAddresses()).put("denied", JSONArray(grants.deniedFeatures))
    .put("services", JSONArray(services.values.map { it.encode() }))
    .put("selected", JSONObject(selected)).put("registration", registration)
    .put("previous", previous?.encodeRecord())
    .put("profiles", JSONArray(logins.map { login ->
        JSONObject().put("source", login.source).put("id", login.account).put("name", login.name)
            .put("avatar", login.avatar).put("credentials", login.credentials.value).put("membership", login.membership)
    }))

internal fun decodePluginRecord(
    doc: JSONObject, verified: ((String, String, String?) -> PluginManifest)? = null,
): PluginRecord = with(doc) {
    val raw = getJSONObject("manifest")
    val digest = getString("digest")
    val author = opt("signature") as? String
    // Reconstruct entry hints from authenticated bytes, including installations made by older hosts.
    // A damaged package must not prevent other plugins from loading or erase its profile.
    val manifest = verified?.let { runCatching { it(raw.getString("id"), digest, author) }.getOrNull() }
        ?: PluginManifest.parse(raw)
    val permissions = strings("permissions")
    val hosts = strings("hosts")
    fun optionalSet(key: String) = if (has(key)) strings(key) else emptySet()
    val addresses = if (has("networkAddresses")) getJSONArray("networkAddresses").readAddresses()
        else migratePluginAddresses(hosts, optionalSet("http"), optionalSet("mediaHttp"))
    val grants = PluginGrants(permissions, hosts, addresses, strings("denied"), optBoolean("loginPage", false),
        dynamicMedia = opt("dynamicMedia") == true)
    grants.validate(manifest)
    val profiles = getJSONArray("profiles").objects().map {
        PluginLogin(it.getString("source"), it.getString("id"), it.getString("name"),
            it.opt("avatar") as? String, PluginSecret(it.getString("credentials")), it.opt("membership") as? String)
    }
    val selected = getJSONObject("selected").pluginStringMap().filter { (source, id) ->
        profiles.any { it.source == source && it.account == id }
    }
    PluginRecord(manifest, digest, author, getString("origin"), opt("index") as? String,
        getBoolean("approved"), getBoolean("enabled"),
        getJSONObject("modes").pluginStringMap().mapValues { SourceMode.valueOf(it.value) }, grants,
        ServiceBinding.read(manifest, doc, profiles), getString("installation"), getString("state"), getLong("revision"),
        profiles, selected, getString("registration"), optJSONObject("previous")?.let { decodePluginRecord(it, verified) },
        opt("syncedApproval") as? Boolean)
}

/** Atomic manifest pointer, grants and sessions form one commit. Mutable JS state
 * lives under a separate random id per candidate, so activation cannot overwrite
 * the old application's data even on abrupt process death. */
internal class PluginPersistence(private val root: File, private val vault: PluginCipher) {
    private val states = File(root, "state")
    private val pointer = File(root, "installed")
    init { require(root.mkdirs() || root.isDirectory) }

    fun load(verified: ((String, String, String?) -> PluginManifest)? = null): List<PluginRecord> = read(pointer, "installed")?.getJSONArray("plugins")?.objects()
        ?.map { decodePluginRecord(it, verified) }.orEmpty()

    fun commit(records: List<PluginRecord>) {
        val doc = JSONObject().put("plugins", JSONArray(records.map { it.encodeRecord() }))
        write(pointer, "installed", doc)
    }

    fun state(record: PluginRecord, scope: String): PluginData {
        val dir = File(states, record.dataId)
        require(dir.isDirectory || dir.mkdirs())
        val name = Hashing.sha256Hex(scope)
        val file = File(dir, name)
        val key = "${record.installation}/${record.dataId}/$scope"
        return PluginData(read(file, key) ?: JSONObject()) { write(file, key, it) }
    }

    fun prune(records: List<PluginRecord>) {
        val keep = records.flatMap { listOfNotNull(it.dataId, it.previous?.dataId) }.toSet()
        states.listFiles().orEmpty().filter { it.name !in keep }.forEach { it.deleteRecursively() }
    }

    private fun read(file: File, scope: String): JSONObject? {
        val bytes = try { AtomicFile(file).readFully() } catch (_: java.io.FileNotFoundException) { return null }
        return vault.openPlugin(scope, bytes)
    }

    private fun write(file: File, scope: String, doc: JSONObject) {
        val ciphertext = vault.sealPlugin(scope, doc)
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            stream.write(ciphertext)
            atomic.finishWrite(stream)
        } catch (t: Throwable) {
            atomic.failWrite(stream)
            throw t
        }
        // AtomicFile may log a failed rename without throwing. Never discard
        // a rollback generation until the installation pointer is durable.
        if (file == pointer && !atomic.readFully().contentEquals(ciphertext))
            throw PluginFailure("storage", "保存插件状态失败，请检查可用空间")
    }
}

/** One encrypted document per login scope. No key supplied by a script becomes
 * a filesystem path, an Android preference name, or a keychain alias. */
internal class PluginData(initial: JSONObject, private val save: (JSONObject) -> Unit) {
    private var root = initial
    private var valid = true
    @Synchronized fun close() { valid = false }
    @Synchronized fun read(section: String): JSONObject =
        JSONObject((root.optJSONObject(section) ?: JSONObject()).toString())

    @Synchronized fun edit(section: String, change: (JSONObject) -> Unit) {
        if (!valid) throw PluginFailure("cancelled", "插件授权已变更")
        val existingSection = root.optJSONObject(section)
        val before = existingSection?.toString() ?: "{}"
        val data = JSONObject(before)
        change(data)
        val after = data.toString()
        if (existingSection != null && after == before) return
        val limit = if (section == "storage") 4 * 1024 * 1024 else 512 * 1024
        if (after.toByteArray().size > limit) throw PluginFailure("storage-full", "插件存储空间不足")
        val doc = JSONObject()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key != section) doc.put(key, root.get(key))
        }
        doc.put(section, data)
        save(doc)
        root = doc
    }
}
