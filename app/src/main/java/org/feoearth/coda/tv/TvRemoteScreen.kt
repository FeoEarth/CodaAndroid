// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Unified "电视互联与遥控" settings page inside 设置 → 设备与连接:
 * - On TV mode: manages persistent TV Connect toggle, QR/PIN pairing, and authorized devices.
 * - Phone and tablet use native settings destinations. Playback and navigation live in PlayerScreen.
 */
@Composable
internal fun TvConnectSettingsPage(model: CodaModel, page: SettingsPage, navigate: (SettingsPage) -> Unit) {
    val tv = LocalTvEnvironment.current
    if (tv.active) {
        TvSideConnectSettingsContent()
    } else {
        PhoneTvSettings(model, page, navigate)
    }
}

@Composable
private fun TvSideConnectSettingsContent() {
    val tvPrefs = LocalTvPreferences.current
    val coordinator = remember { CodaApplication.currentOrNull()?.tvConnect }
    val runtime = coordinator?.state?.collectAsState()?.value ?: TvConnectRuntimeState()
    val devices = coordinator?.store?.devices?.collectAsState()?.value.orEmpty()
    var showPairing by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection(
            "电视互联与手机遥控",
            footer = "开启后在 TV 前台及后台播放期间保持局域网在线，供手机 Coda 与浏览器持久遥控、实时输入、搜歌投播和加密同步配置。账号凭证、插件安装与权限变更均需在电视端亲自确认。",
        ) {
            SettingsToggle(
                title = "开启电视局域网互联",
                checked = tvPrefs?.connectEnabled ?: runtime.enabled,
                change = { next ->
                    tvPrefs?.setConnectEnabled(next)
                    coordinator?.updateTvPolicy(true, next)
                },
                subtitle = when {
                    !runtime.enabled -> "已关闭"
                    runtime.running && runtime.onlineDeviceIds.isNotEmpty() -> "运行中 · 当前在线 ${runtime.onlineDeviceIds.size} 台设备"
                    runtime.running -> "运行中 · 等待手机连接（端口 ${runtime.port}）"
                    else -> "未检测到可用局域网"
                },
            )
            SettingsDivider()
            SettingsLine(
                title = "配对二维码与已配对设备",
                value = if (devices.isNotEmpty()) "${devices.size} 台已配对" else null,
                subtitle = "查看二维码、6 位配对码或移除已授权的手机与浏览器",
                kind = SettingsRowKind.Page,
                enabled = coordinator != null,
            ) {
                showPairing = true
            }
        }

        if (devices.isNotEmpty()) {
            SettingsSection("已配对的手机与浏览器") {
                devices.forEachIndexed { idx, device ->
                    if (idx > 0) SettingsDivider()
                    val online = device.id in runtime.onlineDeviceIds
                    SettingsLine(
                        title = device.name,
                        value = if (online) "在线" else "离线",
                        subtitle = if (device.clientType == "android") "Coda 手机 App（点击移除授权）" else "Web 浏览器（点击移除授权）",
                    ) {
                        coordinator?.revokeDevice(device.id)
                    }
                }
            }
        }
    }

    if (showPairing && coordinator != null) {
        TvConnectPairingDialog(coordinator = coordinator, onDismiss = { showPairing = false })
    }
}

