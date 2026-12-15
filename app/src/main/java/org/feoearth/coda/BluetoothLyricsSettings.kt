// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun BluetoothLyricsSettingsContent() {
    val context = LocalContext.current
    LaunchedEffect(context) { BluetoothLyrics.attach(context.applicationContext) }
    val loaded by BluetoothLyrics.loaded.collectAsStateWithLifecycle()
    val settings by BluetoothLyrics.state.collectAsStateWithLifecycle()
    val device by BluetoothLyrics.route.collectAsStateWithLifecycle()
    val auto by AndroidAutoSettings.connected.collectAsStateWithLifecycle()
    val route = device
    val custom = route?.let { settings.devices[it.key] }
    var editDevice by remember(route?.key, custom != null) { mutableStateOf(custom != null) }
    var confirming by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
        SettingsSection("蓝牙输出", footer = "AVRCP 共享媒体信息，锁屏、通知栏和其他控制器也可能显示歌词。部分设备会截断文字或延迟刷新。") {
            SettingsToggle("蓝牙歌词", settings.enabled, { enabled -> BluetoothLyrics.update { it.copy(enabled = enabled) } },
                enabled = loaded, subtitle = when {
                    !RuntimeSafety.mode.extensions -> PAUSED_SETTING
                    auto -> "Android Auto 已连接，暂停显示蓝牙歌词"
                    else -> "仅在蓝牙音频输出时生效"
                })
            SettingsDivider()
            SettingsLine("当前设备", route?.name ?: "无蓝牙输出", subtitle = when {
                route == null -> "通过蓝牙设备播放音乐后，可为该设备单独设置"
                !route.persistent -> "系统隐藏了设备标识，设备偏好仅在本次连接生效"
                else -> null
            })
            if (loaded && route != null) {
                SettingsDivider()
                SettingsToggle("为此设备单独设置", custom != null, { enabled ->
                    BluetoothLyrics.update { current ->
                        val devices = if (enabled) current.devices + (route.key to current.defaults)
                            else current.devices - route.key
                        current.copy(devices = devices)
                    }
                }, subtitle = if (custom != null) "关闭后恢复默认偏好" else null)
            }
        }
        if (!loaded) return@Column
        if (custom != null) {
            CodaSegmentedControl(listOf("默认偏好", "当前设备"), if (editDevice) 1 else 0, "编辑偏好") {
                editDevice = it == 1
            }
        }
        val target = route?.key?.takeIf { editDevice && custom != null }
        val profile = if (target != null) requireNotNull(custom) else settings.defaults
        // A route change must dismiss the old editor rather than applying a pending
        // slider or text field to the new device.
        key(route?.key, target) {
            LyricProfileSettings(profile, target != null) { change ->
                BluetoothLyrics.update { current ->
                    if (target == null) current.copy(defaults = change(current.defaults)) else {
                        val existing = current.devices[target] ?: return@update current
                        current.copy(devices = current.devices + (target to change(existing)))
                    }
                }
            }
        }
        if (settings.devices.isNotEmpty()) SettingsSection {
            SettingsLine("清除所有设备偏好", icon = SettingsIcons.Remove, accent = true) { confirming = true }
        }
    }
    if (confirming) LiquidGlassAlertDialog(
        onDismissRequest = { confirming = false }, title = "清除设备偏好？",
        message = "所有蓝牙设备将使用默认歌词偏好。",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { confirming = false },
            LiquidDialogAction("清除", LiquidDialogActionRole.Destructive) {
                confirming = false
                BluetoothLyrics.update { it.copy(devices = emptyMap()) }
            },
        ),
    )
}

