// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PausedExtensionSettings(page: SettingsPage, sources: LxSource) {
    SettingsSection {
        SettingsLine(PAUSED_SETTING, subtitle = "可修改已安装项目的偏好和权限。退出完整安全模式再启用新插件、登录或更新。")
    }
    if (page == SettingsPage.Plugins || page == SettingsPage.NetworkPermissions) PausedPlugins(page)
    if (page == SettingsPage.Sources || page == SettingsPage.NetworkPermissions) PausedSources(sources)
}

@Composable
private fun PausedPlugins(page: SettingsPage) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var records by remember { mutableStateOf<List<PluginRecord>?>(null) }
    var editing by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    fun submit(command: () -> List<PluginRecord>) {
        if (saving) return
        saving = true
        failure = null
        scope.launch {
            try {
                records = withContext(Dispatchers.IO) { command() }
                editing = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failure = "无法读取或保存插件设置，请重新检查已安装的插件。"
            } finally {
                saving = false
            }
        }
    }

    LaunchedEffect(app) { submit { PausedPluginSettings.read(app) } }
    val installed = records.orEmpty()
    val plugins = if (page == SettingsPage.Plugins) installed else installed.filter { "net" in it.manifest.permissions }
    SettingsSection(stringResource(R.string.network_plugins), footer = failure) {
        if (failure != null) SettingsLine("重新读取", enabled = !saving) { submit { PausedPluginSettings.read(app) } }
        else if (records == null) SettingsLine("正在读取本机设置…")
        else if (plugins.isEmpty()) SettingsLine(stringResource(R.string.network_no_plugins))
        plugins.forEachIndexed { index, record ->
            if (index > 0) SettingsDivider()
            if (page == SettingsPage.Plugins) {
                val available = remember(record, installed) { record.enabled || record.canResumeOffline(installed) }
                SettingsToggle(record.manifest.name, record.enabled, { enabled ->
                    submit { PausedPluginSettings.save(app, record, record.grants, enabled) }
                }, enabled = !saving && available && editing == null,
                    subtitle = if (!available) "需要退出完整安全模式后审核启用" else null)
            }
            SettingsLine(if (page == SettingsPage.Plugins) stringResource(R.string.network_permission_review) else record.manifest.name,
                if (editing == record.id) "收起" else "管理", enabled = !saving && (editing == null || editing == record.id)) {
                editing = record.id.takeUnless { it == editing }
            }
        }
    }
    plugins.singleOrNull { it.id == editing }?.let { record ->
        key(record.installation, record.revision) {
            var draft by remember { mutableStateOf(record.grants) }
            val features = remember(record) { PluginHub.activeFeatures(record) }
            PluginPermissionEditor(record.manifest, features, draft) { if (!saving) draft = it }
            SettingsSection {
                SettingsLine(stringResource(R.string.network_save), accent = true, enabled = !saving && draft != record.grants) {
                    val reviewed = draft
                    submit { PausedPluginSettings.save(app, record, reviewed, record.enabled) }
                }
            }
        }
    }
}

@Composable
private fun PausedSources(sources: LxSource) {
    val items by sources.sources.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun save(action: () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "未能保存音源设置"
            } finally {
                busy = false
            }
        }
    }
    SettingsSection(stringResource(R.string.network_custom), footer = error) {
        if (items.isEmpty()) SettingsLine(stringResource(R.string.network_no_sources))
        items.forEachIndexed { index, source ->
            if (index > 0) SettingsDivider()
            SettingsToggle(source.name, source.enabled, { save { sources.setEnabled(source.id, it) } }, enabled = !busy)
            SettingsLine(stringResource(R.string.network_permissions), kind = SettingsRowKind.Page,
                enabled = !busy) { selected = source.id }
        }
    }
    items.firstOrNull { it.id == selected }?.let { SourceNetworkDialog(it, sources, { selected = null }, ::save, busy) }
}
