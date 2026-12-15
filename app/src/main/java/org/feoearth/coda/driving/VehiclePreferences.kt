// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.core.content.edit
import org.json.JSONObject
import java.util.UUID

internal object VehicleCodec {
    private val digest = Regex("[0-9a-f]{64}")

    fun encode(value: VehicleConfig): String {
        val devices = JSONObject()
        value.vehicles.forEach { (key, actions) ->
            if (digest.matches(key)) devices.put(key, JSONObject()
                .put("resume", actions.resume).put("pause", actions.pause))
        }
        return JSONObject().put("vehicles", devices).toString()
    }

    fun decode(raw: String?): VehicleConfig {
        val root = runCatching { JSONObject(raw ?: "{}") }.getOrNull() ?: return VehicleConfig()
        val devices = root.optJSONObject("vehicles")
        return VehicleConfig(buildMap {
            devices?.keys()?.forEach { key ->
                if (digest.matches(key)) devices.optJSONObject(key)?.let {
                    put(key, VehicleActions(resume = it.opt("resume") == true, pause = it.opt("pause") == true))
                }
            }
        })
    }
}

/** Open on IO. Only random-salted device digests and switches survive the process. */
internal class VehiclePreferences(private val app: Context) {
    private val store: SharedPreferences = app.getSharedPreferences("driving", Context.MODE_PRIVATE)
    val salt = store.getString("salt", null) ?: UUID.randomUUID().toString()
    // Keep the original file, salt and user pause flag. Normalize old rows on
    // the IO dispatcher without translating screen-only switches into playback.
    val initial: VehicleConfig

    init {
        val raw = store.getString("settings", null)
        initial = VehicleCodec.decode(raw)
        if (raw != null && raw != VehicleCodec.encode(initial)) save(initial)
    }

    var paused: Boolean
        get() = store.getBoolean("paused", false)
        set(value) { if (paused != value) store.edit { putBoolean("paused", value) } }

    fun save(value: VehicleConfig) {
        store.edit { putString("settings", VehicleCodec.encode(value)).putString("salt", salt) }
    }

    fun setReceiver(enabled: Boolean) {
        val component = ComponentName(app, VehicleReceiver::class.java)
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        runCatching {
            if (app.packageManager.getComponentEnabledSetting(component) != state) {
                app.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
            }
        }.onFailure { CodaLogger.event(LogModule.DEVICE, "drive.receiver.failed", LogLevel.WARN) }
    }
}
