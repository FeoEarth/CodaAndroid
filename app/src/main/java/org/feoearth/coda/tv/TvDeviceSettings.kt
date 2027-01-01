// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Intent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch

@Composable
internal fun TvDeviceSettings(
    model: CodaModel, remote: TvRemoteClient, session: TvRemoteSessionState, tv: SavedTvEndpoint,
    navigate: (SettingsPage) -> Unit, onRename: () -> Unit, onSync: () -> Unit,
) {
    val host = LocalPlayerRemote.current
    val route by model.connectRoute.collectAsState()
    val playingHere = route.activeTv?.deviceId == tv.deviceId
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    var forget by remember(tv.deviceId) { mutableStateOf(false) }
    SettingsSection(tv.tvName, footer = if (session.connected) session.routeTitle else session.errorMessage) {
        if (session.connected) {
            SettingsLine("打开遥控器", icon = TvIcons.Remote, kind = SettingsRowKind.Page) { host?.open(tv) }
            SettingsDivider()
            if (!playingHere) {
                SettingsLine(if (model.current == null) "接管电视播放" else "在电视上继续播放",
                    icon = TvIcons.Tv, enabled = !route.isSwitching) { model.switchPlaybackToTv(tv) }
            } else {
                SettingsLine("断开音频输出", icon = TvIcons.Tv, enabled = !route.isSwitching) { model.disconnectConnectTv() }
            }
            if (session.playback.hasTrack && (playingHere || !route.isRemote)) {
                SettingsDivider()
                SettingsLine("在本机继续播放", icon = TvIcons.Phone, enabled = !route.isSwitching) {
                    model.switchPlaybackToLocal(tv.deviceId)
                }
            }
        } else {
            SettingsLine(if (session.connecting) "正在连接…" else "重新连接", enabled = !session.connecting) { remote.connect(tv) }
        }
    }
    if (session.connected) {
        if (session.pendingApprovals.isNotEmpty()) SettingsSection("请在电视上确认") {
            session.pendingApprovals.forEachIndexed { index, item ->
                if (index > 0) SettingsDivider()
                SettingsLine(item.title, subtitle = item.fromDeviceName)
            }
        }
        SettingsSection("管理") {
            SettingsLine("账号与登录", kind = SettingsRowKind.Page) { navigate(SettingsPage.TvAccounts) }
            SettingsDivider()
            SettingsLine("同步手机配置", kind = SettingsRowKind.Page, action = onSync)
            SettingsDivider()
            SettingsLine("已授权设备", session.pairedDevices.size.toString(), kind = SettingsRowKind.Page) { navigate(SettingsPage.TvAccess) }
            SettingsDivider()
            SettingsLine("诊断与日志", kind = SettingsRowKind.Page) { navigate(SettingsPage.TvLogs) }
        }
    }
    SettingsSection("设备") {
        SettingsLine("名称", tv.tvName, kind = SettingsRowKind.Page, action = onRename)
        SettingsDivider()
        SettingsLine("局域网地址", tv.endpointKey)
        if (session.connected) {
            SettingsDivider()
            SettingsLine("刷新电视配对码") {
                scope.launch { remote.refreshTvPairingPin().onSuccess(notify).onFailure { notify(it.message ?: "刷新失败") } }
            }
        }
    }
    SettingsSection {
        SettingsLine("断开遥控连接", accent = true) {
            remote.disconnect()
            navigate(SettingsPage.TvConnect)
        }
        SettingsDivider()
        SettingsLine("忘记此电视") { forget = true }
    }
    if (forget) LiquidGlassAlertDialog({ forget = false }, "忘记「${tv.tvName}」？",
        message = "移除本机保存的配对信息，再次连接需要重新配对。",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { forget = false },
            LiquidDialogAction("忘记", LiquidDialogActionRole.Destructive) {
                if (playingHere) model.disconnectConnectTv()
                remote.forgetTv(tv.deviceId)
                navigate(SettingsPage.TvConnect)
            },
        ))
}

