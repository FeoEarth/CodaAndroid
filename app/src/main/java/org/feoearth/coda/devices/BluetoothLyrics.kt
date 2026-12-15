// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceInfo
import android.os.Build
import androidx.annotation.MainThread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

internal enum class BluetoothLyricContent {
    Original, Translation, Romanization, OriginalTranslation, OriginalRomanization, OriginalNext,
}

internal enum class BluetoothLyricDisplay { Title, Artist, TitleArtist }
internal enum class BluetoothLyricTiming { Line, Smart, Cumulative, Independent }
internal enum class BluetoothLyricLengthUnit { Characters, Width }
internal enum class BluetoothLyricOverflow { Truncate, Segments, Window }
internal enum class BluetoothLyricInterlude { Indicator, PreviousLine }

internal const val BLUETOOTH_LYRIC_MAX_LIMIT = 512

internal data class BluetoothLyricProfile(
    val enabled: Boolean = true,
    val content: BluetoothLyricContent = BluetoothLyricContent.Original,
    val display: BluetoothLyricDisplay = BluetoothLyricDisplay.Title,
    val offsetMs: Int = 0,
    val timing: BluetoothLyricTiming = BluetoothLyricTiming.Line,
    val titleLimit: Int = 0,
    val artistLimit: Int = 0,
    val lyricLimit: Int = 0,
    val lengthUnit: BluetoothLyricLengthUnit = BluetoothLyricLengthUnit.Characters,
    val overflow: BluetoothLyricOverflow = BluetoothLyricOverflow.Truncate,
    val refreshMs: Int = 250,
    val interlude: BluetoothLyricInterlude = BluetoothLyricInterlude.Indicator,
)

internal data class BluetoothLyricSettings(
    val enabled: Boolean = false,
    val defaults: BluetoothLyricProfile = BluetoothLyricProfile(),
    val devices: Map<String, BluetoothLyricProfile> = emptyMap(),
) {
    fun active(device: BluetoothLyricDevice?): BluetoothLyricProfile? {
        if (!enabled || device == null) return null
        return (devices[device.key] ?: defaults).takeIf { it.enabled }
    }
}

internal data class BluetoothLyricDevice(val key: String, val name: String, val persistent: Boolean)

private val addressPattern = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")
private val persistentKey = Regex("[0-9a-f]{64}")
private fun portKey(id: Int) = "port-$id"

private fun supportsLyrics(type: Int) = when (type) {
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> true
    else -> false
}

internal fun bluetoothDeviceKey(address: String?, salt: String): String? {
    val identity = address?.uppercase(Locale.ROOT)?.takeIf {
        addressPattern.matches(it) && it != "02:00:00:00:00:00" && it != "00:00:00:00:00:00" &&
            it != "FF:FF:FF:FF:FF:FF"
    }
    return identity?.let { Hashing.sha256Hex("$salt/$it") }
}

/** A selected or available output alone isn't evidence of a media route. A shared session
 * cannot address individual receivers on a mirrored route, so those routes are ineligible. */
internal fun bluetoothLyricDevice(
    type: Int, id: Int, name: String, address: String?, salt: String,
): BluetoothLyricDevice? {
    if (!supportsLyrics(type)) return null
    val identity = bluetoothDeviceKey(address, salt)
    // Oreo and platforms that mask addresses get one port-scoped preference, never a
    // shared key derived from a product name (two pairs of headphones may have the same name).
    val key = identity ?: portKey(id)
    return BluetoothLyricDevice(key, name.trim().take(100).ifBlank { "蓝牙音频设备" }, identity != null)
}

internal object BluetoothLyricCodec {
    fun encode(value: BluetoothLyricSettings): String {
        fun profile(item: BluetoothLyricProfile) = JSONObject().put("enabled", item.enabled)
            .put("content", item.content.name).put("display", item.display.name).put("offset", item.offsetMs)
            .put("timing", item.timing.name).put("lengthUnit", item.lengthUnit.name)
            .put("titleLimit", item.titleLimit).put("artistLimit", item.artistLimit).put("lyricLimit", item.lyricLimit)
            .put("overflow", item.overflow.name).put("refreshMs", item.refreshMs)
            .put("interlude", item.interlude.name)
        val devices = JSONObject()
        value.devices.forEach { (key, item) -> if (persistentKey.matches(key)) devices.put(key, profile(item)) }
        return JSONObject().put("enabled", value.enabled).put("defaults", profile(value.defaults))
            .put("devices", devices).toString()
    }

