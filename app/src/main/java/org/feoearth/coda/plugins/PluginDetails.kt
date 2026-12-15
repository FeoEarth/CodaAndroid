// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PluginForm(modifier: Modifier, inset: Dp, bottom: Dp, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(start = inset, end = inset, top = 12.dp, bottom = bottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp), content = content)
}

@Composable
internal fun PluginDestination(
    page: SettingsPage, workspace: PluginWorkspace, model: CodaModel, modifier: Modifier,
    inset: Dp, bottom: Dp, navigate: (SettingsPage) -> Unit,
) {
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val record = installed.firstOrNull { it.id == workspace.id }
    val intake = workspace.intake
    PluginForm(modifier, inset, bottom) {
        if (record == null || !intake.ready) {
            SettingsSection { SettingsLine(if (!intake.ready) "正在读取插件…" else "插件已移除") }
            return@PluginForm
        }
        val m = record.manifest
        when (page) {
            SettingsPage.PluginInformation -> {
                SettingsSection { SettingsLine(m.name, m.version, subtitle = m.description) }
                PluginSources(m, record.modes, record)
                PluginDisclosure(stringResource(R.string.install_package_details)) {
                    PluginIdentity(m, record.digest, record.signedBy, record.origin, record.indexUrl)
                }
            }
            // An origin approved during a request changes the saved grants without a new plugin revision.
            SettingsPage.PluginPermissions, SettingsPage.PluginEnable -> key(record.installation, record.digest, record.revision, record.grants) {
                PluginPermissionPage(record, intake, page == SettingsPage.PluginEnable, installed) { navigate(page.backPage) }
            }
            SettingsPage.PluginDiagnostics -> PluginDiagnosticsPage(record, workspace)
            SettingsPage.PluginService -> PluginServicePage(record, model.musicAccounts, workspace)
            else -> PluginOverview(record, model, workspace, navigate)
        }
    }
}

private val grantSaver = listSaver<PluginGrants, Any>(
    save = { listOf(ArrayList(it.permissions), ArrayList(it.hosts), it.addresses.encodeAddresses().toString(),
        ArrayList(it.deniedFeatures), it.loginPage, it.dynamicMedia) },
    restore = { row ->
        fun set(index: Int) = (row[index] as List<*>).filterIsInstance<String>().toSet()
        PluginGrants(set(0), set(1), org.json.JSONArray(row[2] as String).readAddresses(), set(3), row[4] as Boolean, row.getOrNull(5) == true)
    },
)

@Composable
private fun PluginPermissionPage(
    record: PluginRecord, intake: PluginIntake, enable: Boolean, installed: List<PluginRecord>, back: () -> Unit,
) {
    val m = record.manifest
    var grants by rememberSaveable(stateSaver = grantSaver) { mutableStateOf(record.grants) }
    val owners = remember(record, installed, enable) {
        if (enable) m.sourceModes(record.modes, true).activeOwners(installed) else emptyMap()
    }
    val takeover = owners.filterValues { it.plugin != record.id }
    var confirmed by remember(takeover) { mutableStateOf(false) }
    val features by produceState(emptySet<String>(), record.registration) {
        value = withContext(Dispatchers.Default) { PluginHub.activeFeatures(record) }
    }
    SettingsSection {
        SettingsLine(m.name, m.version, subtitle = if (enable) "检查访问范围和将接管的来源" else null)
        SettingsDivider()
        if (takeover.isNotEmpty()) {
            SettingsToggle("允许接管来源", confirmed, { confirmed = it },
                subtitle = takeover.entries.joinToString("、") { "${it.key} 当前由 ${it.value.plugin} 提供" } + "。不会转移账号或凭据。")
            SettingsDivider()
        }
        SettingsLine(if (enable) "确认启用" else if (grants == record.grants) "已保存" else "保存更改",
            enabled = (takeover.isEmpty() || confirmed) && (enable || grants != record.grants) && intake.progress == null,
            accent = true) {
            val approved = grants
            intake.change("保存授权", after = { if (enable) back() }) {
                if (enable) PluginHub.enableReviewed(record, approved, owners)
                else PluginHub.grant(record, approved)
            }
        }
    }
    if (enable) {
        PluginSources(m, record.modes, record)
        if (grants.permissions.isEmpty() && m.permissions.isNotEmpty()) {
            SettingsSection {
                SettingsLine(stringResource(R.string.install_recommend), accent = true,
                    subtitle = stringResource(R.string.install_recommend_note)) {
                    grants = m.recommendedGrants(grants)
                }
            }
        }
    }
    val pending by remember(record.grants) { NetworkRequests.pending(record.grants) }.collectAsStateWithLifecycle()
    PluginPermissionEditor(m, features, grants, pending.toList()) { grants = it }
}

private fun sourceOwner(id: String): String {
    val owner = PluginHub.owner(id)
    return when {
        owner != null -> "插件 $owner"
        else -> "无"
    }
}

@Composable
internal fun PluginSources(
    manifest: PluginManifest, modes: Map<String, SourceMode>? = null, record: PluginRecord? = null,
) {
    val allDisabled = !modes.isNullOrEmpty() && modes.values.all { it == SourceMode.Disabled }
    SettingsSection("平台与音源", footer = if (allDisabled) "重新启用时将启用以下全部来源。"
        else null) {
        manifest.sources.forEach { source ->
            SettingsLine("${source.name} · ${source.id}", value = modes?.get(source.id)?.label(),
                mark = record?.let { PlatformMarks.forSource(it, source) },
                subtitle = "当前实现 · ${sourceOwner(source.id)}\n${pluginCapabilities(source.requires)}")
            source.enableNotice?.let { SettingsLine("启用提醒", subtitle = it) }
        }
    }
}


