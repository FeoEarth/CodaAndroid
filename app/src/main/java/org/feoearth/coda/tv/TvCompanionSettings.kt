// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject

/** Settings for a live paired TV. Never add device-only preferences to the portable sync bundle. */
internal object TvCompanionSettings {
    private val qualities = AudioQuality.entries.map { it.wire }
    private val cacheLimits = setOf(0, 500, 1000, 2000, 5000, 10000)
    private val switches = setOf(
        "wifiHighest", "preferSpatialAudio", "showLyricsTranslation", "showLyricsRomanization",
        "stayAwake", "tvCoverFlow", "mixAudio", "alternates", "localLyrics", "reduceTransparency",
        "audioCache", MIX_ENABLED, MIX_NORMALIZE, MIX_SPEED, MIX_SKIP, MIX_ONLINE,
    )
    private val choices = mapOf(
        "appearance" to AppAppearance.entries.map { it.name },
        "glassMode" to GlassMode.entries.map { it.name },
        "tvPureLyricsScale" to TvPureLyricsScale.entries.map { it.name },
        "tvOverscanPreset" to TvOverscanPreset.entries.map { it.name },
        "logMode" to LogMode.entries.map { it.name },
        "wifiQuality" to qualities,
        "downloadQuality" to qualities + listOf("follow", "highest"),
        "sourceMode" to PlaybackSourceMode.entries.map { it.wire },
        MIX_METHOD to MixMethod.entries.map { it.name },
        MIX_FALLBACK to MixFallback.entries.map { it.name },
        MIX_CURVE to MixCurve.entries.map { it.name },
    )

    fun valid(patch: JSONObject): Boolean = patch.length() > 0 && patch.keys().asSequence().all { key ->
        val value = patch.opt(key)
        when (key) {
            in switches -> value is Boolean
            in choices -> value is String && value in choices.getValue(key)
            "network" -> value is JSONObject && value.length() > 0 && value.keys().asSequence().all { option ->
                when (option) {
                    "http" -> HttpPolicy.entries.any { it.name == value.opt(option) }
                    "direct", "audio", "local", "systemDns", "fakeIp" -> value.opt(option) is Boolean
                    else -> false
                }
            }
            else -> value is Int && when (key) {
                MIX_BARS -> value in MixOptions.lengths
                MIX_EARLY -> value in MixOptions.early
                MIX_LIMIT -> value in MixOptions.halfPercents
                MIX_CONFIDENCE -> value in MixOptions.thresholds && value % 2 == 0
                MIX_DURATION -> value in MixOptions.durations
                MIX_PRELOAD -> value in MixOptions.leads && value % 10 == 0
                "sleepTimer" -> value in listOf(-1, 0, 15, 30, 45, 60, 90)
                "cacheLimitMb" -> value in cacheLimits
                "downloadCount" -> value in 1..4
                else -> false
            }
        }
    }

    fun read(app: Context): JSONObject {
        val prefs = Library(app).preferences
        val mix = MixOptions.read(prefs)
        val glass = app.getSharedPreferences("liquid-glass", Context.MODE_PRIVATE)
        val downloads = DownloadManager.obtain(app).settings.value
        val timer = when (val current = PlaybackSleepTimer.state.value) {
            SleepTimerState.Off -> 0
            SleepTimerState.EndOfTrack -> -1
            is SleepTimerState.Countdown -> ((current.deadline - SystemClock.elapsedRealtime() + 59999) / 60000).coerceAtLeast(1)
        }
        return TvConnectSync.readSettingsJson(app)
            .put("glassMode", glass.getString("mode", GlassMode.Auto.name))
            .put("reduceTransparency", glass.getBoolean("reduce-transparency", false))
            .put("mixAudio", prefs.getBoolean(MIX_AUDIO, false))
            .put("localLyrics", prefs.getBoolean("lyric-local-online", false))
            .put("sourceMode", PlaybackPreferenceStore.configuredMode(prefs).wire)
            .put("alternates", prefs.getBoolean("alternate-streams", true))
            .put("sleepTimer", timer)
            .put(MIX_NORMALIZE, prefs.getBoolean(MIX_NORMALIZE, false))
            .put(MIX_ENABLED, prefs.getBoolean(MIX_ENABLED, false))
            .put(MIX_METHOD, mix.method.name)
            .put(MIX_BARS, mix.bars)
            .put(MIX_EARLY, mix.earlyBars)
            .put(MIX_SPEED, mix.speed)
            .put(MIX_LIMIT, (mix.maxPercent * 2).toInt())
            .put(MIX_SKIP, mix.skipQuiet)
            .put(MIX_ONLINE, mix.online)
            .put(MIX_CONFIDENCE, mix.confidence)
            .put(MIX_FALLBACK, mix.fallback.name)
            .put(MIX_CURVE, mix.curve.name)
            .put(MIX_DURATION, mix.fixedDuration)
            .put(MIX_PRELOAD, mix.preload)
            .put("audioCache", CacheCoordinator.isAudioCacheEnabled(app))
            .put("cacheLimitMb", CacheCoordinator.audioCacheLimitMegabytes(app))
            .put("downloadCount", downloads.maxConcurrency)
            .put("downloadQuality", with(downloads.preference) {
                when {
                    followPlayback -> "follow"
                    alwaysHighest -> "highest"
                    else -> quality.wire
                }
            })
    }

