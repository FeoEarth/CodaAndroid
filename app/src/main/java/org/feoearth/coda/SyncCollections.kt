// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

internal enum class SyncApply { Applied, Later, Rejected }

internal interface SyncItemSource {
    fun items(): Map<String, JSONObject>
    fun digest(value: JSONObject): String
    fun yields(local: JSONObject, remote: JSONObject): Boolean = true
    fun apply(id: String, value: JSONObject, files: SyncFiles): SyncApply
    fun remove(id: String): SyncApply
    fun upload(items: Map<String, JSONObject>, files: SyncFiles, force: Boolean) {}
    fun finish() {}
}

private fun SharedPreferences.collectionKey(directory: String, owner: String, domain: SyncDomain): String {
    // A cloud path can refer to different accounts across authorizations. SAF tree URIs are unchanged.
    val path = if (directory.startsWith("icloud:")) {
        directory + "\u0000" + getString("sync-cloud-scope", null).orEmpty()
    } else directory
    return "sync-collection-${domain.file}-" + Hashing.sha256Hex("$path\u0000${owner.uppercase(Locale.ROOT)}")
}

private fun String.itemKey(id: String) = Hashing.sha256Hex("$this\u0000$id")

/** An explicit removal can race a sync round. Acknowledge only the events that round captured.
 * Keep identifiers out of preferences, resolving them from the shared records when available. */
internal object SyncRemovals {
    @Synchronized fun record(context: Context, domain: SyncDomain, id: String) {
        val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
        if (!prefs.getBoolean(domain.switchKey, false)) return
        val directory = prefs.getString("sync-directory", null) ?: return
        val device = prefs.getString("sync-device", null) ?: return
        val key = prefs.collectionKey(directory, device, domain)
        val pending = pending(prefs, key)
        pending.put(key.itemKey(id), UUID.randomUUID().toString())
        check(prefs.edit().putString("$key-removed", pending.toString()).commit())
    }

    fun pending(prefs: SharedPreferences, key: String) = JSONObject(prefs.getString("$key-removed", null) ?: "{}")

    @Synchronized fun acknowledge(prefs: SharedPreferences, key: String, captured: JSONObject, ids: Set<String>) {
        if (captured.length() == 0) return
        val pending = pending(prefs, key)
        for (hash in captured.keys()) {
            if (hash in ids && pending.opt(hash) == captured.opt(hash)) pending.remove(hash)
        }
        check(prefs.edit().putString("$key-removed", pending.toString()).commit())
    }
}

private data class CollectionEntry(val revision: SettingRevision, val value: JSONObject?)
private data class CollectionRecords(val own: Map<String, CollectionEntry>, val merged: Map<String, CollectionEntry>)

private fun Map<String, CollectionEntry>.payload(): JSONObject {
    val entries = JSONObject()
    for ((id, item) in this) entries.put(id, JSONObject().put("revision", item.revision.encode()).put("value", item.value))
    return JSONObject().put("entries", entries)
}

private fun collectionEntries(record: JSONObject): Map<String, CollectionEntry>? {
    if (record.isNull("payload")) return emptyMap()
    val entries = record.optJSONObject("payload")?.optJSONObject("entries") ?: return null
    val row = mutableMapOf<String, CollectionEntry>()
    for (id in entries.keys()) {
        val entry = entries.optJSONObject(id) ?: return null
        val revision = SettingRevision.decode(entry.optJSONObject("revision")) ?: return null
        // A malformed non-object must never be interpreted as a deletion or echoed in diagnostics.
        val value = if (entry.isNull("value")) null else entry.optJSONObject("value") ?: return null
        row[id] = CollectionEntry(revision, value)
    }
    return row
}

private fun SyncFiles.collectionRecords(domain: SyncDomain): CollectionRecords {
    var ownRevision: SettingRevision? = null
    var own = emptyMap<String, CollectionEntry>()
    val merged = sortedMapOf<String, CollectionEntry>()
    for (record in records(domain)) {
        val stamp = SettingRevision.decode(record.optJSONObject("revision")) ?: continue
        observe(stamp)
        val row = collectionEntries(record)
        if (row == null) {
            if (stamp.deviceID.equals(deviceID, true)) throw IOException("本机同步条目无效")
            continue
        }
        for ((id, item) in row) {
            observe(item.revision)
            if (merged[id]?.revision?.let { it >= item.revision } != true) merged[id] = item
        }
        if (stamp.deviceID.equals(deviceID, true) && (ownRevision == null || stamp > ownRevision)) {
            ownRevision = stamp
            own = row
        }
    }
    return CollectionRecords(own, merged)
}

