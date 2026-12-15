// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider

internal fun cloudChildPath(parent: String, child: String): String? {
    if (!iCloudPath(parent) || !iCloudName(child)) return null
    return parent.trimEnd('/') + "/" + child
}

internal fun cloudParentPath(path: String) = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }

@Composable
internal fun ICloudConnectionDialog(cloud: ICloudConnection) {
    val stage = cloud.stage
    if (stage == ICloudStage.Idle) return
    DisposableEffect(cloud) {
        onDispose { if (cloud.stage != ICloudStage.Idle) cloud.cancel() }
    }
    key(stage) {
        var account by remember { mutableStateOf("") }
        var secret by remember { mutableStateOf("") }
        var china by remember { mutableStateOf(false) }
        val ready = !cloud.working
        fun close() {
            secret = ""
            account = ""
            cloud.cancel()
        }
        DisposableEffect(Unit) {
            onDispose { secret = ""; account = "" }
        }
        val (title, submit, valid) = when (stage) {
            ICloudStage.Login -> Triple(R.string.device_sync_login_title, R.string.device_sync_login,
                account.isNotBlank() && secret.isNotEmpty())
            ICloudStage.Verify -> Triple(R.string.device_sync_verify_title, R.string.device_sync_verify, secret.length == 6)
            ICloudStage.Folder -> Triple(R.string.device_sync_folder_title, R.string.device_sync_folder_choose,
                iCloudPath(cloud.folder) && cloud.error == null)
            ICloudStage.Idle -> error("Login dialog requires an active session")
        }
        LiquidGlassAlertDialog(::close, stringResource(title), maxWidth = 420.dp, scrollContent = true,
            dismissOnClickOutside = false,
            actions = listOf(
                LiquidDialogAction(stringResource(R.string.device_sync_cancel), LiquidDialogActionRole.Cancel, onClick = ::close),
                LiquidDialogAction(stringResource(submit), enabled = ready && valid) {
                    val input = secret
                    secret = ""
                    when (stage) {
                        ICloudStage.Login -> cloud.login(account.trim(), input, china)
                        ICloudStage.Verify -> cloud.verify(input)
                        ICloudStage.Folder -> cloud.choose()
                        ICloudStage.Idle -> Unit
                    }
                },
            )) {
            val view = LocalView.current
            SideEffect {
                (view.parent as? DialogWindowProvider)?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            cloud.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (stage) {
                ICloudStage.Login -> {
                    Text(stringResource(R.string.device_sync_login_info), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(R.string.device_sync_adp), style = MaterialTheme.typography.bodyMedium)
                    val local = stringResource(R.string.device_sync_china)
                    val global = stringResource(R.string.device_sync_global)
                    if (ready) SettingsChoice(stringResource(R.string.device_sync_region), china, listOf(false, true),
                        { if (it) local else global }) { china = it }
                    LiquidDialogTextField(account, { if (ready) account = it }, label = stringResource(R.string.device_sync_apple),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
                    LiquidDialogTextField(secret, { if (ready) secret = it }, label = stringResource(R.string.device_sync_password),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done))
                }
                ICloudStage.Verify -> {
                    Text(stringResource(R.string.device_sync_verify_info), style = MaterialTheme.typography.bodyMedium)
                    LiquidDialogTextField(secret, { if (ready) secret = it.filter { ch -> ch in '0'..'9' }.take(6) },
                        label = stringResource(R.string.device_sync_code), visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done))
                }
                ICloudStage.Folder -> CloudDirectory(cloud)
                ICloudStage.Idle -> Unit
            }
        }
    }
}

@Composable
private fun CloudDirectory(cloud: ICloudConnection) {
    val path = cloud.folder
    val entries = remember(path, cloud.children) {
        cloud.children.distinct().mapNotNull { name -> cloudChildPath(path, name)?.let { name to it } }
    }
    Text(stringResource(R.string.device_sync_folder_hint), style = MaterialTheme.typography.bodyMedium)
    Text(path, style = MaterialTheme.typography.titleSmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton({ cloud.browse(cloudParentPath(path)) }, enabled = !cloud.working && path != "/") {
            Text(stringResource(R.string.device_sync_folder_up))
        }
        TextButton({ cloud.browse(path) }, enabled = !cloud.working) { Text(stringResource(R.string.device_sync_folder_refresh)) }
    }
    if (entries.isEmpty() && !cloud.working && cloud.error == null) Text(stringResource(R.string.device_sync_folder_empty))
    key(path) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 264.dp)) {
            items(entries, key = { it.second }) { (name, child) ->
                SettingsLine(name, icon = PlayerIcons.Folder, kind = SettingsRowKind.Page, enabled = !cloud.working,
                    action = { cloud.browse(child) })
            }
        }
    }
}
