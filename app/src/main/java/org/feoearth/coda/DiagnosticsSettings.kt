// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val shortTime = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.ROOT)
private val preciseTime = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss.SSS", Locale.ROOT)
internal fun logTime(ms: Long, precise: Boolean = true): String =
    (if (precise) preciseTime else shortTime).format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

internal fun logSize(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.2f MiB", bytes / (1024.0 * 1024.0))
}

internal val LogMode.title get() = when (this) {
    LogMode.OFF -> "关闭"
    LogMode.ERRORS -> "仅异常"
    LogMode.STANDARD -> "标准（默认）"
    LogMode.DETAILED -> "详细诊断"
}

internal val LogModule.title get() = when (this) {
    LogModule.APP -> "应用启动"
    LogModule.PLAYBACK -> "播放"
    LogModule.SOURCE -> "音源"
    LogModule.PLUGIN -> "插件"
    LogModule.NETWORK -> "网络"
    LogModule.QUICKJS -> "QuickJS"
    LogModule.IPC -> "进程通信"
    LogModule.DOWNLOAD -> "下载"
    LogModule.CACHE -> "缓存"
    LogModule.LYRICS -> "歌词"
    LogModule.UI -> "界面"
    LogModule.GPU -> "GPU"
    LogModule.ACCOUNT -> "账号"
    LogModule.SYNC -> "同步"
    LogModule.LIBRARY -> "音乐库"
    LogModule.MEDIA -> "系统媒体"
    LogModule.AUTO -> "Android Auto"
    LogModule.BLUETOOTH -> "蓝牙"
    LogModule.DEVICE -> "设备连接"
    LogModule.TV -> "电视与互联"
    LogModule.PERFORMANCE -> "性能"
    LogModule.CRASH -> "崩溃与退出"
}

private val logDestinations = SettingsPage.entries.filter { it.parent == SettingsPage.Diagnostics }

@Composable
internal fun DiagnosticsSettings(modifier: Modifier, inset: Dp, bottom: Dp, navigate: (SettingsPage) -> Unit) {
    val config by CodaLogger.config.collectAsStateWithLifecycle()
    val ready by produceState(false) { CodaLogger.awaitReady(); value = true }
    val exporter = rememberLogExporter(LogFilter())
    val tv = LocalTvEnvironment.current
    val caps = rememberTvSettingsCapabilities()
    val coordinator = remember { CodaApplication.currentOrNull()?.tvConnect }
    val connectRuntime = coordinator?.state?.collectAsStateWithLifecycle()?.value
    var confirmClear by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var showLanExport by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()

    SettingsList(modifier, inset, bottom) {
        if (tv.active) {
            item("tv-health") {
                SettingsSection(
                    "电视运行健康概览",
                    footer = "电视端通常无系统文件选择器，推荐通过已配对的手机 Coda 或浏览器「电视管理 → 诊断日志」安全拉取脱敏诊断包（需电视端确认）。",
                ) {
                    SettingsLine(
                        "运行形态与渲染档位",
                        value = if (tv.lowEndTv) "轻量 TV" else "标准 TV",
                        subtitle = "图形上限：${tv.glassCap?.title ?: "自动"} · 安全模式：${RuntimeSafety.mode.title}",
                    )
                    SettingsDivider()
                    SettingsLine(
                        "电视互联服务",
                        value = when {
                            connectRuntime == null || !connectRuntime.enabled -> "已关闭"
                            connectRuntime.onlineDeviceIds.isNotEmpty() -> "在线 ${connectRuntime.onlineDeviceIds.size} 台"
                            connectRuntime.running -> "等待连接"
                            else -> "未就绪"
                        },
                        subtitle = connectRuntime?.takeIf { it.running }?.let { "端口 ${it.port} · 可从手机/浏览器查看与导出脱敏日志" }
                            ?: "开启电视互联后即可免线导出诊断日志",
                        kind = SettingsRowKind.Page,
                    ) { showLanExport = true }
                    SettingsDivider()
                    SettingsLine(
                        if (config.mode == LogMode.DETAILED) "已开启详细诊断（点击恢复标准）" else "一键开启 15 分钟详细诊断",
                        icon = SettingsIcons.Diagnostics,
                        accent = true,
                        enabled = ready,
                    ) {
                        if (config.mode == LogMode.DETAILED) {
                            CodaLogger.setMode(LogMode.STANDARD)
                            notify("已恢复标准记录模式")
                        } else {
                            CodaLogger.setMode(LogMode.DETAILED, minutes = 15)
                            notify("已开启详细诊断，15 分钟后自动恢复")
                        }
                    }
                }
            }
        }
        item("recording") {
            SettingsSection("记录", footer = "日志脱敏后仅保存在本机，不会自动上传。关闭记录仍可查看和导出已有日志，不影响音乐平台的播放历史。") {
                if (ready) RecordingPreferences(config) else SettingsLine("记录模式", "读取中…")
            }
        }
        item("runtime-safety") { RuntimeModeSettings() }
        item("views") {
            SettingsSection("查看日志") {
                logDestinations.forEachIndexed { index, page ->
                    if (index > 0) SettingsDivider()
                    SettingsLine(page.title, kind = SettingsRowKind.Page) { navigate(page) }
                }
            }
        }
        item("export") {
            SettingsSection(
                footer = if (tv.active) "ZIP 诊断包额外附带脱敏运行环境、网络摘要与播放性能快照。分享前请检查内容。"
                else "可在日志列表中按条件导出。文件将保存在你选择的位置，分享前请检查内容。",
            ) {
                if (tv.active) {
                    SettingsLine(
                        "手机 / 浏览器局域网导出（推荐）",
                        value = connectRuntime?.takeIf { it.running }?.let { "端口 ${it.port}" },
                        subtitle = "扫码或在已配对的手机 Coda / 浏览器下载完整脱敏诊断包（需本机确认授权）",
                        icon = TvIcons.Wifi,
                        accent = true,
                        enabled = coordinator != null,
                        kind = SettingsRowKind.Page,
                    ) { showLanExport = true }
                    if (caps.canCreateDocument) {
                        SettingsDivider(withIcon = true)
                        ExportLogLine(exporter, "导出全部日志到本机目录", enabled = !clearing)
                    }
                } else {
                    ExportLogLine(exporter, "导出全部日志", enabled = !clearing)
                }
            }
        }
        item("storage") {
            if (ready) SettingsSection("存储管理", footer = "记录开启时按时间和容量滚动清理，降低上限后超出范围的旧记录可能被删除。") {
                LogUsageLine(config)
                SettingsDivider()
                LogLimits(config)
                SettingsDivider()
                SettingsLine(if (clearing) "正在清除…" else "清除日志", icon = SettingsIcons.Remove,
                    enabled = !clearing && !exporter.busy, accent = true) { confirmClear = true }
            }
        }
    }
    if (showLanExport && coordinator != null) {
        TvConnectPairingDialog(coordinator = coordinator, onDismiss = { showLanExport = false })
    }
    if (confirmClear) LiquidGlassAlertDialog(
        onDismissRequest = { confirmClear = false }, title = "清除日志？",
        message = "本机日志与待写入记录将被清除。已导出的文件不受影响。",
        actions = listOf(
            LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { confirmClear = false },
            LiquidDialogAction("清除", LiquidDialogActionRole.Destructive) {
                confirmClear = false
                clearing = true
                scope.launch {
                    val result = runRequest { CodaLogger.clear() }
                    clearing = false
                    notify(if (result.isSuccess) "已清除日志" else "日志未能完全清除")
                }
            },
        ),
    )
}

