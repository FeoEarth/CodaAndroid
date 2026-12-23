// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

internal enum class PlaybackSourceMode(val wire: String, val label: String) {
    Automatic("automatic", "自动"), Official("official", "官方"), ThirdParty("third-party", "自定义");

    fun allowsSource(custom: Boolean) = when (this) {
        Automatic -> true
        Official -> !custom
        ThirdParty -> custom
    }

    companion object {
        fun parse(value: String?): PlaybackSourceMode = when (value?.trim()?.lowercase()) {
            "official" -> Official
            "third-party", "third_party", "thirdparty", "custom" -> ThirdParty
            else -> Automatic
        }
    }
}

internal enum class PlaybackNetwork { Wifi, Cellular, Other, Offline, Unknown }

internal val PlaybackNetwork.preferenceTarget: PlaybackNetwork
    get() = if (this == PlaybackNetwork.Wifi || this == PlaybackNetwork.Other) PlaybackNetwork.Wifi
    else PlaybackNetwork.Cellular

internal data class PlaybackQualityTarget(val quality: AudioQuality, val highest: Boolean = false) {
    val label: String get() = if (highest) "总是最高" else when (quality) {
        AudioQuality.Higher -> "高品质 · 192 kbps"
        AudioQuality.Extra -> "高品质 · 320 kbps"
        else -> quality.label
    }
}

internal fun PlaybackPreference.withCommandOverrides(
    sourceMode: String?, preferSpatialAudio: Boolean?,
): PlaybackPreference = copy(
    sourceMode = if (RuntimeSafety.mode.extensions) sourceMode?.let(PlaybackSourceMode::parse) ?: this.sourceMode
        else PlaybackSourceMode.Official,
    preferSpatialAudio = preferSpatialAudio ?: this.preferSpatialAudio,
)

private val defaultPlaybackQuality = AudioQuality.Extra

internal data class PlaybackPreferenceSettings(
    val wifi: PlaybackQualityTarget = PlaybackQualityTarget(defaultPlaybackQuality),
    val cellular: PlaybackQualityTarget = PlaybackQualityTarget(defaultPlaybackQuality),
    val activeNetwork: PlaybackNetwork = PlaybackNetwork.Unknown,
    val sourceMode: PlaybackSourceMode = PlaybackSourceMode.Automatic,
    val preferSpatialAudio: Boolean = false,
) {
    val active: PlaybackQualityTarget
        get() = if (activeNetwork.preferenceTarget == PlaybackNetwork.Wifi) wifi else cellular
}

internal object PlaybackPreferenceStore {
    private const val WIFI_QUALITY = "playback-wifi-quality"
    private const val WIFI_HIGHEST = "playback-wifi-highest"
    private const val CELLULAR_QUALITY = "playback-cellular-quality"
    private const val CELLULAR_HIGHEST = "playback-cellular-highest"
    private const val MIGRATED = "playback-network-preferences-migrated-v1"
    private const val SOURCE_MODE = "playback-source-mode"
    private const val PREFER_SPATIAL = "playback-prefer-spatial-audio"

    @Synchronized
    fun migrateLegacy(preferences: SharedPreferences) {
        if (preferences.getBoolean(MIGRATED, false)) return
        // A new install starts at 320 kbps. Existing per-network settings take precedence below.
        val quality = AudioQuality.parse(preferences.getString("audio-quality", null)) ?: defaultPlaybackQuality
        val highest = preferences.getBoolean("always-highest-quality", false)
        preferences.edit()
            .putString(WIFI_QUALITY, preferences.getString(WIFI_QUALITY, quality.wire))
            .putBoolean(WIFI_HIGHEST, preferences.getBoolean(WIFI_HIGHEST, highest))
            .putString(CELLULAR_QUALITY, preferences.getString(CELLULAR_QUALITY, quality.wire))
            .putBoolean(CELLULAR_HIGHEST, preferences.getBoolean(CELLULAR_HIGHEST, highest))
            .putBoolean(MIGRATED, true)
            .apply()
    }

