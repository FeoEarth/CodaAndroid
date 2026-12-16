// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import java.io.IOException

internal val SharedPreferences.showLyricRomanization: Boolean
    get() = getBoolean("lyrics-romanization", false)

/** Coda 575e364 SyncedPreferences.swift. The record merger retains fields this device does not own. */
internal class SyncedSettings(private val context: Context) {
    private val preferences = context.getSharedPreferences("coda", Context.MODE_PRIVATE)

    fun values(): Map<String, Any> {
        val settings = PlaybackPreferenceStore.read(preferences, context)
        return mapOf(
            WIFI to settings.wifi.portable(),
            CELLULAR to settings.cellular.portable(),
            SPATIAL to settings.preferSpatialAudio,
            TRANSLATION to preferences.getBoolean("lyrics-translation", true),
            ANNOTATION to when {
                preferences.showLyricRomanization -> "romaji"
                preferences.getBoolean(FURIGANA, false) -> "furigana"
                else -> "off"
            },
        )
    }

    fun validate(fields: Map<String, Any>) {
        for ((key, value) in fields) {
            val valid = when (key) {
                WIFI, CELLULAR -> value is String && value in levels
                QUALITY -> value is String && AudioQuality.parse(value) != null
                ANNOTATION -> value == "off" || value == "romaji" || value == "furigana"
                APPEARANCE -> value == "auto" || value == "light" || value == "dark"
                INTENSITY -> value is Number && value.toDouble() in 0.5..1.5
                SPATIAL, TRANSLATION, HIGHEST_QUALITY, VERBATIM,
                AMBIENT -> value is Boolean
                else -> true
            }
            if (!valid) throw IOException("同步设置字段无效 · $key")
        }
    }

    fun apply(fields: Map<String, Any>) {
        validate(fields)
        if (fields.keys.none { it in writableKeys }) return
        val current = PlaybackPreferenceStore.read(preferences, context)
        fun update(network: PlaybackNetwork, target: PlaybackQualityTarget, level: Any?) {
            // Both Android mixes project to hires. A round-trip must not turn them into ordinary Hi-Res.
            if (level !is String || level == target.portable()) return
            val next = when (level) {
                "highest" -> target.copy(highest = true)
                "master" -> PlaybackQualityTarget(AudioQuality.Master)
                else -> PlaybackQualityTarget(AudioQuality.fromWire(level))
            }
            PlaybackPreferenceStore.writeTarget(preferences, network, next, mirrorLegacy = false)
        }
        update(PlaybackNetwork.Wifi, current.wifi, fields[WIFI])
        update(PlaybackNetwork.Cellular, current.cellular, fields[CELLULAR])
        (fields[SPATIAL] as? Boolean)?.let { value ->
            if (value != current.preferSpatialAudio) PlaybackPreferenceStore.writePreferSpatial(preferences, value)
        }
        val edit = preferences.edit()
        var changed = false
        (fields[TRANSLATION] as? Boolean)?.let { value ->
            if (value != preferences.getBoolean("lyrics-translation", true)) {
                edit.putBoolean("lyrics-translation", value)
                changed = true
            }
        }
        (fields[ANNOTATION] as? String)?.let { value ->
            // The Swift app also treats the retired furigana option as off on screen.
            // Remember its exact wire value until the user switches the annotation.
            if ((value == "romaji") != preferences.showLyricRomanization) {
                edit.putBoolean("lyrics-romanization", value == "romaji")
                changed = true
            }
            if ((value == "furigana") != preferences.getBoolean(FURIGANA, false)) {
                if (value == "furigana") edit.putBoolean(FURIGANA, true) else edit.remove(FURIGANA)
                changed = true
            }
        }
        if (changed) edit.apply()
    }

    private fun PlaybackQualityTarget.portable() = when {
        highest -> "highest"
        quality == AudioQuality.Master -> "master"
        quality == AudioQuality.Effect || quality == AudioQuality.Spatial -> "hires"
        else -> quality.wire
    }

    companion object {
        const val WIFI = "settings.wifiPlaybackQuality"
        const val CELLULAR = "settings.cellularPlaybackQuality"
        const val SPATIAL = "settings.preferSpatialAudio"
        const val TRANSLATION = "settings.showLyricsTranslation"
        const val ANNOTATION = "settings.lyricsAnnotation"
        const val QUALITY = "settings.audioQuality"
        const val HIGHEST_QUALITY = "settings.alwaysHighestAudioQuality"
        const val APPEARANCE = "settings.appearance"
        const val INTENSITY = "settings.mainWindowAmbientBackgroundIntensity"
        const val VERBATIM = "settings.verbatimLyrics"
        const val AMBIENT = "settings.showMainWindowAmbientBackground"
        private val writableKeys = setOf(WIFI, CELLULAR, SPATIAL, TRANSLATION, ANNOTATION)
        val knownKeys = writableKeys + setOf(QUALITY, HIGHEST_QUALITY, APPEARANCE, INTENSITY, VERBATIM, AMBIENT)
        private const val FURIGANA = "sync-lyrics-annotation-furigana"
        private val levels = setOf("standard", "higher", "exhigh", "lossless", "hires", "master", "highest")
    }
}