@Composable
private fun RecordingPreferences(config: LogConfig) {
    SettingsChoice("记录模式", config.mode, LogMode.entries, { it.title }, subtitle = when (config.mode) {
        LogMode.OFF -> "已停止记录"
        LogMode.ERRORS -> "仅记录异常与故障信息"
        LogMode.STANDARD -> "记录关键事件、异常与采样性能数据"
        LogMode.DETAILED -> "增加调试信息，建议仅在排查问题时开启"
    }) { mode ->
        if (mode != config.mode) CodaLogger.setMode(mode, minutes = if (mode == LogMode.DETAILED) 15 else 0)
    }
    if (config.mode == LogMode.DETAILED) {
        SettingsDivider()
        val menu = rememberCodaMenuState()
        val timed = config.untilMs > 0L
        Box {
            SettingsLine("定时恢复", if (timed) logTime(config.untilMs, precise = false) else "不自动恢复",
                subtitle = if (timed) "到期后恢复为「${config.previous.title}」" else "保持详细诊断，直到手动切换",
                kind = SettingsRowKind.Menu) { menu.open() }
            CodaMenu(menu, "定时恢复") {
                for (minutes in listOf(5, 15, 30, 60, 120, 0)) {
                    CodaMenuItem(if (minutes == 0) "不自动恢复" else "$minutes 分钟后") {
                        menu.dismiss()
                        CodaLogger.setMode(LogMode.DETAILED, minutes)
                    }
                }
            }
        }
    }
}

@Composable
private fun LogUsageLine(config: LogConfig) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val usage by produceState<LogUsage?>(null, lifecycle, config) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            CodaLogger.revision.collect {
                value = runRequest { CodaLogger.usage() }.getOrNull()
                // Conflate batched writes while visible. A quiet logger needs no periodic reads.
                delay(1_500)
            }
        }
    }
    val data = usage
    SettingsLine("日志占用", data?.let { logSize(it.diskBytes) } ?: "—",
        subtitle = data?.let { "缓冲 ${logSize(it.bufferBytes)} · 已丢弃 ${it.dropped} 条" })
}

@Composable
private fun LogLimits(config: LogConfig) {
    fun limits(days: Int = config.retentionDays, disk: Int = config.diskMiB, buffer: Int = config.bufferKiB) {
        CodaLogger.setLimits(days, disk, buffer)
    }
    SettingsChoice("保留时间", config.retentionDays, listOf(1, 3, 7, 14, 30, 60, 90), { "$it 天" }) {
        limits(days = it)
    }
    SettingsDivider()
    SettingsChoice("磁盘上限", config.diskMiB, listOf(1, 5, 10, 20, 50, 100, 128), { "$it MiB" }) {
        limits(disk = it)
    }
    SettingsDivider()
    SettingsChoice("缓冲上限", config.bufferKiB, listOf(64, 128, 256, 512, 1024, 2048, 4096),
        { if (it >= 1024) "${it / 1024} MiB" else "$it KiB" }) {
        limits(buffer = it)
    }
}

