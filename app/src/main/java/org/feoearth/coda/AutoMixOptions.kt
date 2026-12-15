// SPDX-License-Identifier: GPL-3.0-only
// Coda v0.1.6 / MeloX 8dc11423. See ThirdPartyNotices/MeloX.md.
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.core.content.edit

internal const val MIX_ENABLED = "automix.enabled"
internal const val MIX_NORMALIZE = "automix.normalize"
internal const val MIX_METHOD = "automix.method"
internal const val MIX_BARS = "automix.bars"
internal const val MIX_EARLY = "automix.early"
internal const val MIX_SPEED = "automix.speed"
internal const val MIX_LIMIT = "automix.halfPercent"
internal const val MIX_SKIP = "automix.skip"
internal const val MIX_ONLINE = "automix.online"
internal const val MIX_CONFIDENCE = "automix.confidence"
internal const val MIX_FALLBACK = "automix.fallback"
internal const val MIX_CURVE = "automix.curve"
internal const val MIX_DURATION = "automix.duration"
internal const val MIX_PRELOAD = "automix.preload"

internal enum class MixMethod(val label: String) {
    Smart("智能混音"), Crossfade("固定交叉淡化")
}

internal enum class MixFallback(val label: String, val detail: String) {
    Crossfade("固定交叉淡化", "分析失败或置信度不足时，仍按设定时长重叠播放，并遵守上一首的提前结束位置。"),
    Short("短交叉淡化", "分析失败时只进行 3 秒重叠，并遵守上一首的提前结束位置。"),
    Gapless("普通切歌", "分析失败时等待当前歌曲结束，再开始下一首。")
}

internal enum class MixCurve(val label: String, val detail: String) {
    Power("等功率", "让交叉淡化中段保持较稳定的听感响度，适合大多数歌曲。"),
    Smooth("平滑", "开头和结尾变化更缓和，适合舒缓歌曲。"),
    Linear("线性", "音量按固定速度变化，效果直接。")
}

internal data class MixOptions(
    val method: MixMethod = MixMethod.Smart,
    val bars: Int = 8,
    val earlyBars: Int = 4,
    val speed: Boolean = true,
    val maxPercent: Double = 5.0,
    val skipQuiet: Boolean = true,
    val online: Boolean = true,
    val confidence: Int = 42,
    val fallback: MixFallback = MixFallback.Crossfade,
    val curve: MixCurve = MixCurve.Power,
    val fixedDuration: Int = 8,
    val preload: Int = 90,
) {
    val threshold get() = confidence / 100.0
    val smart get() = method == MixMethod.Smart
    val lead get() = if (smart) maxOf(60, preload) else preload

    companion object {
        val lengths = listOf(4, 8, 16)
        val early = listOf(0, 2, 4, 8)
        val halfPercents = 2..16
        val thresholds = 20..80
        val durations = 3..20
        val leads = 30..180
        val keys = listOf(MIX_METHOD, MIX_BARS, MIX_EARLY, MIX_SPEED, MIX_LIMIT, MIX_SKIP, MIX_ONLINE,
            MIX_CONFIDENCE, MIX_FALLBACK, MIX_CURVE, MIX_DURATION, MIX_PRELOAD, "automix.limit")

        fun migrate(prefs: SharedPreferences) {
            val obsolete = listOf("automix.order", "automix.order.active", "automix.transitions",
                "automix.ramp", "automix.dominant", "automix.score", "automix.intent", "automix.limit")
            if (obsolete.none(prefs::contains)) return
            prefs.edit {
                if (!prefs.getBoolean("automix.transitions", true)) putBoolean(MIX_ENABLED, false)
                if (prefs.contains("automix.limit") && !prefs.contains(MIX_LIMIT))
                    putInt(MIX_LIMIT, (prefs.getInt("automix.limit", 5) * 2).coerceIn(halfPercents))
                obsolete.forEach { remove(it) }
            }
        }

        fun read(prefs: SharedPreferences): MixOptions {
            val d = MixOptions()
            fun <T : Enum<T>> option(key: String, values: List<T>, fallback: T): T {
                val name = prefs.getString(key, null)
                return values.firstOrNull { it.name == name } ?: fallback
            }
            val previousLimit = prefs.getInt("automix.limit", d.maxPercent.toInt())
            return MixOptions(
                option(MIX_METHOD, MixMethod.entries, d.method),
                prefs.getInt(MIX_BARS, d.bars).takeIf { it in lengths } ?: d.bars,
                prefs.getInt(MIX_EARLY, d.earlyBars).takeIf { it in early } ?: d.earlyBars,
                prefs.getBoolean(MIX_SPEED, d.speed),
                prefs.getInt(MIX_LIMIT, previousLimit * 2).coerceIn(halfPercents) / 2.0,
                prefs.getBoolean(MIX_SKIP, d.skipQuiet),
                prefs.getBoolean(MIX_ONLINE, d.online),
                (prefs.getInt(MIX_CONFIDENCE, d.confidence).coerceIn(thresholds) + 1) / 2 * 2,
                option(MIX_FALLBACK, MixFallback.entries, d.fallback),
                option(MIX_CURVE, MixCurve.entries, d.curve),
                prefs.getInt(MIX_DURATION, d.fixedDuration).coerceIn(durations),
                (prefs.getInt(MIX_PRELOAD, d.preload).coerceIn(leads) + 5) / 10 * 10,
            )
        }
    }
}
