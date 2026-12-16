// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncedSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("coda", 0)

    @Test fun freshLyricsShowTranslationOnlyAndRespectSavedRomanization() {
        val settings = SyncedSettings(app)
        assertFalse(prefs.showLyricRomanization)
        assertEquals("off", settings.values()[SyncedSettings.ANNOTATION])
        assertEquals(true, settings.values()[SyncedSettings.TRANSLATION])
        prefs.edit().putBoolean("lyrics-romanization", true).apply()
        assertTrue(prefs.showLyricRomanization)
        assertEquals("romaji", settings.values()[SyncedSettings.ANNOTATION])
    }

    @Test fun rejectsAllInvalidKnownFieldsBeforeWritingAnything() {
        val settings = SyncedSettings(app)
        val before = prefs.all
        val invalid = mapOf(
            "settings.audioQuality" to "master",
            "settings.alwaysHighestAudioQuality" to "true",
            "settings.wifiPlaybackQuality" to "sky",
            "settings.cellularPlaybackQuality" to "jymaster",
            "settings.preferSpatialAudio" to 1.0,
            "settings.lyricsAnnotation" to "other",
            "settings.showLyricsTranslation" to 1,
            "settings.appearance" to "blue",
            "settings.showMainWindowAmbientBackground" to 0,
            "settings.mainWindowAmbientBackgroundIntensity" to Double.NaN,
            "settings.verbatimLyrics" to "false",
        )
        assertEquals(SyncedSettings.knownKeys, invalid.keys)
        for ((key, value) in invalid) {
            assertThrows(IOException::class.java) {
                settings.apply(mapOf("settings.showLyricsTranslation" to false, key to value))
            }
            assertEquals(before, prefs.all)
        }
        for (invalidValue in listOf(0.49, 1.51, Double.POSITIVE_INFINITY, "1.2")) {
            assertThrows(IOException::class.java) { settings.validate(mapOf(SyncedSettings.INTENSITY to invalidValue)) }
        }
    }

    @Test fun onlyPortableFieldsChangeAndLegacyDataStaysLocal() {
        val settings = SyncedSettings(app)
        prefs.edit().putBoolean("lyrics-romanization", true).apply()
        val expected = mapOf(
            "settings.wifiPlaybackQuality" to "master",
            "settings.cellularPlaybackQuality" to "highest",
            "settings.preferSpatialAudio" to true,
            "settings.lyricsAnnotation" to "off",
            "settings.showLyricsTranslation" to false,
        )
        settings.apply(expected + mapOf(
            "settings.audioQuality" to "sky", "settings.alwaysHighestAudioQuality" to true,
            "settings.appearance" to "dark", "settings.showMainWindowAmbientBackground" to true,
            "settings.verbatimLyrics" to false, "settings.mainWindowAmbientBackgroundIntensity" to 0.5,
            "future.feature" to listOf("unrecognized"),
        ))
        assertEquals(expected, settings.values())
        assertEquals(AudioQuality.Master, PlaybackPreferenceStore.read(prefs, app).wifi.quality)
        assertTrue(PlaybackPreferenceStore.read(prefs, app).cellular.highest)
        assertFalse(prefs.contains("audio-quality"))
        assertFalse(prefs.contains("sync-quality-dirty"))
        settings.apply(mapOf(SyncedSettings.ANNOTATION to "furigana"))
        assertFalse(prefs.getBoolean("lyrics-romanization", true))
        assertEquals("furigana", settings.values()[SyncedSettings.ANNOTATION])
        settings.apply(mapOf(SyncedSettings.ANNOTATION to "romaji"))
        assertTrue(prefs.getBoolean("lyrics-romanization", false))
        assertEquals("romaji", settings.values()[SyncedSettings.ANNOTATION])
    }

    @Test fun equalProjectionDoesNotRewriteAndroidOnlyMixesOrTriggerAnEditLoop() {
        val settings = SyncedSettings(app)
        PlaybackPreferenceStore.migrateLegacy(prefs)
        PlaybackPreferenceStore.writeTarget(prefs, PlaybackNetwork.Wifi, PlaybackQualityTarget(AudioQuality.Spatial))
        PlaybackPreferenceStore.writeTarget(prefs, PlaybackNetwork.Cellular, PlaybackQualityTarget(AudioQuality.Effect))
        val expected = settings.values()
        assertEquals("hires", expected[SyncedSettings.WIFI])
        assertEquals("hires", expected[SyncedSettings.CELLULAR])
        val writes = mutableListOf<String?>()
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> writes.add(key) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            settings.apply(expected)
            assertTrue(writes.isEmpty())
            val actual = PlaybackPreferenceStore.read(prefs, app)
            assertEquals(AudioQuality.Spatial, actual.wifi.quality)
            assertEquals(AudioQuality.Effect, actual.cellular.quality)
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
}