internal class LogExporter(val busy: Boolean, val launch: (LogFormat) -> Unit)

internal val LogFormat.mime get() = when (this) {
    LogFormat.TXT -> "text/plain"
    LogFormat.JSONL -> "application/x-ndjson"
    LogFormat.ZIP -> "application/zip"
}

internal val LogFormat.extension get() = when (this) {
    LogFormat.TXT -> "txt"
    LogFormat.JSONL -> "jsonl"
    LogFormat.ZIP -> "zip"
}

// A document picker can outlive the original composition. Never widen an interrupted
// filtered export to all logs if the original selection cannot be recovered.
private val exportFilterSaver = listSaver<LogFilter?, Any>(
    save = { item ->
        if (item == null) emptyList() else listOf(
            item.query, item.module?.name.orEmpty(), item.level?.name.orEmpty(), item.traceId.orEmpty(),
            item.sinceMs, item.untilMs, item.errorsOnly, item.performanceOnly, item.pluginId.orEmpty(),
        )
    },
    restore = { saved ->
        runRequest {
            LogFilter(
                query = saved[0] as String,
                module = (saved[1] as String).takeIf { it.isNotEmpty() }?.let { LogModule.valueOf(it) },
                level = (saved[2] as String).takeIf { it.isNotEmpty() }?.let { LogLevel.valueOf(it) },
                traceId = (saved[3] as String).takeIf { it.isNotEmpty() },
                sinceMs = saved[4] as Long, untilMs = saved[5] as Long,
                errorsOnly = saved[6] as Boolean, performanceOnly = saved[7] as Boolean,
                pluginId = (saved[8] as String).takeIf { it.isNotEmpty() },
            )
        }.getOrNull()
    },
)

/** Register outside lazy items. The document provider may return after a size change or recreation. */
@Composable
internal fun rememberLogExporter(filter: LogFilter): LogExporter {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val notify = rememberCodaToast()
    var busy by remember { mutableStateOf(false) }
    var pending by rememberSaveable(stateSaver = exportFilterSaver) { mutableStateOf<LogFilter?>(null) }

    @Composable
    fun picker(format: LogFormat) =
        rememberLauncherForActivityResult(remember(format) { ActivityResultContracts.CreateDocument(format.mime) }) { uri ->
            val selected = pending
            pending = null
            if (uri != null && selected == null) notify("导出条件已失效，请重试")
            if (uri != null && selected != null && !busy) {
                busy = true
                scope.launch {
                    val result = withContext(Dispatchers.IO + NonCancellable) {
                        runRequest {
                            checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).buffered().use { output ->
                                CodaLogger.export(format, output, selected)
                            }
                        }
                    }
                    busy = false
                    notify(result.fold({ "已导出 $it 条日志" }, { "无法保存，请检查可用空间与文件权限" }))
                }
            }
        }
    val txt = picker(LogFormat.TXT)
    val json = picker(LogFormat.JSONL)
    val zip = picker(LogFormat.ZIP)
    return LogExporter(busy || pending != null) { format ->
        val now = System.currentTimeMillis()
        pending = filter.copy(untilMs = minOf(filter.untilMs, now))
        val launcher = when (format) {
            LogFormat.TXT -> txt
            LogFormat.JSONL -> json
            LogFormat.ZIP -> zip
        }
        runRequest { launcher.launch("Coda-$now.${format.name.lowercase(Locale.ROOT)}") }
            .onFailure {
                pending = null
                notify("无法打开系统文件选择器")
            }
    }
}

@Composable
internal fun ExportLogLine(exporter: LogExporter, label: String, enabled: Boolean = true) {
    val menu = rememberCodaMenuState()
    Box {
        SettingsLine(if (exporter.busy) "正在导出…" else label, icon = SettingsIcons.Document, accent = true,
            enabled = enabled && !exporter.busy, kind = SettingsRowKind.Menu) { menu.open() }
        CodaMenu(menu, label) {
            LogFormat.entries.forEach { format ->
                CodaMenuItem(format.name) {
                    menu.dismiss()
                    exporter.launch(format)
                }
            }
        }
    }
}

/** Keep clipboard transactions small even when copying a page of long crash records. */
@Composable
internal fun rememberLogCopy(): (String) -> Unit {
    val context = LocalContext.current
    val notify = rememberCodaToast()
    return remember(context, notify) {
        { text ->
            if (text.length > 64 * 1024) notify("内容过长，请导出文件")
            else {
                val result = runRequest {
                    val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
                    val clip = ClipData.newPlainText("Coda 诊断", text)
                    if (android.os.Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    clipboard.setPrimaryClip(clip)
                }
                notify(if (result.isSuccess) "已复制" else "剪贴板不可用")
            }
        }
    }
}