/** Swift CollectionSync. Only content hashes and revision stamps survive a round locally. */
internal class SyncCollections(context: Context, private val domain: SyncDomain, private val source: SyncItemSource) {
    private val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)

    private fun key(files: SyncFiles): String {
        files.checkActive()
        val directory = prefs.getString("sync-directory", null) ?: throw IOException("尚未连接同步目录")
        return prefs.collectionKey(directory, files.deviceID, domain)
    }

    fun withdraw(files: SyncFiles) {
        val key = key(files)
        val own = files.collectionRecords(domain).own
        files.checkActive()
        if (own.values.any { it.value != null }) files.publish(domain, own.filterValues { it.value == null }.payload())
        files.checkActive()
        source.upload(emptyMap(), files, false)
        check(prefs.edit().remove(key).remove("$key-removed").commit())
    }

    fun synchronize(files: SyncFiles, force: Boolean) {
        val key = key(files)
        fun checkEnabled() {
            files.checkActive()
            if (!prefs.getBoolean(domain.switchKey, false)) throw CancellationException("已关闭此项同步")
        }
        checkEnabled()
        val (own, merged) = files.collectionRecords(domain)
        checkEnabled()
        val state = JSONObject(prefs.getString(key, null) ?: "{}")
        val known = state.optJSONObject("known") ?: JSONObject()
        val rejected = if (force) JSONObject() else state.optJSONObject("rejected") ?: JSONObject()
        fun persist() {
            val text = state.put("known", known).put("rejected", rejected).toString()
            if (text != prefs.getString(key, null)) check(prefs.edit().putString(key, text).commit())
        }
        fun remember(hash: String, digest: String?, revision: SettingRevision) {
            known.put(hash, JSONObject().put("digest", digest).put("revision", revision.encode()))
            rejected.remove(hash)
        }
        for (hash in known.keys()) SettingRevision.decode(known.getJSONObject(hash).optJSONObject("revision"))?.let(files::observe)
        val captured = SyncRemovals.pending(prefs, key)
        val local = source.items()
        checkEnabled()
        val keys = (merged.keys + local.keys).associateWith { key.itemKey(it) }
        // Observe every counter first. A local edit since the last round must beat a concurrent edit.
        val capturedKeys = keys.values.toSet()
        for (hash in known.keys().asSequence().toList()) {
            if (hash !in capturedKeys && !known.getJSONObject(hash).isNull("digest")) known.remove(hash)
        }
        for ((id, hash) in keys) {
            val previous = known.optJSONObject(hash)
            val value = local[id]
            when {
                captured.has(hash) && value == null -> remember(hash, null, files.nextRevision())
                previous == null -> Unit
                value == null -> if (!previous.isNull("digest")) known.remove(hash)
                else -> {
                    val digest = source.digest(value)
                    if (digest != previous.opt("digest")) remember(hash, digest, files.nextRevision())
                }
            }
        }
        persist()
        SyncRemovals.acknowledge(prefs, key, captured, capturedKeys)

        val deferred = mutableSetOf<String>()
        var changed = false
        var failure = false
        for ((id, entry) in merged) {
            val hash = keys.getValue(id)
            val seen = known.optJSONObject(hash)
            if (SettingRevision.decode(seen?.optJSONObject("revision"))?.let { it >= entry.revision } == true) continue
            if (SettingRevision.decode(rejected.optJSONObject(hash)) == entry.revision) continue
            checkEnabled()
            val current = source.items()[id]
            val digest = current?.let(source::digest)
            if (seen != null && seen.opt("digest") != digest || SyncRemovals.pending(prefs, key).has(hash)) continue
            val offered = entry.value
            if (offered?.let(source::digest) == digest) {
                remember(hash, digest, entry.revision)
                continue
            }
            if (seen == null && current != null && (offered == null || !source.yields(current, offered))) continue
            val result = try {
                if (offered == null) source.remove(id) else source.apply(id, offered, files)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (error: Exception) {
                if (error is ICloudException || error is SecurityException) throw error
                failure = true
                SyncApply.Later
            }
            checkEnabled()
            when (result) {
                SyncApply.Applied -> {
                    remember(hash, source.items()[id]?.let(source::digest), entry.revision)
                    persist()
                    changed = true
                }
                SyncApply.Rejected -> rejected.put(hash, entry.revision.encode())
                SyncApply.Later -> deferred.add(id)
            }
        }
        if (changed) source.finish()
        val items = source.items()
        val pending = SyncRemovals.pending(prefs, key)
        val next = own.toMutableMap()
        for (id in (merged.keys + items.keys).sorted()) {
            val hash = keys[id] ?: key.itemKey(id)
            if (pending.has(hash)) continue
            val value = items[id]
            val digest = value?.let(source::digest)
            if (value != null && !known.has(hash) && id !in deferred) remember(hash, digest, files.nextRevision())
            val seen = known.optJSONObject(hash) ?: continue
            val revision = SettingRevision.decode(seen.optJSONObject("revision")) ?: continue
            if (seen.opt("digest") == digest) next[id] = CollectionEntry(revision, value)
        }
        persist()
        checkEnabled()
        source.upload(next.mapNotNull { (id, item) -> item.value?.let { id to it } }.toMap(), files, force)
        checkEnabled()
        if (next.mapValues { it.value.revision } != own.mapValues { it.value.revision } || force && next.isNotEmpty()) {
            files.publish(domain, next.payload())
        }
        if (failure) throw IOException("部分同步条目暂时无法应用")
    }
}