    fun read(preferences: SharedPreferences, context: Context): PlaybackPreferenceSettings {
        migrateLegacy(preferences)
        val network = activeNetwork(context)
        return PlaybackPreferenceSettings(
            wifi = PlaybackQualityTarget(
                AudioQuality.fromWire(preferences.getString(WIFI_QUALITY, null)),
                preferences.getBoolean(WIFI_HIGHEST, false),
            ),
            cellular = PlaybackQualityTarget(
                AudioQuality.fromWire(preferences.getString(CELLULAR_QUALITY, null)),
                preferences.getBoolean(CELLULAR_HIGHEST, false),
            ),
            activeNetwork = network,
            sourceMode = sourceMode(preferences),
            preferSpatialAudio = preferences.getBoolean(PREFER_SPATIAL, false),
        )
    }

    fun writeTarget(
        preferences: SharedPreferences, network: PlaybackNetwork, target: PlaybackQualityTarget,
        mirrorLegacy: Boolean = true,
    ) {
        val wifi = network.preferenceTarget == PlaybackNetwork.Wifi
        val editor = preferences.edit()
            .putString(if (wifi) WIFI_QUALITY else CELLULAR_QUALITY, target.quality.wire)
            .putBoolean(if (wifi) WIFI_HIGHEST else CELLULAR_HIGHEST, target.highest)
        if (mirrorLegacy) editor
            .putString("audio-quality", target.quality.wire)
            .putBoolean("always-highest-quality", target.highest)
            .putBoolean("sync-quality-dirty", true)
            .putBoolean("sync-highest-quality-dirty", true)
        editor.apply()
    }

    fun configuredMode(preferences: SharedPreferences) = PlaybackSourceMode.parse(preferences.getString(SOURCE_MODE, null))

    fun sourceMode(preferences: SharedPreferences) =
        if (RuntimeSafety.mode.extensions) configuredMode(preferences)
        else PlaybackSourceMode.Official

    fun writeMode(preferences: SharedPreferences, mode: PlaybackSourceMode) {
        preferences.edit().putString(SOURCE_MODE, mode.wire).apply()
    }

    fun writePreferSpatial(preferences: SharedPreferences, enabled: Boolean) {
        preferences.edit().putBoolean(PREFER_SPATIAL, enabled).apply()
    }

    internal fun classifyNetwork(
        wifi: Boolean, cellular: Boolean, metered: Boolean, connected: Boolean, known: Boolean,
    ): PlaybackNetwork = when {
        !connected -> PlaybackNetwork.Offline
        !known -> PlaybackNetwork.Unknown
        wifi -> PlaybackNetwork.Wifi
        cellular || metered -> PlaybackNetwork.Cellular
        else -> PlaybackNetwork.Other
    }

    private fun activeNetwork(context: Context): PlaybackNetwork {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return PlaybackNetwork.Unknown
        val active = manager.activeNetwork ?: return PlaybackNetwork.Offline
        val capabilities = manager.getNetworkCapabilities(active) ?: return PlaybackNetwork.Unknown
        val connected = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return classifyNetwork(
            wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            metered = manager.isActiveNetworkMetered || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            connected = connected,
            known = true,
        )
    }
}

internal fun currentQualityPreference(preferences: SharedPreferences, context: Context? = null): PlaybackPreference {
    val target = if (context == null) {
        PlaybackPreferenceStore.migrateLegacy(preferences)
        val network = PlaybackNetwork.Unknown
        if (network == PlaybackNetwork.Wifi) {
            PlaybackQualityTarget(AudioQuality.fromWire(preferences.getString("playback-wifi-quality", null)),
                preferences.getBoolean("playback-wifi-highest", false))
        } else {
            PlaybackQualityTarget(AudioQuality.fromWire(preferences.getString("playback-cellular-quality", null)),
                preferences.getBoolean("playback-cellular-highest", false))
        }
    } else PlaybackPreferenceStore.read(preferences, context).active
    val mode = PlaybackPreferenceStore.sourceMode(preferences)
    val spatial = preferences.getBoolean("playback-prefer-spatial-audio", false)
    return PlaybackPreference(target.quality, target.highest, sourceMode = mode, preferSpatialAudio = spatial)
}