@Composable
private fun PhoneTvSettings(model: CodaModel, page: SettingsPage, navigate: (SettingsPage) -> Unit) {
    val remoteHost = LocalPlayerRemote.current ?: return
    val remote = remoteHost.client
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    if (page == SettingsPage.TvConnect) DisposableEffect(remote) {
        remote.retainDiscovery()
        onDispose { remote.releaseDiscovery() }
    }

    val savedTvs by remote.savedTvs.collectAsState()
    val discoveredTvs by remote.discoveredTvs.collectAsState()
    val liveSession = remote.session.collectAsState()
    val session by remember(liveSession) {
        derivedStateOf {
            val current = liveSession.value
            current.copy(playback = TvRemotePlaybackSnapshot(hasTrack = current.playback.hasTrack),
                queue = emptyList(), lyrics = emptyList())
        }
    }

    var pairingTarget by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var renamingTv by remember { mutableStateOf<SavedTvEndpoint?>(null) }
    var showQrPasteDialog by remember { mutableStateOf(false) }
    var showSyncDialog by remember(session.activeTv?.deviceId) { mutableStateOf(false) }
    var phoneLoginProvider by remember(session.activeTv?.deviceId) { mutableStateOf<MusicProvider?>(null) }
    val notify = rememberCodaToast()
    var exportedBundleInfo by remember { mutableStateOf<Pair<File, String>?>(null) }
    val activeTv = session.activeTv
    LaunchedEffect(remoteHost.pairingTarget) {
        remoteHost.pairingTarget?.let {
            pairingTarget = it.host to it.port
            remoteHost.consumePairingTarget()
        }
    }
    LaunchedEffect(session.statusMessage, session.errorMessage) {
        val msg = session.errorMessage ?: session.statusMessage
        if (!msg.isNullOrBlank()) {
            remote.clearMessage()
            notify(msg)
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        when {
            page == SettingsPage.TvConnect -> {
                if (savedTvs.isNotEmpty()) SettingsSection("我的电视") {
                    savedTvs.forEachIndexed { index, tv ->
                        if (index > 0) SettingsDivider()
                        val current = activeTv?.deviceId == tv.deviceId
                        val status = when {
                            current && session.connected -> "已连接"
                            current && session.connecting -> "连接中…"
                            discoveredTvs.any { it.endpointKey == tv.endpointKey } -> "附近"
                            else -> "已配对"
                        }
                        SettingsLine(tv.tvName, value = status, icon = TvIcons.Tv, kind = SettingsRowKind.Page) {
                            if (!current || (!session.connecting && !session.connected)) remote.connect(tv)
                            navigate(SettingsPage.TvDevice)
                        }
                    }
                }
                SettingsSection {
                    SettingsLine("遥控器偏好", icon = TvIcons.Remote, kind = SettingsRowKind.Page) {
                        navigate(SettingsPage.TvRemotePreferences)
                    }
                }
                val unsavedDiscovered = discoveredTvs.filter { d -> savedTvs.none { it.endpointKey == d.endpointKey } }
                SettingsSection(
                    "添加电视",
                    footer = "在同一局域网内，选择电视并输入屏幕上的配对码。",
                ) {
                    if (unsavedDiscovered.isEmpty()) {
                        SettingsLine(
                            title = if (savedTvs.isEmpty()) "正在扫描局域网电视…" else "未发现更多未配对电视",
                            subtitle = "请确保电视已进入 TV 模式并开启「电视互联」，且与手机处于同一 Wi-Fi",
                            enabled = false,
                        ) {}
                    } else {
                        unsavedDiscovered.forEachIndexed { idx, item ->
                            if (idx > 0) SettingsDivider()
                            SettingsLine(
                                title = item.serviceName,
                                value = "配对",
                                subtitle = "${item.host}:${item.port}",
                                kind = SettingsRowKind.Page,
                            ) {
                                pairingTarget = item.host to item.port
                            }
                        }
                    }
                    SettingsDivider()
                    SettingsLine(
                        title = "粘贴二维码链接或手动输入地址",
                        subtitle = "支持扫码得到的完整链接（含 #p= 配对参数）或局域网 IP:端口",
                        kind = SettingsRowKind.Page,
                    ) {
                        showQrPasteDialog = true
                    }
                    if (!session.connected) {
                        SettingsDivider()
                        SettingsLine("导出加密同步包", kind = SettingsRowKind.Page) { showSyncDialog = true }
                    }
                }
            }

            activeTv == null -> SettingsSection {
                SettingsLine("选择电视", kind = SettingsRowKind.Page) { navigate(SettingsPage.TvConnect) }
            }
            page == SettingsPage.TvDevice -> TvDeviceSettings(model, remote, session, activeTv, navigate,
                onRename = { renamingTv = activeTv }, onSync = { showSyncDialog = true })
            !session.connected -> SettingsSection { SettingsLine("等待电视连接…", enabled = false) }
            page == SettingsPage.TvAccounts -> TvAccountSettings(model, remote, session) { phoneLoginProvider = it }
            page == SettingsPage.TvAccess -> TvAccessSettings(remote, session)
            page == SettingsPage.TvLogs -> TvLogSettings(remote, session)
        }

        // Exported encrypted .coda-sync bundle card
        exportedBundleInfo?.let { (file, passphrase) ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(colors.primary.copy(alpha = 0.10f))
                    .border(1.dp, colors.primary.copy(alpha = 0.28f), RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("已生成加密同步包", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                Text(
                    "一次性 6 位口令：${passphrase.chunked(3).joinToString(" ")}",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = colors.primary,
                )
                Text(
                    "文件：${file.name}（AES-256-GCM 加密）。可在浏览器 Coda TV 管理中心导入并输入此口令。",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            runCatching {
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/octet-stream"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(share, "分享 Coda 加密同步包"))
                            }.onFailure { notify("打开系统分享失败：${it.message}") }
                        },
                    ) {
                        Text("分享 / 保存文件")
                    }
                    OutlinedButton(
                        onClick = {
                            runCatching { file.delete() }
                            exportedBundleInfo = null
                        },
                    ) {
                        Text("关闭")
                    }
                }
            }
        }
    }

    phoneLoginProvider?.let { target ->
        val beforeAccount = remember(target) {
            model.musicAccounts.enabledAccounts.firstOrNull { it.provider == target }
        }
        AccountSignInDialog(
            model = model,
            provider = target,
            addOnly = false,
        ) {
            phoneLoginProvider = null
            val afterAccount = model.musicAccounts.enabledAccounts.firstOrNull { it.provider == target }
            if (afterAccount != null && (beforeAccount == null || afterAccount != beforeAccount)) {
                scope.launch {
                    remote.pushSingleProviderAccount(target.sourceId)
                        .onFailure { notify(it.message ?: "自动推送账号到电视失败") }
                }
            }
        }
    }

    // ECDH PIN Pairing Dialog for discovered TV
    pairingTarget?.let { (address, port) ->
        var pin by remember(address, port) { mutableStateOf("") }
        var busy by remember(address, port) { mutableStateOf(false) }
        LiquidGlassAlertDialog(
            onDismissRequest = { if (!busy) pairingTarget = null },
            title = "配对 Coda TV",
            message = "请输入电视屏幕上显示的 6 位配对码（$address:$port）。配对密钥通过 ECDH P-256 协商保护。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, enabled = !busy) { pairingTarget = null },
                LiquidDialogAction("配对并连接", LiquidDialogActionRole.Primary, enabled = !busy && pin.trim().length == 6) {
                    busy = true
                    scope.launch {
                        remote.pairWithPin(address, port, pin.trim())
                            .onSuccess {
                                pairingTarget = null
                                remoteHost.open(it)
                            }
                            .onFailure {
                                busy = false
                                notify(it.message ?: "配对失败")
                            }
                    }
                },
            ),
        ) {
            LiquidDialogTextField(
                value = pin,
                onValueChange = { pin = it.filter(Char::isDigit).take(6) },
                placeholder = "6 位配对码",
            )
        }
    }

    // Rename Saved TV Dialog
    renamingTv?.let { target ->
        var nextName by remember(target.deviceId) { mutableStateOf(target.tvName) }
        LiquidGlassAlertDialog(
            onDismissRequest = { renamingTv = null },
            title = "重命名电视",
            message = "为 ${target.host}:${target.port} 设置易辨认的名称（如「客厅电视」「卧室投影」）。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { renamingTv = null },
                LiquidDialogAction("保存", LiquidDialogActionRole.Primary, enabled = nextName.isNotBlank()) {
                    remote.renameSavedTv(target.deviceId, nextName)
                    renamingTv = null
                },
            ),
        ) {
            LiquidDialogTextField(
                value = nextName,
                onValueChange = { nextName = it.take(36) },
                placeholder = "电视名称",
            )
        }
    }

    // Manual / QR URL Pairing Dialog
    if (showQrPasteDialog) {
        var rawInput by remember { mutableStateOf("") }
        var manualPin by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        LiquidGlassAlertDialog(
            onDismissRequest = { if (!busy) showQrPasteDialog = false },
            title = "扫码链接或手动连接电视",
            message = "粘贴电视二维码扫描得到的完整链接（自动加密配对），或填写局域网地址 + 6 位配对码。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, enabled = !busy) { showQrPasteDialog = false },
                LiquidDialogAction("连接", LiquidDialogActionRole.Primary, enabled = !busy && rawInput.isNotBlank()) {
                    busy = true
                    scope.launch {
                        val trimmed = rawInput.trim()
                        val result = if (trimmed.contains("#")) {
                            remote.pairWithQrUrl(trimmed)
                        } else {
                            val clean = trimmed.removePrefix("http://").removeSuffix("/")
                            val host = clean.substringBefore(':')
                            val port = clean.substringAfter(':', "").toIntOrNull() ?: 0
                            if (host.isBlank() || port !in 1..65535 || manualPin.trim().length != 6) {
                                Result.failure(IllegalArgumentException("请填写「IP:端口」和 6 位配对码"))
                            } else {
                                remote.pairWithPin(host, port, manualPin.trim())
                            }
                        }
                        busy = false
                        result
                            .onSuccess {
                                showQrPasteDialog = false
                                remoteHost.open(it)
                            }
                            .onFailure { notify(it.message ?: "连接配对失败") }
                    }
                },
            ),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LiquidDialogTextField(
                    value = rawInput,
                    onValueChange = { rawInput = it },
                    placeholder = "http://192.168.x.x:端口 或完整二维码链接",
                )
                if (!rawInput.contains("k=")) {
                    LiquidDialogTextField(
                        value = manualPin,
                        onValueChange = { manualPin = it.filter(Char::isDigit).take(6) },
                        placeholder = "6 位配对码（使用完整二维码链接时无需填写）",
                    )
                }
            }
        }
    }

    // One-tap Encrypted Sync / Export Dialog
    if (showSyncDialog) {
        var syncBusy by remember { mutableStateOf(false) }
        PhoneTvSyncDialog(
            connectedTvName = activeTv?.tvName?.takeIf { session.connected },
            busy = syncBusy,
            onDismiss = { if (!syncBusy) showSyncDialog = false },
            onPushToTv = { opts ->
                if (syncBusy) return@PhoneTvSyncDialog
                syncBusy = true
                scope.launch {
                    remote.pushSyncToTv(opts)
                        .onSuccess {
                            syncBusy = false
                            showSyncDialog = false
                            notify(it)
                        }
                        .onFailure {
                            syncBusy = false
                            notify(it.message ?: "同步发送失败")
                        }
                }
            },
            onExportBundle = { opts ->
                if (syncBusy) return@PhoneTvSyncDialog
                syncBusy = true
                scope.launch {
                    remote.exportEncryptedBundle(opts)
                        .onSuccess { result ->
                            syncBusy = false
                            showSyncDialog = false
                            exportedBundleInfo = result
                        }
                        .onFailure {
                            syncBusy = false
                            notify(it.message ?: "同步包导出失败")
                        }
                }
            },
        )
    }
}

