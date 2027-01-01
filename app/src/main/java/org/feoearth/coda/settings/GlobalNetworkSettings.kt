// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GlobalNetworkSettings(navigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var advanced by remember { mutableStateOf(false) }
    fun change(edit: (NetworkOptions) -> NetworkOptions) {
        scope.launch(Dispatchers.IO) { NetworkSettings.change(edit) }
    }
    SettingsSection {
        SettingsChoice(stringResource(R.string.simple_network_mode), options.http,
            listOf(HttpPolicy.Granted, HttpPolicy.Strict), { context.getString(it.modeLabel) },
            subtitle = stringResource(options.http.modeNote)) { policy -> change { it.copy(http = policy) } }
        SettingsDivider()
        SettingsLine(stringResource(R.string.network_permissions), kind = SettingsRowKind.Page,
            subtitle = if (RuntimeSafety.mode.extensions) stringResource(R.string.simple_network_permissions_note) else PAUSED_SETTING) {
            navigate(SettingsPage.NetworkPermissions)
        }
        SettingsDivider()
        SettingsLine(stringResource(R.string.network_diagnostics), kind = SettingsRowKind.Page,
            subtitle = stringResource(R.string.network_diagnostics_note)) {
            navigate(SettingsPage.NetworkStatus)
        }
        SettingsDivider()
        AdvancedNetworkLine(advanced) { advanced = !advanced }
    }
    if (advanced) AdvancedNetworkSettings(options, ::change) { navigate(SettingsPage.NetworkPermissions) }
}

@Composable
internal fun AdvancedNetworkLine(expanded: Boolean, onClick: () -> Unit) {
    SettingsLine(stringResource(R.string.simple_network_advanced),
        stringResource(if (expanded) R.string.network_collapse else R.string.simple_network_expand),
        accent = true, action = onClick)
}

@Composable
private fun AdvancedNetworkSettings(
    options: NetworkOptions,
    change: ((NetworkOptions) -> NetworkOptions) -> Unit,
    manage: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reset by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val strict = options.http == HttpPolicy.Strict
    Spacer(Modifier.height(22.dp))
    SettingsSection(stringResource(R.string.network_security)) {
        SettingsToggle(stringResource(R.string.network_http_compatible), options.http == HttpPolicy.Compatible,
            { checked -> change { it.copy(http = if (checked) HttpPolicy.Compatible else HttpPolicy.Granted) } },
            enabled = !strict, subtitle = stringResource(R.string.network_compatible_note))
        SettingsDivider()
        SettingsToggle(stringResource(R.string.network_audio), options.audio && !strict,
            { checked -> change { it.copy(audio = checked) } }, enabled = !strict,
            subtitle = stringResource(R.string.network_audio_note))
        SettingsDivider()
        SettingsToggle(stringResource(R.string.network_local), options.local,
            { checked -> change { it.copy(local = checked) } }, subtitle = stringResource(R.string.network_local_note))
        SettingsDivider()
        SettingsLine(stringResource(R.string.network_addresses),
            kind = SettingsRowKind.Page, subtitle = stringResource(R.string.simple_network_address_note), action = manage)
    }
    Spacer(Modifier.height(22.dp))
    SettingsSection(stringResource(R.string.network_connection), footer = stringResource(R.string.network_connection_note)) {
        val modes = listOf(false, true)
        SettingsChoice(stringResource(R.string.network_proxy), options.direct, modes,
            { context.getString(if (it) R.string.network_direct else R.string.network_system) }) { direct ->
            change { it.copy(direct = direct) }
        }
        SettingsDivider()
        SettingsChoice(stringResource(R.string.network_dns), options.systemDns, modes,
            { context.getString(if (it) R.string.network_system_dns else R.string.network_auto) }) { system ->
            change { it.copy(systemDns = system) }
        }
        SettingsDivider()
        SettingsChoice(stringResource(R.string.network_fake_ip), options.fakeIp, modes.reversed(),
            { context.getString(if (it) R.string.network_auto else R.string.network_off) }) { enabled ->
            change { it.copy(fakeIp = enabled) }
        }
    }
    if (options.fakeIp && !options.direct) SourceNetworkSettings { message = it }
    Spacer(Modifier.height(22.dp))
    SettingsSection(footer = message) {
        SettingsLine(stringResource(R.string.network_reset_settings), accent = true) { reset = true }
    }
    if (reset) LiquidGlassAlertDialog(onDismissRequest = { reset = false }, title = stringResource(R.string.network_reset_title),
        message = stringResource(R.string.network_reset_note),
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.network_cancel), LiquidDialogActionRole.Cancel) { reset = false },
            LiquidDialogAction(stringResource(R.string.network_reset)) {
                reset = false
                scope.launch(Dispatchers.IO) { NetworkSettings.update(NetworkOptions(), reset = true) }
            },
        ))
}

