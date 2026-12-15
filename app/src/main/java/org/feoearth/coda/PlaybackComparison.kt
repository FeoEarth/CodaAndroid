// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.Composable

/** Entries here are capability placeholders, never playback results or failures. */
internal fun comparisonEntries(
    inventory: List<PlaybackSourceOption>, excluded: Set<String>,
) = inventory.filter { selectionSourceId(it.selection) !in excluded }

@Composable
internal fun CompareSources(
    inventory: List<PlaybackSourceOption>?, selected: List<PlaybackSourceOption>, excluded: Set<String>,
    failed: Boolean, busy: Boolean, compared: Boolean, retry: () -> Unit,
    update: (Set<String>) -> Unit, compare: () -> Unit,
) {
    if (inventory == null) {
        SettingsSection {
            SettingsLine(if (failed) "未能读取来源，重试" else "正在读取来源…", enabled = failed, accent = failed, action = retry)
        }
        return
    }
    if (inventory.isEmpty()) return
    val groups = inventory.groupBy { selectionSourceId(it.selection) }
    SettingsSection("比对范围", footer = "手动比对只查询所选来源的未查档位，每个平台找到已验证音质后即停止。") {
        groups.entries.forEachIndexed { index, (id, options) ->
            if (index > 0) SettingsDivider(withIcon = true)
            val option = options.first()
            val platforms = options.mapNotNull(::selectionPlatform).distinct()
            val description = when (val source = option.selection) {
                is PlaybackSelection.Platform -> if (source.provider.foreignAudio()) "独立取流插件" else "平台插件"
                is PlaybackSelection.Script -> "LX · " + platforms.joinToString("、") { it.label }
            }
            SettingsToggle(option.title, id !in excluded, { update(excluded.checked(id, !it)) },
                subtitle = description, mark = PlatformMarks[platforms.singleOrNull()], enabled = !busy)
        }
        SettingsDivider()
        SettingsLine(if (compared) "重新比对" else "手动比对", value = "${groups.keys.count { it !in excluded }} 个来源",
            enabled = selected.isNotEmpty() && !busy, accent = true, action = compare)
    }
}
