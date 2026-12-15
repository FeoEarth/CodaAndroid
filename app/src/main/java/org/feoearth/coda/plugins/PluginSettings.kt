// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun PluginSettings(workspace: PluginWorkspace, openIndexes: () -> Unit) {
    val intake = workspace.intake
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val status by PluginHub.status.collectAsStateWithLifecycle()
    val available = intake.ready && intake.progress == null
    val updates = remember(installed, intake.updateRevision, intake.ready) {
        if (intake.ready) installed.flatMap(intake::available) else emptyList()
    }
    if (updates.isNotEmpty()) {
        SettingsSection("可更新") {
            updates.groupBy { it.id }.forEach { (id, versions) ->
                val current = installed.first { it.id == id }
                SettingsLine(current.manifest.name, "${current.manifest.version} → ${versions.joinToString(" / ") { it.version }}",
                    icon = SettingsIcons.Refresh, enabled = available, kind = SettingsRowKind.Page) { intake.updateSelected(versions) }
                SettingsDivider(withIcon = true)
            }
            SettingsLine("选择更新", value = "${updates.distinctBy { it.id }.size} 项", accent = true,
                enabled = available) { intake.updateSelected(updates) }
        }
        Spacer(Modifier.height(24.dp))
    }
    SettingsSection("已安装", footer = "添加平台插件后即可使用在线功能。停用或卸载不会移除本地音乐、历史、收藏和下载。") {
        if (installed.isEmpty()) SettingsLine("尚未安装插件")
        installed.forEachIndexed { i, record ->
            val m = record.manifest
            if (i > 0) SettingsDivider(withIcon = true)
            val restore = record.enabled && record.logins.any { record.owns(it.source) && record.active(it.source) == null }
            val state = when {
                !record.approved -> "等待确认"
                !record.enabled -> "已停用"
                else -> status[m.id] ?: "已启用"
            }
            // A package can contain unrelated platforms. Only a single source represents the whole package.
            val mark = m.sources.singleOrNull()?.let { PlatformMarks.forSource(record, it) }
            SettingsLine(m.name, value = m.version, icon = if (mark == null) SettingsIcons.Box else null,
                mark = mark, enabled = available,
                subtitle = when {
                    restore -> "$state · 可重新选择账号"
                    updates.any { it.id == m.id } -> "$state · 可更新"
                    else -> state
                }, kind = SettingsRowKind.Page) { workspace.open(m.id) }
        }
    }
    Spacer(Modifier.height(24.dp))
    if (installed.isNotEmpty()) {
        SettingsSection {
            SettingsLine("检查更新", icon = SettingsIcons.Refresh, enabled = available, accent = true) { intake.updates() }
        }
        Spacer(Modifier.height(24.dp))
    }
    SourceImportPanel(intake, "安装插件", available, openIndexes)
}

@Composable
internal fun PluginIndexSettings(intake: PluginIntake) {
    var removing by remember { mutableStateOf<PluginIndex?>(null) }
    val available = intake.ready && intake.progress == null
    SourceImportPanel(intake, "添加插件源", available)
    Spacer(Modifier.height(24.dp))
    PluginIndexes(intake, available) { removing = it }
    val index = removing
    if (index != null) LiquidGlassAlertDialog(
        onDismissRequest = { removing = null }, title = "移除「${index.name}」？", scrollContent = true,
        message = "仅删除此插件源及其缓存列表。已安装的插件和账号数据将保留。",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { removing = null },
            LiquidDialogAction("移除", LiquidDialogActionRole.Destructive) { removing = null; intake.remove(index) },
        ),
    )
}
