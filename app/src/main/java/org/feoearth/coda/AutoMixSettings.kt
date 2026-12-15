// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private class MixPreferences(private val prefs: SharedPreferences) {
    var revision by mutableIntStateOf(0)

    fun getBoolean(key: String, default: Boolean): Boolean {
        @Suppress("UNUSED_VARIABLE") val observed = revision
        return prefs.getBoolean(key, default)
    }

    fun options(): MixOptions {
        @Suppress("UNUSED_VARIABLE") val observed = revision
        return MixOptions.read(prefs)
    }

    fun edit() = prefs.edit()
}

@Composable
private fun mixPrefs(only: String? = null): MixPreferences {
    val context = LocalContext.current
    val prefs = remember(context) { Library(context).preferences }
    val observed = remember(prefs) { MixPreferences(prefs) }
    DisposableEffect(prefs, only) {
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == null || key == only || (only == null && key.startsWith("automix."))) {
                    observed.revision++
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return observed
}

@Composable
internal fun AutoMixSettingsLink(open: () -> Unit) {
    val enabled = mixPrefs(MIX_ENABLED).getBoolean(MIX_ENABLED, false)
    SettingsLine(SettingsPage.AutoMix.title, if (!RuntimeSafety.mode.extensions) "已暂停" else if (enabled) "已开启" else "已关闭", icon = SettingsIcons.AutoMix,
        kind = SettingsRowKind.Page, action = open)
}

@Composable
internal fun PlaybackLoudnessSetting() {
    val prefs = mixPrefs(MIX_NORMALIZE)
    SettingsToggle("响度均衡", prefs.getBoolean(MIX_NORMALIZE, false),
        { prefs.edit().putBoolean(MIX_NORMALIZE, it).apply() },
        subtitle = if (!RuntimeSafety.mode.extensions) PAUSED_SETTING else "根据播放中的音频调整响度，减小歌曲之间的音量差异。")
}

@Composable
internal fun AutoMixSettings() {
    val prefs = mixPrefs()
    var debug by rememberSaveable { mutableStateOf(false) }
    @Composable
    fun toggle(name: String, key: String, default: Boolean, hint: String? = null) {
        SettingsToggle(name, prefs.getBoolean(key, default),
            { prefs.edit().putBoolean(key, it).apply() }, subtitle = hint)
    }

    @Composable
    fun slider(title: String, key: String, selected: Int, range: IntRange, step: Int = 1, label: (Int) -> String) {
        var value by remember(selected) { mutableIntStateOf(selected) }
        SettingsDivider()
        SettingsLine(title, label(value))
        CodaSlider(value, range, title, label(value), { value = it },
            { prefs.edit().putInt(key, it).apply() },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), increment = step)
    }

    val enabled = prefs.getBoolean(MIX_ENABLED, false)
    val o = prefs.options()
    val footer = when {
        !enabled -> null
        o.smart -> "在设备上分析整曲的节拍、段落变化、能量与频谱，联合选择前后两首的自然衔接位置。" + o.fallback.detail
        else -> "不分析歌曲，按固定时长重叠播放前后两首歌曲。" + o.curve.detail
    }
    SettingsSection("AutoMix", footer = footer) {
        toggle("AutoMix", MIX_ENABLED, false, if (!RuntimeSafety.mode.extensions) "$PAUSED_SETTING，退出完整安全模式后生效" else "在歌曲之间平滑过渡，不再生硬切歌。")
        if (enabled) {
            SettingsDivider()
            SettingsChoice("混音方式", o.method, MixMethod.entries, MixMethod::label) {
                prefs.edit().putString(MIX_METHOD, it.name).apply()
            }
            if (o.smart) {
                SettingsDivider()
                SettingsChoice("过渡长度", o.bars, MixOptions.lengths, { "$it 小节" }) {
                    prefs.edit().putInt(MIX_BARS, it).apply()
                }
                SettingsDivider()
                SettingsChoice("提前结束", o.earlyBars, MixOptions.early, {
                    if (it == 0) "播放到结尾" else "提前 $it 小节"
                }) { prefs.edit().putInt(MIX_EARLY, it).apply() }
                SettingsDivider()
                toggle("速度匹配", MIX_SPEED, true, "过渡期间微调速度，让两首歌的节拍对齐。")
                if (o.speed) slider("最大速度调整", MIX_LIMIT, (o.maxPercent * 2).toInt(), MixOptions.halfPercents) {
                    if (it % 2 == 0) "${it / 2}%" else "${it / 2}.5%"
                }
                SettingsDivider()
                toggle("跳过安静的开头", MIX_SKIP, true)
                SettingsDivider()
                toggle("分析在线歌曲", MIX_ONLINE, true, "关闭后只分析已缓存或已下载的歌曲，可节省流量。")
                slider("最低分析置信度", MIX_CONFIDENCE, o.confidence, MixOptions.thresholds, 2) { "$it%" }
                SettingsDivider()
                SettingsChoice("分析失败时", o.fallback, MixFallback.entries, MixFallback::label) {
                    prefs.edit().putString(MIX_FALLBACK, it.name).apply()
                }
            } else {
                slider("交叉淡化时长", MIX_DURATION, o.fixedDuration, MixOptions.durations) { "$it 秒" }
            }
            SettingsDivider()
            SettingsChoice("淡化曲线", o.curve, MixCurve.entries, MixCurve::label) {
                prefs.edit().putString(MIX_CURVE, it.name).apply()
            }
            slider("提前准备", MIX_PRELOAD, o.preload, MixOptions.leads, 10) { "结束前 $it 秒" }
            SettingsDivider()
            SettingsLine("恢复默认设置") {
                prefs.edit().also { editor -> MixOptions.keys.forEach(editor::remove) }.apply()
            }
            SettingsDivider()
            SettingsLine("AutoMix 调试", if (debug) "收起" else "展开") { debug = !debug }
            if (debug && !RuntimeSafety.mode.extensions) {
                SettingsLine(PAUSED_SETTING)
            } else if (debug) {
                val state by MixMonitor.debug.collectAsStateWithLifecycle()
                SettingsDivider()
                SettingsLine("分析与过渡", subtitle = state)
                val summary by MixMonitor.summary.collectAsStateWithLifecycle()
                if (summary.isNotBlank()) {
                    SettingsDivider()
                    SettingsLine("本次运行", subtitle = summary)
                }
            }
        }
    }
}
