// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RuntimeModeSettings() {
    val context = LocalContext.current
    val tv = LocalTvEnvironment.current
    val caps = rememberTvSettingsCapabilities()
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    val active = RuntimeSafety.mode
    var selected by remember { mutableStateOf(RuntimeSafety.next.mode) }
    var saving by remember { mutableStateOf(false) }
    val pending = selected != active
    val help = if (pending) "需要完全重启应用。请先结束播放，待下载完成后，在系统应用信息中强行停止 Coda，再重新打开。选择当前模式可撤销。"
        else "切换需完全重启应用。暂停期间仍可修改设置，恢复后按新设置运行。选择正常模式并重启即可退出。图形模式简化渲染，完整模式另暂停扩展和后台任务。"
    SettingsSection("安全模式", footer = help) {
        SettingsLine("当前运行模式", active.title,
            subtitle = if (active.simpleGraphics) "已暂停 ${active.paused.joinToString("、")}" else "正在使用已保存的设置")
        SettingsDivider()
        SettingsChoice("下次启动", selected, RuntimeMode.entries, { it.title },
            subtitle = if (selected.simpleGraphics) "将暂停 ${selected.paused.joinToString("、")}" else null) { mode ->
            if (!saving && mode != selected) {
                saving = true
                scope.launch {
                    val saved = withContext(Dispatchers.IO) {
                        RuntimeSafety.schedule(context, ModeChoice(mode, ModeReason.Diagnostics))
                    }
                    saving = false
                    if (saved) selected = mode
                    notify(when {
                        !saved -> "未能保存运行模式，请重试"
                        mode == active -> "已撤销切换"
                        else -> "已保存，完全重启应用后生效"
                    })
                }
            }
        }
        if (pending && (!tv.active || caps.canOpenAppDetails)) {
            SettingsDivider()
            SettingsLine("打开系统应用信息", accent = true) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
                }.onFailure { notify("请在系统设置中打开 Coda 的应用信息") }
            }
        }
    }
}