@Composable
internal fun TvAccountSettings(
    model: CodaModel, remote: TvRemoteClient, session: TvRemoteSessionState, login: (MusicProvider) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    if (session.accounts.isEmpty()) SettingsSection { SettingsLine("电视暂无可用的音乐平台", enabled = false) }
    session.accounts.forEach { account ->
        val provider = MusicProvider.decode(account.provider)?.takeIf { it.scriptPlatform() != null }
        val signedIn = model.musicAccounts.enabledAccounts.any { it.provider.sourceId == account.provider }
        SettingsSection(account.label) {
            SettingsLine("电视账号", if (account.signedIn) account.nickname.ifBlank { "已登录" } else "未登录")
            if (signedIn) {
                SettingsDivider()
                SettingsLine("同步手机账号", accent = true) {
                    scope.launch { remote.pushSingleProviderAccount(account.provider).onFailure { notify(it.message ?: "同步失败") } }
                }
            }
            if (provider != null) {
                SettingsDivider()
                SettingsLine(if (signedIn) "重新登录并同步" else "手机登录并同步", kind = SettingsRowKind.Page) { login(provider) }
            }
            if (account.supportsQr) {
                SettingsDivider()
                SettingsLine("在电视上扫码登录") {
                    scope.launch { remote.startRemoteQrLogin(account.provider).onFailure { notify(it.message ?: "扫码登录失败") } }
                }
            }
        }
    }
}

@Composable
internal fun TvAccessSettings(remote: TvRemoteClient, session: TvRemoteSessionState) {
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    SettingsSection(session.activeTv?.tvName) {
        if (session.pairedDevices.isEmpty()) SettingsLine("暂无已授权设备", enabled = false)
        session.pairedDevices.forEachIndexed { index, device ->
            if (index > 0) SettingsDivider()
            val menu = rememberCodaMenuState(device.id)
            androidx.compose.foundation.layout.Box {
                SettingsLine(device.name + if (device.id == session.activeTv?.deviceId) "（本机）" else "",
                    if (device.online) "在线" else "离线", icon = if (device.clientType == "android") TvIcons.Phone else TvIcons.Wifi,
                    kind = SettingsRowKind.Menu) { menu.open() }
                CodaMenu(menu, device.name) {
                    CodaMenuItem("撤销授权", destructive = true) {
                        menu.dismiss()
                        scope.launch { remote.revokeDeviceOnTv(device.id).onFailure { notify(it.message ?: "撤销授权失败") } }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TvLogSettings(remote: TvRemoteClient, session: TvRemoteSessionState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    val diag = session.diagnostics
    var downloading by remember { mutableStateOf(false) }
    LaunchedEffect(session.activeTv?.deviceId) { remote.fetchDiagnosticsSummary() }
    SettingsSection(session.activeTv?.tvName, footer = "导出日志需要在电视端确认授权。详细日志将在 15 分钟后自动关闭。") {
        SettingsToggle("详细日志", diag?.mode.equals("DETAILED", true), { enabled ->
            scope.launch {
                remote.setTvLogMode(if (enabled) LogMode.DETAILED else LogMode.STANDARD, minutes = 15)
                    .onFailure { notify(it.message ?: "切换日志模式失败") }
            }
        }, enabled = diag != null)
        SettingsDivider()
        SettingsLine("刷新诊断状态", value = diag?.takeIf { it.accessGranted }?.let { "授权剩余 ${(it.accessRemainingSeconds + 59) / 60} 分钟" }) {
            scope.launch { remote.fetchDiagnosticsSummary().onFailure { notify(it.message ?: "读取失败") } }
        }
        SettingsDivider()
        if (diag?.accessGranted == true) {
            SettingsLine(if (downloading) "正在下载…" else "导出日志", enabled = !downloading) {
                downloading = true
                scope.launch {
                    runCatching {
                        val file = remote.downloadDiagnosticsBundle(LogFormat.ZIP).getOrThrow()
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "application/zip"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(share, "分享电视诊断日志包"))
                    }.onFailure { notify(it.message ?: "导出失败") }
                    downloading = false
                }
            }
            SettingsDivider()
            SettingsLine("撤销日志授权") { scope.launch { remote.revokeDiagnosticsAccess().onFailure { notify(it.message ?: "撤销失败") } } }
        } else SettingsLine("申请日志授权") {
            scope.launch { remote.requestDiagnosticsAccess().onFailure { notify(it.message ?: "申请失败") } }
        }
    }
}