    fun decode(raw: String?): BluetoothLyricSettings {
        val value = raw?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return BluetoothLyricSettings()
        fun profile(item: JSONObject) = BluetoothLyricProfile(
            enabled = item.optBoolean("enabled", true),
            content = BluetoothLyricContent.entries.firstOrNull { it.name == item.optString("content") }
                ?: BluetoothLyricContent.Original,
            display = BluetoothLyricDisplay.entries.firstOrNull { it.name == item.optString("display") }
                ?: BluetoothLyricDisplay.Title,
            offsetMs = item.optInt("offset").coerceIn(-5000, 5000),
            timing = BluetoothLyricTiming.entries.firstOrNull { it.name == item.optString("timing") }
                ?: BluetoothLyricTiming.Line,
            titleLimit = item.optInt("titleLimit").coerceIn(0, BLUETOOTH_LYRIC_MAX_LIMIT),
            artistLimit = item.optInt("artistLimit").coerceIn(0, BLUETOOTH_LYRIC_MAX_LIMIT),
            lyricLimit = item.optInt("lyricLimit").coerceIn(0, BLUETOOTH_LYRIC_MAX_LIMIT),
            lengthUnit = BluetoothLyricLengthUnit.entries.firstOrNull { it.name == item.optString("lengthUnit") }
                ?: BluetoothLyricLengthUnit.Characters,
            overflow = BluetoothLyricOverflow.entries.firstOrNull { it.name == item.optString("overflow") }
                ?: BluetoothLyricOverflow.Truncate,
            refreshMs = item.optInt("refreshMs", 250).coerceIn(250, 1000),
            interlude = BluetoothLyricInterlude.entries.firstOrNull { it.name == item.optString("interlude") }
                ?: BluetoothLyricInterlude.Indicator,
        )
        val profiles = value.optJSONObject("devices")
        val devices = buildMap {
            profiles?.keys()?.forEach { key ->
                if (persistentKey.matches(key)) profiles.optJSONObject(key)?.let { put(key, profile(it)) }
            }
        }
        return BluetoothLyricSettings(value.optBoolean("enabled"),
            value.optJSONObject("defaults")?.let(::profile)?.copy(enabled = true) ?: BluetoothLyricProfile(), devices)
    }
}

/** Process-local device settings. Only a salted key and display options cross the storage boundary.
 * Device detection uses the playback service's existing AudioTrack listener, with no Bluetooth scan. */
@MainThread
internal object BluetoothLyrics {
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val settings = MutableStateFlow(BluetoothLyricSettings())
    val state = settings.asStateFlow()
    private val device = MutableStateFlow<BluetoothLyricDevice?>(null)
    val route = device.asStateFlow()
    private val ready = MutableStateFlow(false)
    val loaded = ready.asStateFlow()
    private var attaching = false
    private var store: SharedPreferences? = null
    private var salt = ""
    private var routed: AudioDeviceInfo? = null

    fun attach(context: Context) {
        if (attaching || ready.value) return
        attaching = true
        val app = context.applicationContext
        io.launch {
            try {
                val prefs = app.getSharedPreferences("bluetooth-lyrics", Context.MODE_PRIVATE)
                val seed = prefs.getString("salt", null) ?: UUID.randomUUID().toString()
                val value = BluetoothLyricCodec.decode(prefs.getString("settings", null))
                withContext(Dispatchers.Main.immediate) {
                    store = prefs
                    salt = seed
                    settings.value = value
                    ready.value = true
                    publishRoute()
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main.immediate) { attaching = false }
                CodaLogger.event(LogModule.BLUETOOTH, "settings.read_failed", LogLevel.WARN)
            }
        }
    }

    fun update(change: (BluetoothLyricSettings) -> BluetoothLyricSettings) {
        val prefs = store ?: return
        val next = change(settings.value)
        if (next == settings.value) return
        settings.value = next
        io.launch {
            try {
                prefs.edit().putString("salt", salt).putString("settings", BluetoothLyricCodec.encode(next)).apply()
            } catch (error: Exception) {
                CodaLogger.event(LogModule.BLUETOOTH, "settings.write_failed", LogLevel.WARN)
            }
        }
    }

    fun routedTo(outputs: List<AudioDeviceInfo>) {
        val next = outputs.singleOrNull()?.takeIf { it.isSink && supportsLyrics(it.type) }
        if (routed === next) return
        routed = next
        if (ready.value) publishRoute()
    }

    private fun publishRoute() {
        val next = routed?.let {
            val address = if (Build.VERSION.SDK_INT >= 28) runCatching { it.address }.getOrNull() else null
            bluetoothLyricDevice(it.type, it.id, it.productName?.toString().orEmpty(), address, salt)
        }
        device.value = next
    }

    fun removed(ports: Set<Int>) {
        if (routed?.id in ports) routedTo(emptyList())
        val current = settings.value
        if (current.devices.isNotEmpty()) {
            settings.value = current.copy(devices = current.devices - ports.map(::portKey).toSet())
        }
    }

    fun resetRoute() {
        routedTo(emptyList())
        val current = settings.value
        settings.value = current.copy(devices = current.devices.filterKeys(persistentKey::matches))
    }
}
