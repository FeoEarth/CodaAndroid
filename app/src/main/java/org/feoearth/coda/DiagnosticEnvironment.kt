// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.Build
import org.json.JSONObject

/** Report header, separate from the selected records and their count. No identifiers,
 * device model, build fingerprint, account, locale or installed-package inventory. */
internal object DiagnosticEnvironment {
    @Volatile
    private var tvProfile: Map<String, Any> = emptyMap()

    fun captureTvProfile(context: Context) {
        runCatching {
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(TvPreferences.PREFS_NAME, Context.MODE_PRIVATE)
            val mode = TvPreferences.readInterfaceMode(prefs)
            val hardwareTv = isTelevisionDevice(app)
            val active = resolveTvActive(mode, hardwareTv)
            val (lowRam, totalRam) = readDeviceMemoryProfile(app)
            val lowEndTv = isLowEndTvProfile(active, lowRam, totalRam, Build.VERSION.SDK_INT)
            val glassCap = resolveTvGlassCap(active, lowRam, totalRam, Build.VERSION.SDK_INT)
            val overscan = TvPreferences.readOverscanPreset(prefs)
            tvProfile = linkedMapOf(
                "interfaceMode" to mode.name,
                "tvActive" to active,
                "hardwareTv" to hardwareTv,
                "lowEndTv" to lowEndTv,
                "glassCap" to (glassCap?.name ?: "none"),
                "overscanPreset" to overscan.name,
            )
        }
    }

    fun fields(): Map<String, Any> {
        val fields = linkedMapOf<String, Any>(
            "appVersion" to BuildConfig.VERSION_NAME,
            "versionCode" to BuildConfig.VERSION_CODE,
            "commit" to BuildConfig.COMMIT,
            "variant" to BuildConfig.BUILD_TYPE,
            "android" to Build.VERSION.RELEASE.takeIf { it.matches(Regex("[0-9.]{1,12}")) }.orEmpty(),
            "api" to Build.VERSION.SDK_INT,
            "abi" to Build.SUPPORTED_ABIS.firstOrNull().orEmpty().takeIf {
                it in setOf("x86", "x86_64", "arm64-v8a", "armeabi-v7a", "riscv64")
            }.orEmpty(),
        )
        fields.putAll(RuntimeSafety.report())
        fields.putAll(tvProfile)
        return fields
    }

    fun header(format: LogFormat): String {
        val data = fields()
        return if (format == LogFormat.TXT) data.entries.joinToString(" ", "# Coda ") { "${it.key}=${it.value}" }
        else JSONObject(data).put("type", "environment").toString()
    }
}
