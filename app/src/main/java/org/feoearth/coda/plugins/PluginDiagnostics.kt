// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun PluginDiagnosticsPage(record: PluginRecord, workspace: PluginWorkspace) {
    SettingsSection("运行状态") {
        if (record.enabled) PluginRuntimeStatus(record) else SettingsLine("已停用")
        PluginDiagnostics(record)
    }
    SettingsSection {
        SettingsLine("查看插件日志", kind = SettingsRowKind.Page, subtitle = "按插件筛选，可追踪并导出完整链路") {
            workspace.open(record.id, SettingsPage.PluginLogs)
        }
        SettingsDivider()
        SettingsLine("权限管理", kind = SettingsRowKind.Page) { workspace.open(record.id, SettingsPage.PluginPermissions) }
        if (record.manifest.services.isNotEmpty()) SettingsLine("服务配置", kind = SettingsRowKind.Page) {
            workspace.open(record.id, SettingsPage.PluginService)
        }
        if (record.enabled) SettingsLine("重新启动插件", accent = true) {
            workspace.intake.change("重新启动") { PluginHub.retry(record.id) }
        }
        SettingsLine("清理运行缓存", subtitle = "停止脚本，保留账号和设置") {
            workspace.intake.change("清理缓存") { PluginHub.clearCache(record.id) }
        }
    }
}

@Composable
private fun PluginRuntimeStatus(record: PluginRecord) {
    val state by remember(record.installation, record.revision) { PluginHub.health(record) }.collectAsStateWithLifecycle()
    val registrations = remember(record.registration) { JSONObject(record.registration) }
    record.manifest.sources.filter { record.owns(it.id) }.forEach { source ->
        val registered = registrations.optJSONObject(source.id)
        val service = when {
            "net" in record.manifest.permissions && "net" !in record.grants.permissions -> "网络未授权"
            registered == null -> "等待注册"
            registered.optBoolean("_availabilityUnknown") -> "状态检查未完成，可重试"
            registered.optBoolean("_unavailable") -> "插件报告未配置"
            registered.optJSONObject("")?.optBoolean("getAvailability") == true -> "插件报告已配置"
            else -> "未提供状态检查"
        }
        val account = when {
            record.active(source.id) != null -> state.accounts[source.id] ?: "已关联，待验证"
            "auth@1" in source.requires -> "访客，未关联账号"
            else -> "无需关联账号"
        }
        SettingsLine("${source.name} · 服务状态", subtitle = "$service\n账号 · $account")
    }
    val lastReply = state.events.lastOrNull { it.status != null && it.stage != "系统代理" }
    if (lastReply != null) SettingsLine("最近收到平台响应", subtitle = "${lastReply.host} · HTTP ${lastReply.status} · ${lastReply.elapsedMs}ms")
    val recent = state.problems.entries.lastOrNull()
    SettingsLine("最近业务错误", subtitle = recent?.let { "${it.key}\n${it.value}" } ?: "暂无未恢复的调用错误")
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsLine("网络记录", icon = SettingsIcons.Diagnostics, value = if (expanded) "收起" else "展开",
        subtitle = "仅保留本次授权下最近 32 条请求。脚本可自行处理部分错误。") { expanded = !expanded }
    if (expanded) {
        if (state.events.isEmpty()) SettingsLine("暂无请求记录")
        state.events.asReversed().forEach { event ->
            SettingsLine(event.operation, subtitle = event.summary())
        }
    }
}

@Composable
private fun PluginDiagnostics(record: PluginRecord) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    SettingsLine("查看注册能力", icon = SettingsIcons.Diagnostics, value = if (expanded) "收起" else "展开") {
        expanded = !expanded
    }
    if (!expanded) return
    // Only render declared capability identifiers and method counts. Never echo
    // arbitrary plugin metadata, parameters, thrown JS messages or responses.
    val rows by produceState<List<String>?>(null, record.registration) {
        value = withContext(Dispatchers.Default) {
            val registry = JSONObject(record.registration)
            record.manifest.sources.map { source ->
                val registered = registry.optJSONObject(source.id)
                val detail = source.requires.mapNotNull { capability ->
                    val fields = registered?.optJSONObject(capability) ?: return@mapNotNull null
                    val count = fields.keys().asSequence().count { fields.opt(it.toString()) == true }
                    "$capability · $count"
                }
                if (detail.isEmpty()) "尚无注册记录" else detail.joinToString("\n")
            }
        }
    }
    rows?.forEachIndexed { i, line ->
        SettingsLine("${record.manifest.sources[i].id} · 最近注册的方法数", subtitle = line)
    }
}
