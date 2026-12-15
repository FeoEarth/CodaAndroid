// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.edit

internal enum class WidgetStyle(val label: String) {
    Clear("Liquid Glass Clear"), Tinted("Liquid Glass Tinted"), Expressive("Material 3 Expressive"),
    Minimal("极简透明"), Artwork("封面取色"),
}

internal enum class WidgetContent(val label: String, val minimum: WidgetSize) {
    Cover("封面", WidgetSize.Compact),
    Title("歌曲名", WidgetSize.Standard), Artist("歌手", WidgetSize.Standard),
    Skip("上一首和下一首", WidgetSize.Standard),
    Progress("播放进度", WidgetSize.Large), Controls("本地收藏和播放模式", WidgetSize.Large),
    Output("输出设备", WidgetSize.Large),
}

internal data class WidgetAppearance(
    val style: WidgetStyle = WidgetStyle.Clear, val opacity: Int = 80, val texture: Boolean = true,
    val content: Set<WidgetContent> = WidgetContent.entries.toSet(), val darkInk: Boolean = false,
) {
    val allowsDarkInk get() = style == WidgetStyle.Minimal || style == WidgetStyle.Clear

    fun encode() = listOf(style.name, opacity.coerceIn(0, 100), texture,
        content.joinToString(",") { it.name }, darkInk).joinToString("|")

    companion object {
        fun decode(encoded: String?): WidgetAppearance {
            val parts = encoded?.split('|')?.takeIf { it.size in 4..5 } ?: return WidgetAppearance()
            val names = parts[3].split(',')
            return WidgetAppearance(WidgetStyle.entries.firstOrNull { it.name == parts[0] } ?: WidgetStyle.Clear,
                parts[1].toIntOrNull()?.coerceIn(0, 100) ?: 80, parts[2].toBooleanStrictOrNull() ?: true,
                WidgetContent.entries.filterTo(mutableSetOf()) { it.name in names }, parts.getOrNull(4).toBoolean())
        }
    }
}

/** Only persist display choices, never metadata or pixels. Keys are launcher instance IDs. */
internal class WidgetPreferences(context: Context) {
    private val preferences = context.getSharedPreferences("widget-appearance", Context.MODE_PRIVATE)
    fun read(id: Int) = WidgetAppearance.decode(preferences.getString(id.toString(), null))
    // The launcher must receive RESULT_CANCELED if the write fails. KTX edit() discards commit's result.
    @Suppress("UseKtx")
    fun save(id: Int, appearance: WidgetAppearance) = preferences.edit().putString(id.toString(), appearance.encode()).commit()
    fun remove(ids: IntArray) = preferences.edit { ids.forEach { remove(it.toString()) } }
    fun restore(oldIds: IntArray, newIds: IntArray) {
        val copies = oldIds.zip(newIds).map { (old, new) -> new to read(old) }
        preferences.edit {
            oldIds.forEach { remove(it.toString()) }
            copies.forEach { (id, appearance) -> putString(id.toString(), appearance.encode()) }
        }
    }
}

internal data class WidgetHost(val options: Bundle, val appearance: WidgetAppearance)

internal fun Context.widgetIds(): Map<Int, WidgetSize> {
    val manager = getSystemService(AppWidgetManager::class.java) ?: return emptyMap()
    return buildMap {
        for (size in WidgetSize.entries) {
            for (id in manager.getAppWidgetIds(ComponentName(this@widgetIds, size.provider))) put(id, size)
        }
    }
}
