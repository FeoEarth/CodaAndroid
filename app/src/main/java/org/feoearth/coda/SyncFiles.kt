// SPDX-License-Identifier: AGPL-3.0-or-later
// Swift SyncRecord, SyncRevisionClock and the original folder domains, Coda 575e364.
package org.feoearth.coda

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal data class SettingRevision(val counter: Long, val deviceID: String) : Comparable<SettingRevision> {
    override fun compareTo(other: SettingRevision): Int =
        if (counter == other.counter) deviceID.compareTo(other.deviceID) else counter.compareTo(other.counter)

    fun encode() = JSONObject().put("counter", counter).put("deviceID", deviceID)

    companion object {
        fun decode(json: JSONObject?): SettingRevision? {
            val counter = when (val raw = json?.opt("counter")) {
                is Int -> raw.toLong()
                is Long -> raw
                else -> return null
            }
            val device = (json.opt("deviceID") as? String)?.uppercase(Locale.ROOT) ?: return null
            return if (counter in 1 until Long.MAX_VALUE && HandoffCodec.uuid(device)) SettingRevision(counter, device) else null
        }
    }
}

internal object PortableSettingsCodec {
    const val QUALITY = "settings.audioQuality"
    const val HIGHEST_QUALITY = "settings.alwaysHighestAudioQuality"
    const val TRANSLATION = "settings.showLyricsTranslation"

    fun encode(value: Any, revision: SettingRevision): JSONObject {
        val type = when (value) {
            is String -> "string"
            is Boolean -> "boolean"
            else -> error("Unsupported settings value")
        }
        return JSONObject().put("value", JSONObject().put(type, JSONObject().put("_0", value)))
            .put("revision", revision.encode())
    }

    fun decode(key: String, edit: JSONObject?): Pair<SettingRevision, Any>? {
        val revision = SettingRevision.decode(edit?.optJSONObject("revision")) ?: return null
        val value = edit?.optJSONObject("value") ?: return null
        val parsed = when (key) {
            QUALITY -> value.optJSONObject("string")?.opt("_0")?.takeIf { it is String && AudioQuality.entries.any { tier -> tier.wire == it } }
            HIGHEST_QUALITY, TRANSLATION -> value.optJSONObject("boolean")?.opt("_0")?.takeIf { it is Boolean }
            else -> null
        } ?: return null
        return revision to parsed
    }
}

internal enum class SyncDomain(val file: String) {
    Playback("playback"), Preferences("preferences"), Plugins("plugins"), Accounts("accounts"), Listening("listening");
    val switchKey get() = "sync-on-$file"
    val defaultOn get() = this == Playback || this == Preferences
}

internal data class SyncDevice(val id: String, val name: String, val updatedAt: Long)

internal interface SyncFiles {
    val deviceID: String
    val deviceName: String
    fun checkActive()
    fun records(domain: SyncDomain): List<JSONObject>
    fun publish(domain: SyncDomain, payload: JSONObject?)
    fun observe(revision: SettingRevision)
    fun nextRevision(): SettingRevision
    fun hasPackage(digest: String): Boolean
    fun readPackage(digest: String): JSONObject
    fun writePackage(digest: String, data: JSONObject, force: Boolean)
    fun prunePackages(keep: Set<String>)
    fun listeningNames(): List<String>
    fun readListening(name: String): JSONObject
    fun writeListening(name: String, data: JSONObject)
}

// JSONEncoder.outputFormatting = .sortedKeys. Compare bytes, never expose the input in diagnostics.
internal fun syncDigest(value: Any): String {
    fun quoted(s: String) = JSONObject.quote(s).replace("\\/", "/").replace("/", "\\/")
    fun encode(node: Any?, depth: Int): String {
        require(depth <= 40)
        return when (node) {
            is JSONObject -> node.keys().asSequence().sorted().joinToString(",", "{", "}") {
                quoted(it) + ":" + encode(node.get(it), depth + 1)
            }
            is JSONArray -> (0 until node.length()).joinToString(",", "[", "]") { encode(node.get(it), depth + 1) }
            is String -> quoted(node)
            is Boolean, is Number -> node.toString()
            null, JSONObject.NULL -> "null"
            else -> throw IOException("同步字段类型无效")
        }
    }
    return Hashing.sha256Hex(encode(value, 0))
}

internal class SyncClock(private val prefs: SharedPreferences) {
    val device = prefs.getString("sync-device", null)?.takeIf(HandoffCodec::uuid)?.uppercase(Locale.ROOT)
        ?: UUID.randomUUID().toString().uppercase(Locale.ROOT).also {
            check(prefs.edit().putString("sync-device", it).commit())
        }
    private var observed = prefs.getLong("sync-counter", 0)
    fun see(next: Long) { if (next in 1 until Long.MAX_VALUE) observed = maxOf(observed, next) }
    fun flush() {
        if (observed > prefs.getLong("sync-counter", 0)) check(prefs.edit().putLong("sync-counter", observed).commit())
    }
    fun next(): SettingRevision {
        if (observed !in 0 until Long.MAX_VALUE - 1) throw IOException("同步版本超出范围")
        return SettingRevision(++observed, device)
    }
}

internal fun SyncFiles.deviceRecord(payload: JSONObject?): JSONObject =
    JSONObject().put("schemaVersion", 1).put("revision", nextRevision().encode())
        .put("deviceName", deviceName).put("updatedAt", System.currentTimeMillis() / 1000.0 - 978307200.0)
        .put("payload", payload)