    /** Only called after validating the entire patch. Storage and cache work stays on the server worker. */
    fun apply(app: Context, patch: JSONObject, model: CodaModel?, glass: GlassController?, post: (() -> Unit) -> Unit): Boolean {
        val changed = TvConnectSync.applyNonSensitiveSettings(app, patch, model)
        val prefs = Library(app).preferences
        val edit = prefs.edit()
        var extra = false
        for (key in patch.keys()) {
            val value = patch.get(key)
            when (key) {
                MIX_ENABLED, MIX_NORMALIZE, MIX_SPEED, MIX_SKIP, MIX_ONLINE -> edit.putBoolean(key, value as Boolean)
                MIX_METHOD, MIX_FALLBACK, MIX_CURVE -> edit.putString(key, value as String)
                MIX_BARS, MIX_EARLY, MIX_LIMIT, MIX_CONFIDENCE, MIX_DURATION, MIX_PRELOAD -> edit.putInt(key, value as Int)
                "audioCache" -> CacheCoordinator.setAudioCacheEnabled(app, value as Boolean)
                "cacheLimitMb" -> CacheCoordinator.setAudioCacheLimitMegabytes(app, value as Int)
                "downloadCount" -> DownloadManager.obtain(app).updateMaxConcurrency(value as Int)
                "downloadQuality" -> with(DownloadManager.obtain(app)) {
                    when (value) {
                        "follow" -> followPlaybackQuality()
                        "highest" -> updateDefaultQuality(settings.value.preference.quality, true)
                        else -> updateDefaultQuality(AudioQuality.fromWire(value as String), false)
                    }
                }
                "glassMode" -> post {
                    val mode = GlassMode.valueOf(value as String)
                    glass?.setMode(mode) ?: GlassPreferences(app).select(mode)
                }
                "reduceTransparency" -> post {
                    glass?.setReduceTransparency(value as Boolean) ?: GlassPreferences(app).reduce(value as Boolean)
                }
                "sourceMode" -> post {
                    val mode = PlaybackSourceMode.parse(value as String)
                    model?.playbackSources?.setSourceMode(mode) ?: PlaybackPreferenceStore.writeMode(prefs, mode)
                }
                "alternates" -> post {
                    model?.playbackSources?.setAlternates(value as Boolean)
                        ?: prefs.edit().putBoolean("alternate-streams", value as Boolean).apply()
                }
                "localLyrics" -> post {
                    model?.lyricsStore?.changeLocalNetwork(value as Boolean)
                        ?: prefs.edit().putBoolean("lyric-local-online", value as Boolean).apply()
                }
                "mixAudio" -> post { model?.changeMixAudio(value as Boolean) }
                "sleepTimer" -> post {
                    model?.setSleepTimer(if (value == -1) PlaybackSleepTimer.endOfTrack() else PlaybackSleepTimer.minutes(value as Int))
                }
                else -> continue
            }
            extra = true
        }
        if (extra) edit.apply()
        return changed || extra
    }
}
