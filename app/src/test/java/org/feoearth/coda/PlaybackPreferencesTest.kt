// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class PlaybackPreferencesTest {
    @Test fun freshInstallStartsAtExtraAndExistingStandardRemainsExplicit() {
        val fresh = memoryPreferences(emptyMap())
        assertEquals(AudioQuality.Extra, currentQualityPreference(fresh).quality)
        assertEquals("exhigh", fresh.getString("playback-wifi-quality", null))
        assertEquals("exhigh", fresh.getString("playback-cellular-quality", null))

        val upgraded = memoryPreferences(mapOf("audio-quality" to "standard", "playback-wifi-quality" to "lossless"))
        assertEquals(AudioQuality.Standard, currentQualityPreference(upgraded).quality)
        assertEquals("lossless", upgraded.getString("playback-wifi-quality", null))
    }

    @Test fun legacyQualityMigratesToBothNetworksOnceWithoutOverwritingExistingValues() {
        val preferences = memoryPreferences(mapOf(
            "audio-quality" to AudioQuality.Extra.wire,
            "always-highest-quality" to false,
            "playback-wifi-quality" to AudioQuality.Lossless.wire,
            "playback-cellular-highest" to true,
        ))

        PlaybackPreferenceStore.migrateLegacy(preferences)
        assertEquals(AudioQuality.Lossless.wire, preferences.getString("playback-wifi-quality", null))
        assertFalse(preferences.getBoolean("playback-wifi-highest", true))
        assertEquals(AudioQuality.Extra.wire, preferences.getString("playback-cellular-quality", null))
        assertTrue(preferences.getBoolean("playback-cellular-highest", false))

        preferences.edit().putString("audio-quality", AudioQuality.Standard.wire)
            .putBoolean("always-highest-quality", true).apply()
        PlaybackPreferenceStore.migrateLegacy(preferences)
        assertEquals(AudioQuality.Lossless.wire, preferences.getString("playback-wifi-quality", null))
        assertEquals(AudioQuality.Extra.wire, preferences.getString("playback-cellular-quality", null))
        assertFalse(preferences.getBoolean("playback-wifi-highest", true))
        assertTrue(preferences.getBoolean("playback-cellular-highest", false))
    }

    @Test fun nonWifiNetworkClassificationIsConservativeAndDistinguishesOffline() {
        assertEquals(PlaybackNetwork.Wifi,
            PlaybackPreferenceStore.classifyNetwork(wifi = true, cellular = false, metered = false, connected = true, known = true))
        assertEquals(PlaybackNetwork.Cellular,
            PlaybackPreferenceStore.classifyNetwork(wifi = false, cellular = true, metered = false, connected = true, known = true))
        assertEquals(PlaybackNetwork.Cellular,
            PlaybackPreferenceStore.classifyNetwork(wifi = false, cellular = false, metered = true, connected = true, known = true))
        assertEquals(PlaybackNetwork.Other,
            PlaybackPreferenceStore.classifyNetwork(wifi = false, cellular = false, metered = false, connected = true, known = true))
        assertEquals(PlaybackNetwork.Offline,
            PlaybackPreferenceStore.classifyNetwork(wifi = false, cellular = false, metered = false, connected = false, known = true))
        assertEquals(PlaybackNetwork.Unknown,
            PlaybackPreferenceStore.classifyNetwork(wifi = false, cellular = false, metered = false, connected = true, known = false))
    }

    @Test fun explicitUnknownNetworkFallsBackToCellularPreferenceAndCarriesMode() {
        val preferences = memoryPreferences(mapOf(
            "playback-wifi-quality" to AudioQuality.Master.wire,
            "playback-cellular-quality" to AudioQuality.HiRes.wire,
            "playback-source-mode" to PlaybackSourceMode.ThirdParty.wire,
            "playback-prefer-spatial-audio" to true,
            "playback-network-preferences-migrated-v1" to true,
        ))
        val preference = currentQualityPreference(preferences)
        assertEquals(AudioQuality.HiRes, preference.quality)
        assertEquals(PlaybackSourceMode.ThirdParty, preference.sourceMode)
        assertTrue(preference.preferSpatialAudio)
    }

    @Test fun sourceSwitchCommandOverridesStaleModeAndSpatialPreference() {
        val stored = PlaybackPreference(AudioQuality.Lossless, highest = false,
            sourceMode = PlaybackSourceMode.Official, preferSpatialAudio = false)

        val command = stored.withCommandOverrides(PlaybackSourceMode.ThirdParty.wire, true)

        assertEquals(AudioQuality.Lossless, command.quality)
        assertEquals(PlaybackSourceMode.ThirdParty, command.sourceMode)
        assertTrue(command.preferSpatialAudio)
        assertEquals(stored, stored.withCommandOverrides(null, null))
    }

    @Test fun otherAndUnknownNetworksSelectConservativePreferenceTargets() {
        assertEquals(PlaybackNetwork.Wifi, PlaybackNetwork.Other.preferenceTarget)
        assertEquals(PlaybackNetwork.Cellular, PlaybackNetwork.Unknown.preferenceTarget)
        assertEquals(PlaybackNetwork.Cellular, PlaybackNetwork.Offline.preferenceTarget)
    }

    @Test fun inactiveNetworkEditDoesNotOverwriteLegacySingleQualityOrMarkItDirty() {
        val preferences = memoryPreferences(mapOf(
            "audio-quality" to AudioQuality.Standard.wire,
            "sync-quality-dirty" to false,
            "playback-cellular-quality" to AudioQuality.Higher.wire,
        ))

        PlaybackPreferenceStore.writeTarget(
            preferences, PlaybackNetwork.Wifi, PlaybackQualityTarget(AudioQuality.Lossless), mirrorLegacy = false,
        )

        assertEquals(AudioQuality.Lossless.wire, preferences.getString("playback-wifi-quality", null))
        assertEquals(AudioQuality.Standard.wire, preferences.getString("audio-quality", null))
        assertFalse(preferences.getBoolean("sync-quality-dirty", true))
        assertEquals(AudioQuality.Higher.wire, preferences.getString("playback-cellular-quality", null))
    }

    @Test fun spatialPreferenceRetainsSpecialExpectedQualityAsFallback() {
        val order = AudioQualityPolicy.order(MusicProvider.Netease, AudioQuality.Master, false, preferSpatialAudio = true)
        assertEquals(AudioQuality.Spatial, order.first())
        assertTrue(AudioQuality.Master in order)
        assertTrue(AudioQuality.HiRes in order)
    }

    private fun memoryPreferences(initial: Map<String, Any>): SharedPreferences {
        val values = initial.toMutableMap()
        fun editor(): SharedPreferences.Editor {
            val changes = linkedMapOf<String, Any?>()
            lateinit var editor: SharedPreferences.Editor
            editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
                arrayOf(SharedPreferences.Editor::class.java)) { _, method, args ->
                val key = args?.getOrNull(0) as? String
                when (method.name) {
                    "putString", "putBoolean", "putInt", "putLong", "putFloat" -> {
                        changes[key!!] = args?.getOrNull(1)
                        editor
                    }
                    "remove" -> { changes[key!!] = null; editor }
                    "clear" -> { values.clear(); editor }
                    "apply", "commit" -> {
                        changes.forEach { (name, value) -> if (value == null) values.remove(name) else values[name] = value }
                        if (method.name == "commit") true else null
                    }
                    else -> null
                }
            } as SharedPreferences.Editor
            return editor
        }
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, args ->
            val key = args?.getOrNull(0) as? String
            when (method.name) {
                "getString", "getBoolean", "getInt", "getLong", "getFloat" -> values[key] ?: args?.getOrNull(1)
                "contains" -> key in values
                "edit" -> editor()
                else -> null
            }
        } as SharedPreferences
    }
}
