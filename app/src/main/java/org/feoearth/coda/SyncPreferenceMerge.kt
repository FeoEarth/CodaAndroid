// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** PreferencesSync.swift, Coda 575e364. Preserve each edit's original wire value and author. */
internal class SyncPreferenceMerge(context: Context) {
    private val prefs = context.getSharedPreferences("coda", Context.MODE_PRIVATE)
    private val settings = SyncedSettings(context)
    private val domain = SyncDomain.Preferences

    private fun revision(edit: JSONObject): SettingRevision {
        val stamp = edit.optJSONObject("revision") ?: invalid()
        val parsed = SettingRevision.decode(stamp) ?: invalid()
        if ((stamp.opt("counter") as? Number)?.toString()?.toLongOrNull() != parsed.counter ||
            parsed.counter == Long.MAX_VALUE) invalid()
        return parsed
    }

    private fun invalid(): Nothing = throw IOException("同步设置记录无效")

    private fun value(edit: JSONObject): Any {
        val wire = edit.optJSONObject("value") ?: invalid()
        if (wire.length() != 1) invalid()
        val type = wire.keys().next()
        val raw = wire.optJSONObject(type)?.opt("_0")
        return when (type) {
            "boolean" -> raw as? Boolean
            "string" -> raw as? String
            "number" -> (raw as? Number)?.toDouble()?.takeIf { it.isFinite() }
            else -> null
        } ?: invalid()
    }

    // Legacy Android stored one dirty bit per category. A mirrored single-network
    // change must not claim ownership of an unrelated network's default value.
    private fun legacyEdits() = buildSet {
        if (prefs.getBoolean("sync-translation-dirty", false)) add(SyncedSettings.TRANSLATION)
        val highest = prefs.getBoolean("always-highest-quality", false)
        if (prefs.getBoolean("sync-quality-dirty", false) || prefs.getBoolean("sync-highest-quality-dirty", highest)) {
            val quality = prefs.getString("audio-quality", null)
            val networks = mapOf("wifi" to SyncedSettings.WIFI, "cellular" to SyncedSettings.CELLULAR)
            val stored = networks.filterKeys { prefs.contains("playback-$it-quality") }
            if (stored.isEmpty()) addAll(networks.values)
            for ((network, key) in stored) {
                if (prefs.getBoolean("playback-$network-highest", false) == highest &&
                    (highest || prefs.getString("playback-$network-quality", null) == quality)) add(key)
            }
        }
    }

    fun synchronize(files: SyncFiles, force: Boolean) {
        val directory = prefs.getString("sync-directory", null) ?: return
        fun enabled() = prefs.getBoolean(domain.switchKey, domain.defaultOn)
        fun checkActive() {
            files.checkActive()
            if (!enabled() || prefs.getString("sync-directory", null) != directory) throw CancellationException()
        }
        if (!enabled()) return
        checkActive()
        val owner = if (directory.startsWith("icloud:")) directory + "\u0000" + prefs.getString("sync-cloud-scope", null) else directory
        val key = "sync-preferences-" + Hashing.sha256Hex("$owner\u0000${files.deviceID}")
        var saved = prefs.getString(key, null)
        val snapshot = saved?.let { JSONObject(it) }
        val merged = snapshot?.getJSONObject("edits") ?: JSONObject()
        // Read before values() migrates an old global quality into both network keys.
        val dirty = if (snapshot == null) legacyEdits() else snapshot.getJSONArray("pending").let { names ->
            (0 until names.length()).mapTo(mutableSetOf()) { names.getString(it) }
        }
        val initial = settings.values()
        val observed = snapshot?.getJSONObject("observed") ?: JSONObject(initial)

        fun persist(values: Map<String, Any>, pending: Boolean) {
            val data = JSONObject().put("edits", merged).put("observed", JSONObject(values))
                .put("pending", if (pending) JSONArray(dirty) else JSONArray()).toString()
            val clear = !pending && (prefs.contains("sync-translation-dirty") ||
                prefs.contains("sync-quality-dirty") || prefs.getBoolean("sync-highest-quality-dirty", true))
            if (data == saved && !clear) return
            val edit = prefs.edit().putString(key, data)
            if (clear) edit.remove("sync-translation-dirty").remove("sync-quality-dirty")
                .putBoolean("sync-highest-quality-dirty", false)
            if (!edit.commit()) throw IOException("无法保存同步设置状态")
            saved = data
        }

        fun stamp(name: String, value: Any) {
            merged.put(name, PortableSettingsCodec.encode(value, files.nextRevision()))
        }

        for (name in merged.keys()) files.observe(revision(merged.getJSONObject(name)))
        for ((name, value) in initial) if (observed.opt(name) != value) stamp(name, value)
        // A suspended / failed folder read must not erase the revision of a local edit.
        persist(initial, true)

        var ownRevision: SettingRevision? = null
        var own: JSONObject? = null
        for (record in files.records(domain)) {
            checkActive()
            val root = revision(record)
            files.observe(root)
            val fields = if (record.isNull("payload")) null
                else record.optJSONObject("payload")?.optJSONObject("fields") ?: invalid()
            if (root.deviceID.equals(files.deviceID, true) && (ownRevision == null || root > ownRevision)) {
                ownRevision = root
                own = fields
            }
            if (fields == null) continue
            for (name in fields.keys()) {
                val edit = fields.optJSONObject(name) ?: invalid()
                val incoming = revision(edit)
                files.observe(incoming)
                if (edit.optJSONObject("value") == null) invalid()
                val previous = merged.optJSONObject(name)
                if (previous == null || incoming > revision(previous)) merged.put(name, edit)
            }
        }

        // Serialize only the second capture and setters with UI edits. All provider
        // reads, ledger writes and publication stay on the caller's IO thread.
        val applied = onMain {
            checkActive()
            for ((name, value) in settings.values()) {
                if (initial[name] != value || name in dirty) stamp(name, value)
            }
            val projection = buildMap {
                for (name in SyncedSettings.knownKeys) merged.optJSONObject(name)?.let { put(name, value(it)) }
            }
            settings.validate(projection)
            checkActive()
            settings.apply(projection)
            settings.values()
        }
        for ((name, value) in applied) if (!merged.has(name)) stamp(name, value)
        persist(applied, false)
        checkActive()
        if (force || own == null || syncDigest(own) != syncDigest(merged)) {
            files.publish(domain, JSONObject().put("fields", merged))
            checkActive()
        }
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val task = FutureTask { block() }
        val handler = Handler(Looper.getMainLooper())
        if (!handler.post(task)) throw CancellationException()
        return try {
            task.get(5, TimeUnit.SECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            handler.removeCallbacks(task)
            task.cancel(false)
        }
    }
}