@Composable
internal fun TvKeyboardDialog(remote: TvRemoteClient, input: TvRemoteInputSnapshot, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf(input.value) }
    var draft by remember { mutableStateOf<Job?>(null) }
    val focus = remember { FocusRequester() }
    val canSend = input.active || text.isNotBlank()

    fun submit() {
        if (!canSend) return
        draft?.cancel()
        remote.sendInput(text, submit = true, targetId = input.id)
        onDismiss()
    }

    LiquidGlassAlertDialog(
        onDismissRequest = onDismiss,
        title = if (input.active) input.label.ifBlank { "电视输入" } else "在电视上搜索",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, onClick = onDismiss),
            LiquidDialogAction(if (input.active) input.submitLabel else "搜索", enabled = canSend, onClick = ::submit),
        ),
    ) {
        LiquidDialogTextField(
            value = text,
            onValueChange = { next ->
                text = next
                if (input.active) {
                    draft?.cancel()
                    draft = scope.launch {
                        delay(140L)
                        remote.sendInput(next, submit = false, targetId = input.id)
                    }
                }
            },
            modifier = Modifier.focusRequester(focus),
            placeholder = if (input.active) "文字将实时同步到电视" else "歌曲、歌手或专辑",
            keyboardOptions = KeyboardOptions(imeAction = if (input.active) ImeAction.Send else ImeAction.Search),
            keyboardActions = KeyboardActions(onSend = { submit() }, onSearch = { submit() }),
        )
        LaunchedEffect(focus) { focus.requestFocus() }
    }
}

