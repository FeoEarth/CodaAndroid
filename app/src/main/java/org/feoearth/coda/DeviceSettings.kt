// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun DeviceSettings(navigate: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    val tv = LocalTvEnvironment.current.active
    val connected by AndroidAutoSettings.connected.collectAsStateWithLifecycle()
    LaunchedEffect(context) { BluetoothLyrics.attach(context.applicationContext) }
    val loaded by BluetoothLyrics.loaded.collectAsStateWithLifecycle()
    val lyrics by BluetoothLyrics.state.collectAsStateWithLifecycle()

    val tvConnectState = remember { CodaApplication.currentOrNull()?.tvConnect }?.state?.collectAsStateWithLifecycle()?.value
    val tvRemote = remember { CodaApplication.currentOrNull()?.tvRemote }
    val remoteSession = tvRemote?.session?.collectAsStateWithLifecycle()?.value
    val discoveredTvs = tvRemote?.discoveredTvs?.collectAsStateWithLifecycle()?.value.orEmpty()
    if (!tv && tvRemote != null) {
        DisposableEffect(tvRemote) {
            tvRemote.retainDiscovery()
            onDispose { tvRemote.releaseDiscovery() }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection("外部设备") {
            val tvStatus = if (tv) {
                when {
                    tvConnectState == null || !tvConnectState.enabled -> "已关闭"
                    tvConnectState.onlineDeviceIds.isNotEmpty() -> "已连 ${tvConnectState.onlineDeviceIds.size} 台"
                    tvConnectState.running -> "等待连接"
                    else -> "未就绪"
                }
            } else {
                when {
                    remoteSession?.connected == true -> "已连 ${remoteSession.activeTv?.tvName ?: "TV"}"
                    discoveredTvs.isNotEmpty() -> "发现 ${discoveredTvs.size} 台电视"
                    else -> null
                }
            }
            SettingsLine(
                title = "电视互联与遥控",
                value = tvStatus,
                subtitle = if (tv) "局域网持久连接、手机遥控、实时输入与加密同步" else "自动发现客厅 Coda TV，遥控播放并加密同步插件、账号与配置",
                kind = SettingsRowKind.Page,
            ) {
                navigate(SettingsPage.TvConnect)
            }
            if (!tv) {
                SettingsDivider()
                SettingsLine("车载", if (connected) "Android Auto 已连接" else null,
                    subtitle = "上车自动播放、蓝牙车辆与 Android Auto", kind = SettingsRowKind.Page) {
                    navigate(SettingsPage.Vehicle)
                }
                SettingsDivider()
                SettingsLine("蓝牙歌词", if (!loaded) "读取中…" else if (lyrics.enabled) "已开启" else "关闭",
                    subtitle = "歌词内容、显示方式与设备偏好", kind = SettingsRowKind.Page) {
                    navigate(SettingsPage.BluetoothLyrics)
                }
            }
        }
        SystemConnections(tv)
    }
}

