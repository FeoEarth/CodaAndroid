// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun VehicleSettings() {
    val context = LocalContext.current
    val vehicle = (context.applicationContext as CodaApplication).vehicle
    DisposableEffect(vehicle) {
        vehicle.edit(true)
        onDispose { vehicle.edit(false) }
    }
    val prefs by vehicle.settings.collectAsStateWithLifecycle()
    val signal by vehicle.signal.collectAsStateWithLifecycle()
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        VehicleList(signal, prefs, vehicle)
        AndroidAutoSettingsContent()
    }
}

@Composable
private fun VehicleList(signal: VehicleSignal, prefs: VehicleConfig, vehicle: VehicleCoordinator) {
    val context = LocalContext.current
    val notify = rememberCodaToast()
    var denied by rememberSaveable { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        denied = !it
        vehicle.refresh()
    }
    fun open(intent: Intent) {
        runCatching { context.startActivity(intent) }.onFailure { notify("暂时无法打开系统设置") }
    }
    fun update(key: String, actions: VehicleActions?) {
        val vehicles = if (actions == null) prefs.vehicles - key else prefs.vehicles + (key to actions)
        vehicle.change(prefs.copy(vehicles = vehicles))
    }
    SettingsSection("已配对设备", footer = "只选择自己的汽车。设备类型由蓝牙系统报告。只有 A2DP 媒体连接与输出一致时才会触发，通话连接不会触发。") {
        when (signal.status) {
            BluetoothStatus.Checking -> SettingsLine("正在读取设备…")
            BluetoothStatus.Unsupported -> SettingsLine("此设备不支持蓝牙")
            BluetoothStatus.Permission -> SettingsLine(if (denied) "打开应用权限" else "允许访问已配对设备",
                subtitle = "需要附近设备权限以识别车辆，不扫描或配对新设备。", kind = SettingsRowKind.Link) {
                if (!denied && Build.VERSION.SDK_INT >= 31) request.launch(Manifest.permission.BLUETOOTH_CONNECT)
                else open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
            }
            BluetoothStatus.Off -> SettingsLine("打开蓝牙", kind = SettingsRowKind.Link) {
                open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            BluetoothStatus.Unavailable -> SettingsLine("无法读取设备，点按重试") { vehicle.refresh() }
            BluetoothStatus.Ready -> {
                if (signal.devices.isEmpty()) SettingsLine("暂无已配对设备", kind = SettingsRowKind.Link) {
                    open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                }
                signal.devices.forEachIndexed { index, device ->
                    if (index > 0) SettingsDivider()
                    val label = when (device.key) {
                        signal.route -> "当前媒体输出"
                        in signal.media -> "媒体已连接"
                        else -> "未连接媒体"
                    }
                    SettingsToggle(device.name, device.key in prefs.vehicles, {
                        update(device.key, if (it) VehicleActions() else null)
                    }, subtitle = "${device.kind.label} · $label")
                }
            }
        }
        if (signal.status != BluetoothStatus.Ready && prefs.vehicles.isNotEmpty()) {
            SettingsDivider()
            SettingsLine("清除车辆授权", "${prefs.vehicles.size} 辆") {
                vehicle.change(prefs.copy(vehicles = emptyMap()))
            }
        }
    }
    signal.devices.forEach { device ->
        val actions = prefs.vehicles[device.key] ?: return@forEach
        VehicleOptions(device.name, actions) { update(device.key, it) }
    }
}

@Composable
internal fun VehicleOptions(name: String, actions: VehicleActions, change: (VehicleActions) -> Unit) {
    SettingsSection(name, footer = "Android Auto 优先。主动暂停、通话或其他音频占用时跳过自动播放。系统限制后台播放时，短时间内主动返回 Coda 可继续播放。自动播放期间丢失车载输出会暂停。") {
        SettingsToggle("上车自动播放", actions.resume, { change(actions.copy(resume = it)) },
            subtitle = if (!RuntimeSafety.mode.extensions) PAUSED_SETTING else null)
        SettingsDivider()
        SettingsToggle("断开后暂停播放", actions.pause, { change(actions.copy(pause = it)) })
    }
}