@Composable
internal fun NetworkPermissions(sources: LxSource, workspace: PluginWorkspace) {
    val installed by PluginHub.installed.collectAsStateWithLifecycle()
    val items by sources.sources.collectAsStateWithLifecycle()
    val grants by sources.access.grants.collectAsStateWithLifecycle()
    var selected by remember { mutableStateOf<String?>(null) }
    val pending by sources.access.pending.collectAsStateWithLifecycle()
    val blocked by sources.access.blocked.collectAsStateWithLifecycle()
    val saveLabel = stringResource(R.string.network_save)
    val intake = workspace.intake
    SettingsSection(stringResource(R.string.network_plugins)) {
        val plugins = installed.filter { "net" in it.manifest.permissions }
        if (plugins.isEmpty()) SettingsLine(stringResource(R.string.network_no_plugins))
        plugins.forEachIndexed { i, item ->
            if (i > 0) SettingsDivider()
            val grant = item.grants
            val requests by remember(item.installation, item.revision, grant) {
                NetworkRequests.pending(grant)
            }.collectAsStateWithLifecycle()
            SettingsLine(item.manifest.name, if ("net" in grant.permissions) stringResource(R.string.network_granted) else stringResource(R.string.network_unset),
                subtitle = stringResource(R.string.network_summary, grant.hosts.size, grant.addresses.size,
                    grant.addresses.values.count { it.localIp != null }, requests.size)) {
                workspace.open(item.id, SettingsPage.PluginPermissions)
            }
        }
    }
    Spacer(Modifier.height(22.dp))
    SettingsSection(stringResource(R.string.network_custom), footer = intake.report) {
        if (items.isEmpty()) SettingsLine(stringResource(R.string.network_no_sources))
        items.forEachIndexed { index, item ->
            if (index > 0) SettingsDivider()
            val count = (pending[item.id].orEmpty() + blocked[item.id].orEmpty()).distinct().size
            SettingsLine(item.name, networkPermissionLabel(grants[item.id] ?: SourceNetworkGrant()),
                subtitle = stringResource(R.string.network_pending, count)) { selected = item.id }
        }
    }
    items.firstOrNull { it.id == selected }?.let { source ->
        SourceNetworkDialog(source, sources, { selected = null }, { action ->
            intake.change(saveLabel) { action() }
        }, intake.progress != null)
    }
}

@Composable
internal fun NetworkDiagnostics() {
    val link by AndroidSourceNetworks.routes.status.collectAsStateWithLifecycle()
    val options by NetworkSettings.options.collectAsStateWithLifecycle()
    val logging by CodaLogger.config.collectAsStateWithLifecycle()
    val errors by NetworkEvents.errors.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resolver = context.contentResolver
    var report by remember { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) scope.launch {
            val lines = errors.joinToString("\n") { it.summary(context) }
            report = withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(resolver.openOutputStream(uri)).bufferedWriter().use { it.write(lines) }
                    context.getString(R.string.diag_link_saved)
                }.getOrDefault(context.getString(R.string.diag_link_failed))
            }
        }
    }
    val caps = rememberTvSettingsCapabilities()
    val notify = rememberCodaToast()
    val info by produceState<NetworkDescription?>(null, link) {
        value = withContext(Dispatchers.IO) { AndroidSourceNetworks.describe(context) }
    }
    SettingsSection(context.getString(R.string.diag_link_connection), footer = context.getString(R.string.diag_link_passive)) {
        androidx.compose.foundation.layout.Column(Modifier.tvReadableBlock()) {
            SettingsLine(context.getString(R.string.diag_link_network), info?.name ?: context.getString(R.string.diag_link_offline))
            SettingsDivider()
            SettingsLine(context.getString(R.string.diag_link_proxy_mode), if (options.direct) context.getString(R.string.diag_link_direct) else info?.proxy ?: context.getString(R.string.diag_link_none))
            SettingsDivider()
            SettingsLine("DNS", if (options.systemDns) context.getString(R.string.diag_link_system) else context.getString(R.string.diag_link_auto), subtitle = info?.dns)
            SettingsDivider()
            SettingsLine("VPN", stringResource(when (link.link?.vpn) {
                true -> R.string.diag_link_connected
                false -> R.string.diag_link_inactive
                null -> R.string.diag_link_unknown
            }), subtitle = if (link.link?.vpn == true) stringResource(R.string.network_vpn_note) else null)
            SettingsDivider()
            SettingsLine(context.getString(R.string.diag_link_synthetic), if (options.fakeIp) context.getString(R.string.diag_link_auto) else context.getString(R.string.diag_link_off))
        }
    }
    Spacer(Modifier.height(22.dp))
    SettingsSection(context.getString(R.string.diag_link_errors), footer = report ?: context.getString(
        if (logging.mode == LogMode.OFF) R.string.diag_link_disabled else R.string.diag_link_notice)) {
        if (!caps.tvActive || caps.canCreateDocument) {
            SettingsLine(context.getString(R.string.diag_link_export), accent = true, enabled = errors.isNotEmpty()) {
                runWithRecoverableUiFailure(
                    if (caps.tvActive) "电视无文件选择器，请在「日志与诊断」通过局域网导出完整诊断包" else context.getString(R.string.diag_link_failed),
                    { export.launch("Coda-network.txt") },
                    notify,
                )
            }
        } else {
            SettingsLine("局域网导出网络诊断", subtitle = "请在「日志与诊断」中导出 ZIP 诊断包，内含网络诊断摘要")
        }
        if (errors.isEmpty()) SettingsLine(context.getString(R.string.diag_link_empty))
        errors.forEach { row ->
            SettingsDivider()
            SettingsLine(context.getString(row.issue.label), row.status?.let { "HTTP $it" },
                subtitle = row.details(context))
        }
    }
}
