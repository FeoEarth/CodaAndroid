// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PluginIndexes(intake: PluginIntake, enabled: Boolean, remove: (PluginIndex) -> Unit) {
    SettingsSection("插件源", footer = "通过上方导入入口添加插件源。手动刷新或包校验失败时获取新列表。移除订阅不会卸载插件。") {
        if (intake.indexes.isEmpty()) SettingsLine("尚未添加插件源")
        intake.indexes.forEachIndexed { i, index ->
            if (i > 0) SettingsDivider()
            val date = remember(index.fetchedAt) {
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(index.fetchedAt))
            }
            val menu = rememberCodaMenuState()
            androidx.compose.foundation.layout.Box {
                SettingsLine(index.name, "${index.entries.size} 项", kind = SettingsRowKind.Menu, enabled = enabled,
                    subtitle = "${index.url}\n$date") { menu.open() }
                CodaMenu(menu, index.name) {
                    CodaMenuItem("选择插件", icon = SettingsIcons.Box) { menu.dismiss(); intake.browse(index) }
                    if (index.url.startsWith("https://", true)) {
                        CodaMenuItem("刷新订阅", icon = SettingsIcons.Refresh) { menu.dismiss(); intake.refresh(index) }
                    }
                    CodaMenuDivider()
                    CodaMenuItem("移除插件源", destructive = true) { menu.dismiss(); remove(index) }
                }
            }
        }
    }
}

// Never merge identical IDs silently, even if names and versions match.
internal fun pluginIndexConflicts(
    indexes: List<PluginIndex>, reviewed: PluginIndex?,
): Set<String> {
    val origins = mutableMapOf<String, String>()
    val conflicts = mutableSetOf<String>()
    (indexes.filterNot { it.url == reviewed?.url } + listOfNotNull(reviewed)).forEach { index ->
        index.entries.forEach { entry ->
            if (origins.put(entry.id, index.url)?.let { it != index.url } == true) conflicts += entry.id
        }
    }
    return conflicts
}

@Composable
internal fun PluginCatalog(review: IndexReview, modifier: Modifier, inset: Dp, bottom: Dp) {
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val old = remember(installed) { installed.associateBy { it.id } }
    val entries = review.entries
    val automatic = remember(review, installed) {
        val duplicates = entries.groupingBy { it.id }.eachCount()
        entries.filter { entry ->
            val existing = old[entry.id]
            entry.compatible && duplicates[entry.id] == 1 && (existing == null && entry.id !in review.conflicts ||
                existing != null && (existing.indexUrl == entry.indexUrl && entry.indexUrl != null ||
                entry.indexUrl == null && existing.manifest.updateURL != null) &&
                isNewerPluginVersion(entry.version, existing.manifest.version))
        }.associateBy { it.id }
    }
    var selected by review.selection
    val index = review.index
    SettingsList(modifier, inset, bottom) {
        item {
            SettingsSection(index?.name ?: "可选版本", footer = "全选仅包含来源明确的新插件或关联更新。不同来源和旧版本须单独选择。") {
                if (index != null) SettingsLine("插件源", subtitle = index.url)
                SettingsLine(if (selected.isEmpty()) "全选" else "取消全选", value = "已选 ${selected.size}",
                    enabled = selected.isNotEmpty() || automatic.isNotEmpty(), accent = true) {
                    selected = if (selected.isEmpty()) automatic else emptyMap()
                }
                SettingsDivider()
                SettingsLine("读取并审核", enabled = selected.isNotEmpty(), accent = true,
                    subtitle = if (review.subscribe) "同时保存插件源，仅下载所选项目" else "下一步可批量授权或逐个审核") {
                    review.readSelected()
                }
                if (review.subscribe) {
                    SettingsDivider()
                    SettingsLine("仅保存插件源", accent = true) { review.result.complete(CatalogChoice.SaveOnly) }
                }
            }
        }
        if (entries.isEmpty()) item { PluginNote("此插件源暂时没有插件") }
        items(entries) { entry ->
            val current = old[entry.id]
            val changesSource = current != null && current.indexUrl != entry.indexUrl
            val summary = buildList {
                add(listOfNotNull(entry.id, entry.author).joinToString(" · "))
                if (current != null) add("已安装 ${current.manifest.version} → ${entry.version}")
                if (!entry.compatible) add("需要插件宿主 ${entry.host}，当前 $CODA_PLUGIN_HOST_VERSION")
                if (changesSource) add("将更换安装来源")
                if (entry.id in review.conflicts) add("多个插件源包含此 ID，请核对发布者")
                if (index == null) add(entry.indexUrl ?: "插件清单更新地址")
                entry.description?.let { add(it.take(240)) }
            }
            SettingsSection {
                SettingsToggle("${entry.name}  ${entry.version}", selected[entry.id] == entry, { checked ->
                    selected = if (checked) selected + (entry.id to entry) else selected - entry.id
                }, enabled = entry.compatible, subtitle = summary.joinToString("\n"))
                var expanded by remember(entry) { mutableStateOf(false) }
                SettingsDivider()
                SettingsLine("包地址与校验", value = if (expanded) "收起" else "查看",
                    subtitle = if (expanded) entry.url + "\n" + (entry.sha256 ?: "未提供包校验值") else null) {
                    expanded = !expanded
                }
            }
        }
        if (entries.size > 2) item {
            SettingsSection {
                SettingsLine("读取并审核 ${selected.size} 项", enabled = selected.isNotEmpty(), accent = true) {
                    review.readSelected()
                }
            }
        }
    }
}
