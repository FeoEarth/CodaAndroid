// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/** Keep the QR and removal presenters alive when the account row leaves the viewport. */
@Composable
internal fun SettingsAccountPresenter(
    model: CodaModel, addPlugin: () -> Unit, form: @Composable (@Composable () -> Unit) -> Unit,
) {
    var signIn by rememberSaveable { mutableStateOf<String?>(null) }
    var removal by remember { mutableStateOf<SavedMusicAccount?>(null) }
    form {
        AccountGroup(model, login = { signIn = it.sourceId }, remove = { removal = it }, addPlugin)
    }
    MusicProvider.decode(signIn)?.let { provider ->
        AccountSignInDialog(model, provider, addOnly = true) {
            model.cancelAccountSignIn(provider, adding = true)
            signIn = null
        }
    }
    removal?.let { item ->
        RemoveMusicAccountPrompt(item, dismiss = { removal = null }) {
            model.removeSavedMusicAccount(item)
            removal = null
        }
    }
}

@Composable
private fun AccountGroup(
    model: CodaModel, login: (MusicProvider) -> Unit, remove: (SavedMusicAccount) -> Unit, addPlugin: () -> Unit,
) {
    val saved = model.musicAccounts.saved
    LaunchedEffect(model.musicAccounts, saved.accountKeys()) {
        if (RuntimeSafety.mode.extensions && saved.isNotEmpty()) {
            // Let the sheet settle first. Scrolling past the cards cancels pending work.
            delay(400)
            model.musicAccounts.refreshStatuses(saved, reuseRecent = true)
        }
    }
    val tv = LocalTvEnvironment.current.active
    val editing = rememberPlatformReorder(model.musicAccounts.directory)
    val reordering = editing?.value == true
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingsHeading("账号管理", Modifier.weight(1f))
            PlatformReorderButton(editing)
        }
        MusicAccountCards(model, reordering, inset = 0.dp,
            login = login, remove = remove)
        if (reordering) Text(
            if (tv) "使用上移/下移按钮调整平台顺序，同一平台的账号一起移动。" else "拖动调整平台顺序，同一平台的账号一起移动。",
            Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
        )
        SettingsSection {
            val target = model.musicAccounts.directory.loginTarget(saved)
            PlatformLoginAction("登录账号", target, model.musicAccounts.busy, login, addPlugin)
            if (!tv) {
                val clipboard = androidx.compose.ui.platform.LocalContext.current
                    .getSystemService(android.content.ClipboardManager::class.java)
                val ready = !model.musicAccounts.busy && clipboard != null && RuntimeSafety.mode.extensions
                SettingsLine("导出登录数据到剪贴板", icon = PlayerIcons.Share, enabled = ready, accent = true) {
                    clipboard?.let { model.musicAccounts.transferLogins(it, export = true) }
                }
                SettingsLine("从剪贴板导入登录数据", icon = SettingsIcons.Import, enabled = ready, accent = true) {
                    clipboard?.let { model.musicAccounts.transferLogins(it, export = false) }
                }
            } else {
                SettingsDivider(withIcon = true)
                SettingsLine(
                    "手机 / 浏览器协同登录",
                    subtitle = "在手机 Coda 遥控页或浏览器管理页可直接扫码、短信登录或一键同步账号到本电视",
                    icon = TvIcons.Phone,
                )
            }
            model.musicAccounts.accountStatus?.let { SettingsLine(it) }
        }
    }
}