@Composable
private fun SystemConnections(tv: Boolean) {
    val devices by PlaybackOutput.devices.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val caps = rememberTvSettingsCapabilities()
    val notify = rememberCodaToast()
    fun open(event: String, launch: () -> Unit) {
        runRequest(launch).onSuccess {
            CodaLogger.event(LogModule.DEVICE, event)
        }.onFailure {
            CodaLogger.event(LogModule.DEVICE, "device.settings.failed", LogLevel.WARN)
            notify("系统暂时无法打开此设置")
        }
    }
    SettingsSection("系统集成") {
        SettingsLine("音频输出", devices.map { it.name }.distinct().joinToString("、"),
            subtitle = "切换输出设备，部分系统仅能打开音量面板", kind = SettingsRowKind.Link) {
            open("device.output.open") { showPlaybackDevices(context) }
        }
        if (caps.canOpenNotifications) {
            SettingsDivider()
            SettingsLine("系统媒体与通知", subtitle = "通过锁屏、通知栏或耳机按键控制播放。点击管理 Coda 通知。",
                kind = SettingsRowKind.Link) {
                open("device.media.open") {
                    context.startActivity(notificationSettingsIntent(context))
                }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 24 && caps.canOpenDefaultApps) {
            SettingsDivider()
            SettingsLine("语音助理", subtitle = "在默认应用中选择助理。兼容的助理可用歌名或歌手搜索并播放。",
                kind = SettingsRowKind.Link) {
                open("device.voice.open") { context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
            }
        }
        if (!tv) {
            SettingsDivider()
            WidgetPinSettings()
        }
    }
}

@Composable
private fun WidgetPinSettings() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    val manager by produceState<AppWidgetManager?>(null, context) {
        if (android.os.Build.VERSION.SDK_INT < 26) return@produceState
        value = withContext(Dispatchers.IO) {
            runRequest { context.getSystemService(AppWidgetManager::class.java)?.takeIf { it.isRequestPinAppWidgetSupported } }
                .getOrNull()
        }
    }
    val host = manager
    if (host == null || android.os.Build.VERSION.SDK_INT < 26) {
        SettingsLine("桌面小组件", subtitle = "长按桌面空白处，在小组件列表中选择 Coda 的紧凑、标准或大型播放器。")
        return
    }
    val menu = rememberCodaMenuState()
    Box {
        SettingsLine("添加桌面小组件", subtitle = "选择尺寸后由系统桌面确认添加", kind = SettingsRowKind.Menu) { menu.open() }
        CodaMenu(menu, "添加桌面小组件") {
            WidgetSize.entries.forEach { size ->
                CodaMenuItem(stringResource(size.label)) {
                    menu.dismiss()
                    scope.launch {
                        val requested = withContext(Dispatchers.IO) {
                            runRequest { host.requestPinAppWidget(ComponentName(context, size.provider), null, null) }
                                .getOrDefault(false)
                        }
                        CodaLogger.event(LogModule.DEVICE, "device.widget.request", if (requested) LogLevel.INFO else LogLevel.WARN)
                        if (!requested) notify("请长按桌面，在小组件列表中选择 Coda")
                    }
                }
            }
        }
    }
}

internal fun AutoPreferences.moveColumn(index: Int, by: Int): AutoPreferences {
    val target = index + by
    if (index !in order.indices || target !in order.indices) return this
    return copy(order = order.toMutableList().apply { add(target, removeAt(index)) })
}

internal fun AutoPreferences.setVisible(id: String, visible: Boolean): AutoPreferences {
    if (id !in order) return this
    val next = if (visible) hidden - id else hidden + id
    return if (order.all(next::contains)) this else copy(hidden = next)
}

@Composable
internal fun AndroidAutoSettingsContent() {
    val context = LocalContext.current
    val connected by AndroidAutoSettings.connected.collectAsStateWithLifecycle()
    val prefs by produceState<Pair<SharedPreferences, AutoPreferences>?>(null, context) {
        value = withContext(Dispatchers.IO) {
            Library(context.applicationContext).preferences.let { it to AndroidAutoSettings.read(it) }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection("Android Auto", footer = "车机请求播放后才会启动音乐。仅在已验证的宿主使用 Coda 媒体服务时显示已连接。") {
            SettingsLine("车载媒体", if (connected) "已连接" else "未连接")
        }
        prefs?.let { (store, initial) ->
            var settings by remember(store) { mutableStateOf(initial) }
            fun save(next: AutoPreferences) {
                settings = next
                AndroidAutoSettings.save(store, next)
            }
            SettingsSection("Android Auto 音质", footer = "媒体连接期间对新加载的音频生效。切换连接不会中断播放，也不会改动全局偏好或下载音质。") {
                SettingsChoice("车载音质", settings.quality, listOf(null) + AudioQualityPolicy.settings,
                    label = { it?.label ?: "跟随全局" }) { save(settings.copy(quality = it)) }
            }
            SettingsSection("车载栏目", footer = "至少保留一个栏目。宿主可能将超出显示上限的栏目折叠，或在重新打开媒体页后才刷新。") {
                val onlyVisible = settings.order.filterNot(settings.hidden::contains).singleOrNull()
                settings.order.forEachIndexed { index, id ->
                    val title = carTabs.first { it.id == id }.title
                    if (index > 0) SettingsDivider()
                    Row(Modifier.fillMaxWidth().padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            SettingsToggle(title, id !in settings.hidden,
                                { save(settings.setVisible(id, it)) }, enabled = id != onlyVisible)
                        }
                        IconButton(onClick = { save(settings.moveColumn(index, -1)) }, enabled = index > 0) {
                            Icon(Icons.Default.KeyboardArrowUp, "上移$title")
                        }
                        IconButton(onClick = { save(settings.moveColumn(index, 1)) }, enabled = index < settings.order.lastIndex) {
                            Icon(Icons.Default.KeyboardArrowDown, "下移$title")
                        }
                    }
                }
            }
        }
        SettingsSection("连接帮助") {
            SettingsLine("准备工作", subtitle = "需使用支持 Android Auto 的手机与车机。停车后，在手机上登录所需平台并确认歌曲可播放。")
            SettingsDivider()
            SettingsLine("连接与使用", subtitle = "使用支持数据传输的 USB 线，或按车机提示完成无线配对。在车机的应用列表中打开 Coda，选择音乐或使用语音搜索。")
            SettingsDivider()
            SettingsLine("找不到 Coda", subtitle = "检查 Android Auto 的启动器自定义列表、应用版本和连接授权。部分地区、车机或安装来源可能不支持显示。")
            SettingsDivider()
            SettingsLine("无法加载或播放", subtitle = "检查手机网络、账号与音源授权，尝试本地或已下载的歌曲。重新连接后仍有问题，可在「日志与诊断」中筛选 Android Auto。")
        }
    }
}