@Composable
private fun PhoneTvSyncDialog(
    connectedTvName: String?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onPushToTv: (TvSyncExportOptions) -> Unit,
    onExportBundle: (TvSyncExportOptions) -> Unit,
) {
    var syncSettings by remember { mutableStateOf(true) }
    var syncPlugins by remember { mutableStateOf(true) }
    var syncPermissions by remember { mutableStateOf(true) }
    var syncAccounts by remember { mutableStateOf(false) }

    val opts = TvSyncExportOptions(
        includeSettings = syncSettings,
        includePlugins = syncPlugins,
        includePermissions = syncPermissions,
        includeAccounts = syncAccounts,
    )
    val anySelected = syncSettings || syncPlugins || syncPermissions || syncAccounts

    LiquidGlassAlertDialog(
        onDismissRequest = onDismiss,
        title = "同步手机 Coda 配置到电视",
        message = "所有敏感数据采用 AES-256-GCM 端到端加密传输，并在电视端逐项弹窗审核确认后才生效。",
        actions = buildList {
            add(LiquidDialogAction("取消", LiquidDialogActionRole.Cancel, enabled = !busy, onClick = onDismiss))
            add(
                LiquidDialogAction(
                    if (busy) "处理中…" else "导出同步包",
                    LiquidDialogActionRole.Cancel,
                    enabled = anySelected && !busy,
                    onClick = { onExportBundle(opts) },
                ),
            )
            if (connectedTvName != null) {
                add(
                    LiquidDialogAction(
                        if (busy) "发送中…" else "加密推送到电视",
                        LiquidDialogActionRole.Primary,
                        enabled = anySelected && !busy,
                        onClick = { onPushToTv(opts) },
                    ),
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SyncCheckRow("应用与播放配置（音质、歌词、外观、网络）", syncSettings) { if (!busy) syncSettings = it }
            SyncCheckRow("已安装插件包、插件源与 LX 自定义音源", syncPlugins) { if (!busy) syncPlugins = it }
            SyncCheckRow("插件启用状态与权限授权", syncPermissions) { if (!busy) syncPermissions = it }
            SyncCheckRow("各平台账号登录凭证（需电视端二次确认）", syncAccounts) { if (!busy) syncAccounts = it }
        }
    }
}

@Composable
private fun SyncCheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
    }
}