private fun SourceMode.label() = when (this) {
    SourceMode.Enabled -> "启用"
    SourceMode.MatchOnly -> "仅匹配"
    SourceMode.Disabled -> "停用"
}

@Composable
private fun PluginOverview(
    record: PluginRecord, model: CodaModel, workspace: PluginWorkspace, navigate: (SettingsPage) -> Unit,
) {
    val m = record.manifest
    val id = record.id
    val intake = workspace.intake
    val status by PluginHub.status.collectAsStateWithLifecycle()
    val updates = remember(record, intake.updateRevision) { intake.available(record) }
    SettingsSection {
        SettingsToggle(m.name, record.enabled, { activate ->
            if (activate) navigate(SettingsPage.PluginEnable)
            else intake.change("停用插件") { PluginHub.enabled(id, false) }
        }, enabled = record.approved || record.syncedApproval != null, subtitle = "${m.version} · " + when {
            record.syncedApproval != null -> "来自其他设备，请在本机审核后启用"
            !record.approved -> "请重新导入可信版本"
            !record.enabled -> "已停用"
            else -> status[id] ?: "已启用"
        })
        SettingsDivider()
        val pending by remember(record.installation, record.revision, record.grants) {
            NetworkRequests.pending(record.grants)
        }.collectAsStateWithLifecycle()
        SettingsLine(stringResource(if ("net" in m.permissions) R.string.network_permissions else R.string.network_permission_review),
            when {
                pending.isNotEmpty() -> stringResource(R.string.network_pending, pending.size)
                "net" !in m.permissions -> null
                "net" in record.grants.permissions -> stringResource(R.string.network_granted)
                else -> stringResource(R.string.network_unset)
            },
            kind = SettingsRowKind.Page) { workspace.open(record.id, SettingsPage.PluginPermissions) }
        if (m.services.isNotEmpty()) {
            SettingsDivider()
            val granted = record.services.values.count { it.anonymous || it.accounts.isNotEmpty() }
            val blocked = record.services.values.map { binding ->
                key(binding.challenges) {
                    val challenges by binding.challenges.state.collectAsStateWithLifecycle()
                    challenges.keys.any { if (it == null) binding.anonymous else it in binding.accounts }
                }
            }.any { it }
            SettingsLine(stringResource(R.string.signing_title), when {
                blocked -> stringResource(R.string.signing_check_token)
                granted > 0 -> stringResource(R.string.signing_granted, granted)
                else -> stringResource(R.string.signing_pending)
            },
                kind = SettingsRowKind.Page) {
                navigate(SettingsPage.PluginService)
            }
        }
    }
    SettingsSection("平台与音源") {
        m.sources.forEachIndexed { i, source ->
            if (i > 0) SettingsDivider(withIcon = true)
            val mark = PlatformMarks.forSource(record, source)
            val mode = record.modes[source.id] ?: SourceMode.Disabled
            val other = PluginHub.owner(source.id)?.takeIf { it != id }
            var takeover by remember { mutableStateOf<SourceMode?>(null) }
            fun switch(selected: SourceMode) = intake.change("切换来源") { PluginHub.mode(id, source.id, selected) }
            if (record.enabled) {
                SettingsChoice(source.name, mode, SourceMode.entries, { it.label() }, mark = mark,
                    subtitle = other?.let { "当前由 $it 提供" } ?: source.enableNotice) { selected ->
                    if (mode != selected) {
                        if (other != null) takeover = selected else switch(selected)
                    }
                }
            } else SettingsLine(source.name, mark = mark, subtitle = "启用后可选择仅匹配模式")
            takeover?.let { selected ->
                LiquidGlassAlertDialog(onDismissRequest = { takeover = null }, title = "接管${source.name}？",
                    message = "当前由 $other 提供。接管不会转移账号或凭据。", actions = listOf(
                        LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { takeover = null },
                        LiquidDialogAction("接管") { takeover = null; switch(selected) },
                    ))
            }
        }
    }
    PluginLinkedAccounts(record, model)
    SettingsSection("维护") {
        SettingsLine(if (updates.isEmpty()) "检查更新" else "可更新", icon = SettingsIcons.Refresh,
            value = updates.firstOrNull()?.version, accent = true) {
            if (updates.isEmpty()) intake.updates(record) else intake.updateSelected(updates)
        }
        SettingsDivider(withIcon = true)
        SettingsLine("插件信息", icon = SettingsIcons.Box, kind = SettingsRowKind.Page) { navigate(SettingsPage.PluginInformation) }
        SettingsDivider(withIcon = true)
        SettingsLine("运行诊断", icon = SettingsIcons.Diagnostics, kind = SettingsRowKind.Page) { navigate(SettingsPage.PluginDiagnostics) }
    }
    var destructive by remember { mutableStateOf<String?>(null) }
    SettingsSection {
        SettingsLine("重置插件") { destructive = "重置" }
        SettingsDivider()
        SettingsLine("卸载插件") { destructive = "卸载" }
    }
    destructive?.let { action ->
        val uninstall = action == "卸载"
        LiquidGlassAlertDialog(onDismissRequest = { destructive = null }, title = "$action「${m.name}」？",
            message = "清除这个插件的登录、配置和授权。保留本地音乐、收藏、历史和下载。此操作无法撤销。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { destructive = null },
                LiquidDialogAction(action, LiquidDialogActionRole.Destructive) {
                    destructive = null
                    intake.change("${action}插件", after = { if (uninstall) navigate(SettingsPage.Plugins) }) {
                        if (uninstall) PluginHub.uninstall(id) else PluginHub.reset(id)
                    }
                },
            ))
    }
}
