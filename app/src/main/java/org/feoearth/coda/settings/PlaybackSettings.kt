// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun PlaybackSettings(model: CodaModel, modifier: Modifier, inset: Dp, bottom: Dp) {
    SettingsList(modifier, inset, bottom) {
        item("playback") {
            SettingsSection {
                SleepTimerSetting(model)
                SettingsDivider()
                PlaybackLoudnessSetting()
            }
        }
        item("quality") { PlaybackQualitySettings(model) }
        item("routing") { SourceSettings(model.playbackSources) }
    }
}

@Composable
internal fun PlaybackQualitySettings(model: CodaModel) {
    val controls = model.playbackSources
    val settings by controls.preferenceSettings.collectAsStateWithLifecycle()
    PlaybackQualitySection(settings, controls::setPreferSpatialAudio) { network, target, selection ->
        // A repeated tap on the highest stop must not switch off the saved preference.
        if (selection == target || selection.highest && target.highest) return@PlaybackQualitySection
        // “Always highest” is a toggle over the saved underlying tier on each network.
        if (RuntimeSafety.mode.extensions && settings.activeNetwork.preferenceTarget == network) {
            if (selection.highest != target.highest && (selection.highest || selection.quality == target.quality)) {
                model.changeAlwaysHighestQuality()
            } else model.changeAudioQuality(selection.quality)
        } else {
            val quality = if (selection.highest) target.quality else selection.quality
            controls.setNetworkPreference(network, quality, selection.highest)
        }
    }
}

@Composable
private fun SourceSettings(controls: PlaybackSourceControls) {
    val settings by controls.preferenceSettings.collectAsStateWithLifecycle()
    val alternate by controls.alternates.collectAsStateWithLifecycle()
    if (!RuntimeSafety.mode.extensions) {
        var saved by remember(controls) { mutableStateOf(controls.configuredMode) }
        SettingsSection("音源", footer = "$PAUSED_SETTING，退出完整安全模式后使用已保存的选择。") {
            SourceModeControl(saved) { controls.setSourceMode(it); saved = it }
            SettingsDivider()
            SettingsToggle("允许跨平台播放", alternate, controls::setAlternates)
        }
        return
    }
    val scripts by controls.customSources.collectAsStateWithLifecycle()
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val custom = remember(scripts, installed) {
        scripts.any(controls::scriptAvailable) ||
            PluginHub.providers(matching = true).any { it.foreignAudio() && it.providesAudio() && controls.sourceEnabled(it) }
    }
    SettingsSection("音源", footer = playbackSourceNote(settings.sourceMode).takeIf { custom }) {
        if (custom) {
            PlaybackSourcePreferenceRows(settings.sourceMode, controls::setSourceMode)
            SettingsDivider()
        } else if (settings.sourceMode == PlaybackSourceMode.ThirdParty) {
            SourceActionRow("恢复自动选择", "当前没有可用的自定义音源", enabled = true) {
                controls.setSourceMode(PlaybackSourceMode.Automatic)
            }
            SettingsDivider()
        }
        SettingsToggle("允许跨平台播放", alternate, controls::setAlternates,
            subtitle = "同时匹配已授权的其他平台，选择最先达到期望音质的同一录音")
    }
}
