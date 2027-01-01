// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.util.Date

internal data class HandoffFeedback(val message: String, val failed: Boolean = false)

internal fun syncDate(millis: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

@Composable
internal fun HandoffSettingsContent(sync: DeviceSync) {
    val caps = rememberTvSettingsCapabilities()
    val cloud = sync.icloud
    val connected = sync.connected
    val supported = android.os.Build.VERSION.SDK_INT >= 28 && cloud.supported
    val allowSharedFolder = !caps.tvActive || caps.canOpenDocumentTree
    val ready = !sync.working && !cloud.working && (!supported || !cloud.module.busy)
    var useCloud by remember(connected, cloud.connected, supported, allowSharedFolder) {
        mutableStateOf(supported && (!connected || cloud.connected || !allowSharedFolder))
    }
    var pickerError by remember { mutableStateOf<String?>(null) }
    var confirmFolder by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) sync.connect(uri)
    }
    val failure = stringResource(R.string.device_sync_picker_failed)
    fun launchPicker() {
        pickerError = null
        if (useCloud) cloud.start()
        else runWithRecoverableUiFailure(failure, { picker.launch(null) }) { pickerError = it }
    }
    fun selectFolder() {
        if (sync.enabled(SyncDomain.Accounts)) confirmFolder = true else launchPicker()
    }
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection(footer = buildString {
            append(stringResource(R.string.device_sync_summary))
            if (connected && supported) append("\n" + stringResource(R.string.device_sync_method_hint))
            if (!supported) append("\n" + stringResource(R.string.device_sync_unsupported))
            if (caps.tvActive && !allowSharedFolder) append("\n当前电视不支持系统共享文件夹选择器，建议使用 iCloud 或「电视互联」局域网同步。")
        }) {
            val method = stringResource(R.string.device_sync_method)
            val shared = stringResource(R.string.device_sync_shared)
            val icloud = stringResource(R.string.device_sync_icloud)
            if (connected || !supported || !ready || !allowSharedFolder) SettingsLine(method, if (useCloud) icloud else shared)
            else SettingsChoice(method, useCloud, listOf(true, false), { if (it) icloud else shared }) {
                useCloud = it
                pickerError = null
            }
            SettingsDivider()
            SettingsToggle(stringResource(R.string.device_sync_enable), connected, change = { enabled ->
                if (enabled) selectFolder() else sync.disconnect()
            }, enabled = ready)
            if (connected) {
                SettingsDivider()
                SettingsLine(stringResource(R.string.device_sync_upload), icon = PlayerIcons.Cloud,
                    enabled = ready, accent = true, action = { sync.runNow(uploadOnly = true) })
                SettingsDivider(withIcon = true)
                SettingsLine(stringResource(R.string.device_sync_now), icon = SettingsIcons.Refresh,
                    enabled = ready, accent = true, action = { sync.runNow() })
                SettingsDivider(withIcon = true)
                SettingsLine(sync.folderName?.takeIf(String::isNotBlank) ?: stringResource(R.string.device_sync_folder),
                    value = if (useCloud) null else stringResource(R.string.device_sync_change), icon = PlayerIcons.Folder, enabled = ready,
                    subtitle = sync.lastSync?.let { stringResource(R.string.device_sync_last, syncDate(it)) },
                    action = if (useCloud) null else ::selectFolder)
            }
            if (!connected && (pickerError != null || sync.status?.failed == true || useCloud && cloud.error != null)) {
                SettingsDivider()
                SettingsLine(stringResource(if (useCloud) R.string.device_sync_sign_again else R.string.device_sync_retry), enabled = ready, accent = true, action = ::selectFolder)
            }
            if (sync.working || cloud.working) {
                val working = stringResource(R.string.device_sync_working)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics { contentDescription = working })
            }
            val failureText = pickerError ?: cloud.error?.takeIf { useCloud && cloud.stage == ICloudStage.Idle }
            (failureText?.let { HandoffFeedback(it, failed = true) } ?: sync.status)?.let {
                Text(it.message, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp, top = 4.dp),
                    color = if (it.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        if (supported) ICloudModuleSettings(cloud, useCloud, ready)
        SyncChoices(ready, sync::enabled, sync::setEnabled)
        if (connected) {
            if (sync.enabled(SyncDomain.Playback) && sync.offers.isNotEmpty()) {
                SettingsSection(stringResource(R.string.device_sync_available)) {
                    sync.offers.forEachIndexed { index, offer ->
                        if (index > 0) SettingsDivider()
                        HandoffRow(sync, offer, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                }
            }
            SettingsSection(stringResource(R.string.device_sync_devices)) {
                if (sync.devices.isEmpty()) SettingsLine(stringResource(R.string.device_sync_no_devices))
                sync.devices.forEachIndexed { index, device ->
                    if (index > 0) SettingsDivider()
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        SyncDeviceMark(device.name)
                        SettingsLine(device.name.ifBlank { stringResource(R.string.device_sync_device_unknown) },
                            subtitle = device.updatedAt.takeIf { it > 0 }?.let(::syncDate))
                    }
                }
            }
        }
    }
    if (confirmFolder) ConfirmSyncDomain(SyncDomain.Accounts, ready, { confirmFolder = false }, choosingFolder = true) { launchPicker() }
    if (supported) ICloudConnectionDialog(cloud)
}

/** Choices are available before connecting, so they apply to the very first exchange. */
@Composable
internal fun SyncChoices(ready: Boolean, enabled: (SyncDomain) -> Boolean, change: (SyncDomain, Boolean) -> Unit) {
    var pending by remember { mutableStateOf<SyncDomain?>(null) }
    SettingsSection(stringResource(R.string.device_sync_domains)) {
        SyncDomain.entries.forEachIndexed { index, domain ->
            if (index > 0) SettingsDivider()
            val (title, detail) = when (domain) {
                SyncDomain.Playback -> R.string.device_sync_playback to R.string.device_sync_playback_detail
                SyncDomain.Preferences -> R.string.device_sync_preferences to R.string.device_sync_preferences_detail
                SyncDomain.Plugins -> R.string.device_sync_plugins to R.string.device_sync_plugins_detail
                SyncDomain.Accounts -> R.string.device_sync_accounts to R.string.device_sync_accounts_detail
                SyncDomain.Listening -> R.string.device_sync_listening to R.string.device_sync_listening_detail
            }
            SettingsToggle(stringResource(title), enabled(domain), change = { checked ->
                if (checked && (domain == SyncDomain.Accounts || domain == SyncDomain.Plugins)) pending = domain
                else change(domain, checked)
            }, subtitle = stringResource(detail), enabled = ready)
        }
    }
    pending?.let { domain ->
        ConfirmSyncDomain(domain, ready, { pending = null }) { change(domain, true) }
    }
}

@Composable
private fun ConfirmSyncDomain(
    domain: SyncDomain, ready: Boolean, close: () -> Unit, choosingFolder: Boolean = false, confirm: () -> Unit,
) {
    val accounts = domain == SyncDomain.Accounts
    LiquidGlassAlertDialog(close,
        title = stringResource(if (accounts) R.string.device_sync_accounts_title else R.string.device_sync_plugins_title),
        message = stringResource(if (accounts) R.string.device_sync_accounts_warning else R.string.device_sync_plugins_warning),
        scrollContent = true,
        actions = listOf(
            LiquidDialogAction(stringResource(R.string.device_sync_cancel), LiquidDialogActionRole.Cancel, onClick = close),
            LiquidDialogAction(stringResource(when {
                choosingFolder -> R.string.device_sync_folder_continue
                accounts -> R.string.device_sync_accounts_allow
                else -> R.string.device_sync_plugins_allow
            }),
                enabled = ready) { close(); confirm() },
        ),
    )
}