@Composable
internal fun LyricProfileSettings(
    profile: BluetoothLyricProfile, device: Boolean,
    edit: ((BluetoothLyricProfile) -> BluetoothLyricProfile) -> Unit,
) {
    val visible = !device || profile.enabled
    val timingNote = when (profile.timing) {
        BluetoothLyricTiming.Line -> null
        BluetoothLyricTiming.Smart -> "中日文优先累积，英文按整词显示。缺少可靠的逐词时间戳时显示整行。"
        else -> "缺少可靠的逐词时间戳时显示整行。"
    }
    SettingsSection(if (device) "设备偏好" else "默认偏好", footer = timingNote.takeIf { visible }) {
        if (device) {
            SettingsToggle("允许在此设备显示", profile.enabled, { value -> edit { it.copy(enabled = value) } },
                subtitle = "需开启蓝牙歌词总开关")
            if (visible) SettingsDivider()
        }
        if (!visible) return@SettingsSection
        SettingsChoice("更新模式", profile.timing, BluetoothLyricTiming.entries, label = {
            when (it) {
                BluetoothLyricTiming.Line -> "逐行"
                BluetoothLyricTiming.Smart -> "智能逐词"
                BluetoothLyricTiming.Cumulative -> "逐词累积"
                BluetoothLyricTiming.Independent -> "逐词独立"
            }
        }) { value -> edit { it.copy(timing = value) } }
        SettingsDivider()
        SettingsChoice("歌词内容", profile.content, BluetoothLyricContent.entries, label = {
            when (it) {
                BluetoothLyricContent.Original -> "原文"
                BluetoothLyricContent.Translation -> "翻译"
                BluetoothLyricContent.Romanization -> "罗马音"
                BluetoothLyricContent.OriginalTranslation -> "原文与翻译"
                BluetoothLyricContent.OriginalRomanization -> "原文与罗马音"
                BluetoothLyricContent.OriginalNext -> "当前行与下一行"
            }
        }) { value -> edit { it.copy(content = value) } }
        SettingsDivider()
        SettingsChoice("显示位置", profile.display, BluetoothLyricDisplay.entries, label = {
            when (it) {
                BluetoothLyricDisplay.Title -> "标题"
                BluetoothLyricDisplay.Artist -> "歌手"
                BluetoothLyricDisplay.TitleArtist -> "标题与歌手"
            }
        }) { value -> edit { it.copy(display = value) } }
        SettingsDivider()
        SettingsChoice("间奏显示", profile.interlude, BluetoothLyricInterlude.entries, label = {
            when (it) {
                BluetoothLyricInterlude.Indicator -> "显示间奏提示"
                BluetoothLyricInterlude.PreviousLine -> "保留上一句歌词"
            }
        }) { value -> edit { it.copy(interlude = value) } }
    }
    if (!visible) return

    val width = profile.lengthUnit == BluetoothLyricLengthUnit.Width
    SettingsSection("显示长度", footer = if (width) "汉字计 2 个单位，英文字母计 1 个。实际宽度取决于设备字体。" else null) {
        SettingsChoice("计量方式", profile.lengthUnit, BluetoothLyricLengthUnit.entries,
            label = { if (it == BluetoothLyricLengthUnit.Width) "估算显示宽度" else "字符数" }
        ) { value -> edit { it.copy(lengthUnit = value) } }
        SettingsDivider()
        DisplayLimit("歌曲标题", profile.titleLimit, width) { value -> edit { it.copy(titleLimit = value) } }
        SettingsDivider()
        DisplayLimit("歌手", profile.artistLimit, width) { value -> edit { it.copy(artistLimit = value) } }
        SettingsDivider()
        DisplayLimit("歌词", profile.lyricLimit, width) { value -> edit { it.copy(lyricLimit = value) } }
        SettingsDivider()
        SettingsChoice("超长歌词", profile.overflow, BluetoothLyricOverflow.entries, label = {
            when (it) {
                BluetoothLyricOverflow.Truncate -> "截断"
                BluetoothLyricOverflow.Segments -> "分段显示"
                BluetoothLyricOverflow.Window -> "动态滑动窗口"
            }
        }, subtitle = if (profile.lyricLimit == 0) "设置歌词长度后生效" else null) { value -> edit { it.copy(overflow = value) } }
    }
    SettingsSection("同步", footer = "间隔内只发送最新歌词。") {
        var offset by remember(profile.offsetMs) { mutableIntStateOf(profile.offsetMs) }
        val text = when {
            offset < 0 -> "延后 ${-offset} ms"
            offset > 0 -> "提前 $offset ms"
            else -> "同步"
        }
        SettingsLine("时间偏移", text, trailing = {
            TextButton(onClick = { edit { it.copy(offsetMs = 0) } }, enabled = profile.offsetMs != 0) { Text("重置") }
        })
        val modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        CodaSlider(offset, -5000..5000, "歌词时间偏移", text, { offset = it },
            { value -> edit { it.copy(offsetMs = value) } }, modifier, increment = 100,
            tickLabels = listOf("延后 5 秒", "同步", "提前 5 秒"))
        SettingsDivider()
        var interval by remember(profile.refreshMs) { mutableIntStateOf(profile.refreshMs) }
        SettingsLine("最短刷新间隔", "$interval ms")
        CodaSlider(interval, 250..1000, "最短刷新间隔", "$interval 毫秒", { interval = it },
            { value -> edit { it.copy(refreshMs = value) } }, modifier, increment = 50,
            tickLabels = listOf("250", "500", "750", "1000"))
    }
}

@Composable
private fun DisplayLimit(label: String, limit: Int, width: Boolean, save: (Int) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val unit = if (width) "显示单位" else "字符"
    SettingsLine(label, if (limit == 0) "不限" else "$limit $unit") { editing = true }
    if (!editing) return
    var input by remember(limit) { mutableStateOf(if (limit == 0) "" else limit.toString()) }
    fun limitFromInput() = if (input.isBlank()) 0 else
        input.toIntOrNull()?.takeIf { it in 0..BLUETOOTH_LYRIC_MAX_LIMIT }
    // The button may stay enabled across every edit. Both click and IME must read
    // the live draft, including a last keystroke before the next composition.
    val commit: () -> Unit = {
        limitFromInput()?.let { value ->
            save(value)
            editing = false
        }
    }
    LiquidGlassAlertDialog(scrollContent = true, onDismissRequest = { editing = false }, title = "${label}长度",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { editing = false },
            LiquidDialogAction("完成", enabled = limitFromInput() != null, onClick = commit),
        ),
    ) {
        LiquidDialogTextField(
            value = input, onValueChange = { text -> if (text.length <= 4 && text.all(Char::isDigit)) input = text },
            label = unit, placeholder = "不限",
            supportingText = "输入 1 至 $BLUETOOTH_LYRIC_MAX_LIMIT，留空或输入 0 表示不限。",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit() }),
        )
    }
}
