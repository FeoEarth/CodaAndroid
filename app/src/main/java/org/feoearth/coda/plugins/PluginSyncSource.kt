// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import org.json.JSONObject

/** Only public, reusable subscription addresses belong in the shared folder. */
internal fun syncedPluginAddress(address: String?): String? {
    if (address == null || address.length > 16384 || '?' in address || '#' in address) return null
    val url = parseNetworkAddress(address) ?: return null
    return address.takeIf { url.isHttps && !SourceAddresses.localName(url.host) }
}

private fun PluginRecord.syncOrigin(): JSONObject {
    val url = syncedPluginAddress(origin)
    val index = syncedPluginAddress(indexUrl)
    return when {
        url == null -> JSONObject().put("file", JSONObject().put("_0", "$id.zip"))
        index == null -> JSONObject().put("url", JSONObject().put("_0", url))
        else -> JSONObject().put("index", JSONObject().put("index", index).put("url", url))
    }
}

private val syncModes = mapOf(
    SourceMode.Enabled to "enabled", SourceMode.MatchOnly to "matchOnly", SourceMode.Disabled to "disabled",
)

/** A separate whitelist from encodeRecord: never send credentials, service bindings or device grants. */
internal fun PluginRecord.syncedPlugin(): JSONObject {
    val states = JSONObject()
    for (source in manifest.sources) {
        val mode = if (enabled || syncedApproval != null) modes[source.id] else SourceMode.Disabled
        states.put(source.id, syncModes.getValue(mode ?: SourceMode.Disabled))
    }
    return JSONObject().put("package", JSONObject().put("version", manifest.version).put("digest", digest)
        .put("origin", syncOrigin()).put("approved", syncedApproval ?: approved).put("states", states))
}

internal class PluginSyncSource(private val context: Context) : SyncItemSource {
    private val store by lazy { PluginHub.syncStore(context) }

    override fun items(): Map<String, JSONObject> = buildMap {
        store.snapshot().forEach { put(it.id, it.syncedPlugin()) }
        for (index in store.packages.indexes()) {
            val address = syncedPluginAddress(index.url) ?: continue
            put("index:$address", JSONObject().put("index", address))
        }
    }

    override fun digest(value: JSONObject): String {
        val content = JSONObject()
        value.optJSONObject("package")?.let {
            content.put("digest", it.opt("digest")).put("approved", it.opt("approved")).put("states", it.opt("states"))
        }
        return syncDigest(content.put("index", value.opt("index")))
    }

    override fun yields(local: JSONObject, remote: JSONObject): Boolean {
        val own = local.optJSONObject("package")?.opt("version") as? String ?: return true
        val offered = remote.optJSONObject("package")?.opt("version") as? String ?: return true
        return try { !isNewerPluginVersion(own, offered) } catch (_: IllegalArgumentException) { true }
    }

    override fun apply(id: String, value: JSONObject, files: SyncFiles): SyncApply {
        val packages = store.packages
        if (value.has("index")) {
            val address = syncedPluginAddress(value.opt("index") as? String) ?: return SyncApply.Rejected
            if (id != "index:$address" || value.has("package")) return SyncApply.Rejected
            if (packages.indexes().none { it.url == address }) {
                // Keep Android's manual refresh policy. Sync must not contact a remote-supplied host.
                packages.subscribe(PluginIndex(address, lxHttpsUrl(address).host, emptyList(), System.currentTimeMillis()))
            }
            return SyncApply.Applied
        }
        val offer = value.optJSONObject("package") ?: return SyncApply.Rejected
        val digest = offer.opt("digest") as? String ?: return SyncApply.Rejected
        val version = offer.opt("version") as? String ?: return SyncApply.Rejected
        val approved = offer.opt("approved") as? Boolean ?: return SyncApply.Rejected
        val states = offer.optJSONObject("states") ?: return SyncApply.Rejected
        val origin = offer.optJSONObject("origin") ?: return SyncApply.Rejected
        if (!pluginHashPattern.matches(digest) || origin.has("development")) return SyncApply.Rejected
        try {
            validatePluginId(id)
            validatePluginVersion(version)
        } catch (_: IllegalArgumentException) { return SyncApply.Rejected }
        val old = store.snapshot().firstOrNull { it.id == id }
        if (old != null && isNewerPluginVersion(old.manifest.version, version)) return SyncApply.Rejected
        val staged = if (old?.digest == digest) null else {
            val index = origin.optJSONObject("index")
            val url = syncedPluginAddress((index?.opt("url") ?: origin.optJSONObject("url")?.opt("_0")) as? String)
            val indexUrl = syncedPluginAddress(index?.opt("index") as? String)
            val data = files.readPackage(digest)
            try {
                packages.stageSynced(data, url ?: "$id.zip", indexUrl.takeIf { url != null })
            } catch (_: IllegalArgumentException) { return SyncApply.Rejected }
              catch (_: IllegalStateException) { return SyncApply.Rejected }
        }
        try {
            val manifest = staged?.manifest ?: old?.manifest ?: return SyncApply.Later
            if (manifest.id != id || manifest.version != version || staged != null && staged.digest != digest ||
                staged != null && old?.signedBy != null && old.signedBy != staged.signedBy) return SyncApply.Rejected
            val modes = manifest.sources.associate { source ->
                val mode = if (states.has(source.id)) {
                    syncModes.entries.firstOrNull { it.value == states.opt(source.id) }?.key ?: return SyncApply.Rejected
                } else old?.modes?.get(source.id) ?: SourceMode.Disabled
                source.id to mode
            }
            return store.applySynced(id, old, staged, modes, approved)
        } finally {
            if (staged != null) packages.discard(staged)
        }
    }

    override fun remove(id: String): SyncApply {
        if (id.startsWith("index:")) {
            val address = syncedPluginAddress(id.removePrefix("index:")) ?: return SyncApply.Rejected
            store.packages.remove(address)
        } else if (store.snapshot().any { it.id == id }) {
            store.uninstall(id, synced = true)
        }
        return SyncApply.Applied
    }

    override fun upload(items: Map<String, JSONObject>, files: SyncFiles, force: Boolean) {
        val keep = mutableSetOf<String>()
        for ((id, value) in items) {
            val digest = value.optJSONObject("package")?.opt("digest") as? String ?: continue
            if (!pluginHashPattern.matches(digest)) continue
            keep.add(digest)
            if (!force && files.hasPackage(digest)) continue
            val record = store.snapshot().firstOrNull { it.id == id && it.digest == digest } ?: continue
            files.writePackage(digest, store.packages.syncFiles(record), force)
        }
        files.prunePackages(keep)
    }
}
