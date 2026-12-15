// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource

@Composable
internal fun ICloudModuleSettings(cloud: ICloudConnection, selected: Boolean, ready: Boolean) {
    val module = cloud.module
    DisposableEffect(module) {
        module.refresh()
        onDispose { module.cancel() }
    }
    val state = module.status
    val failure = module.failure?.let { stringResource(it) }
    if (state == null) {
        if (failure != null && selected) {
            SettingsSection { SettingsLine(stringResource(R.string.icloud_module_retry),
                subtitle = failure, accent = true, enabled = ready, action = module::refresh) }
        }
        return
    }
    val context = LocalContext.current
    fun size(bytes: Long) = Formatter.formatFileSize(context, bytes)
    val title = stringResource(R.string.icloud_module_title)
    val download = size(state.asset.compressedSize)
    val pending = state.change != ModuleChange.None
    if (selected || state.occupied > 0L) {
        val note = when {
            pending -> stringResource(if (state.change == ModuleChange.Remove)
                R.string.icloud_module_removing else R.string.icloud_module_replacing)
            module.prompt == null && failure != null -> failure
            cloud.connected && state.installed -> stringResource(R.string.icloud_module_disconnect)
            else -> null
        }
        SettingsSection(footer = note) {
            val description = when {
                state.installed -> stringResource(R.string.icloud_module_installed, ICloudRelease.VERSION)
                state.partial > 0 -> stringResource(R.string.icloud_module_paused, size(state.partial), download)
                else -> stringResource(R.string.icloud_module_optional, ICloudRelease.VERSION, download)
            }
            SettingsLine(title, value = if (state.occupied > 0) size(state.occupied) else null, subtitle = description)
            if (!pending) {
                if (state.installed || cloud.connected || state.occupied > 0) {
                    SettingsDivider()
                    val label = when {
                        state.partial > 0 -> R.string.icloud_module_resume
                        state.installed -> R.string.icloud_module_redownload
                        else -> R.string.icloud_module_download
                    }
                    SettingsLine(stringResource(label), accent = true, enabled = ready,
                        action = {
                            if (selected && !state.installed && !cloud.connected) cloud.start()
                            else module.request(ModulePrompt.Download)
                        })
                }
                if (!cloud.connected && state.occupied > 0) {
                    SettingsDivider()
                    SettingsLine(stringResource(R.string.icloud_module_remove), enabled = ready,
                        action = { module.request(ModulePrompt.Remove) })
                }
            }
        }
    }
    val prompt = module.prompt ?: return
    val removing = prompt == ModulePrompt.Remove
    val busy = module.busy
    fun cancel() {
        module.cancel()
        module.refresh()
    }
    val confirm = when {
        removing -> R.string.icloud_module_remove
        failure != null -> R.string.icloud_module_retry
        state.partial > 0 -> R.string.icloud_module_resume
        else -> R.string.icloud_module_download
    }
    LiquidGlassAlertDialog(::cancel, title, scrollContent = true, dismissOnClickOutside = false,
        actions = buildList {
            add(LiquidDialogAction(stringResource(R.string.device_sync_cancel),
                LiquidDialogActionRole.Cancel, enabled = !(busy && removing), onClick = ::cancel))
            if (!busy) add(LiquidDialogAction(stringResource(confirm),
                if (removing) LiquidDialogActionRole.Destructive else LiquidDialogActionRole.Primary,
                onClick = module::confirm))
        }) {
        if (removing) {
            Text(stringResource(R.string.icloud_module_remove_info))
        } else {
            Text(stringResource(R.string.icloud_module_info, ICloudRelease.VERSION, download))
            if (ICloudModule.ready) Text(stringResource(R.string.icloud_module_restart))
            if (busy) {
                val total = state.asset.compressedSize
                val bytes = module.received.coerceIn(0, total)
                LinearProgressIndicator(progress = { bytes.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                Text(if (bytes == total) stringResource(R.string.icloud_module_verifying)
                    else stringResource(R.string.icloud_module_progress, size(bytes), download),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (failure != null) Text(failure, color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium)
    }
}
