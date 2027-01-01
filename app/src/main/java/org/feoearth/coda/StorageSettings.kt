// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class StorageCapacity(val total: Long, val available: Long) {
    val used: Long = total.coerceAtLeast(0) - available.coerceIn(0, total.coerceAtLeast(0))

    fun fractions(appBytes: Long): List<Float> {
        if (total <= 0) return listOf(0f, 0f, 1f)
        val app = appBytes.coerceIn(0, used)
        return listOf(app, used - app, total - used).map { (it.toDouble() / total).toFloat() }
    }
}

private enum class ClearCacheKind(val title: String, val message: String) {
    Music("歌曲缓存", "清除在线播放产生的音频与汽水解密缓存，不影响已下载的离线歌曲。"),
    Images("封面缓存", "清除静态和动态封面缓存，不影响已下载歌曲的离线封面。"),
    Lyrics("歌词缓存", "清除在线匹配的歌词缓存，不影响已下载歌曲的离线歌词与手动导入的歌词。"),
    Temp("其他临时缓存", "清除过期的临时文件，最近 10 分钟内的活跃文件会保留。"),
}

// Serialize scans with changes so an older scan cannot overwrite a completed cleanup.
private val storageIo = Dispatchers.IO.limitedParallelism(1)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StorageSettingsSection(openDownloads: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloadManager = remember(context) { DownloadManager.obtain(context) }
    val downloadSettings by downloadManager.settings.collectAsStateWithLifecycle()

    var usage by remember { mutableStateOf<StorageUsageSnapshot?>(null) }
    var clearingKind by remember { mutableStateOf<ClearCacheKind?>(null) }
    var pendingClear by remember { mutableStateOf<ClearCacheKind?>(null) }
    var cacheError by remember { mutableStateOf<String?>(null) }
    val showLimits = rememberCodaMenuState()
    val showDownloadQuality = rememberCodaMenuState()
    val showConcurrency = rememberCodaMenuState()

    var audioCacheEnabled by remember(context) { mutableStateOf(CacheCoordinator.isAudioCacheEnabled(context)) }
    var limitMb by remember(context) { mutableIntStateOf(CacheCoordinator.audioCacheLimitMegabytes(context)) }

    LaunchedEffect(context) { usage = withContext(storageIo) { CacheCoordinator.measureUsage(context) } }
    fun size(bytes: Long?): String = bytes?.let { Formatter.formatShortFileSize(context, it) } ?: "—"

    val tv = LocalTvEnvironment.current.active
    SettingsSection("存储空间") {
        val snapshot = usage
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxWidth().tvReadableBlock().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (snapshot == null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("正在计算存储空间…", color = colors.onSurfaceVariant, fontSize = 13.sp)
                }
            } else if (snapshot.capacity.total > 0) {
                val caption = "已用 ${size(snapshot.capacity.used)}，共 ${size(snapshot.capacity.total)}"
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        "本机存储",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp),
                    )
                    Text(caption, color = colors.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.align(Alignment.CenterVertically))
                }
                StorageCapacityBar(snapshot.capacity.fractions(snapshot.appBytes), caption)
            } else {
                Text("暂时无法读取设备容量", color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
        }
        SettingsDivider()
        SettingsLine(
            if (snapshot?.packageBytes == null) "已统计的 Coda 占用" else "Coda 占用",
            size(snapshot?.appBytes),
            icon = SettingsIcons.Storage,
        )
        SettingsDivider(withIcon = true)
        SettingsLine(
            title = "已下载",
            value = size(snapshot?.totalDownloads),
            subtitle = snapshot?.offlineMetadata?.takeIf { it > 0L }?.let { "含离线封面与歌词 ${size(it)}" },
            icon = PlayerIcons.Downloads,
            kind = SettingsRowKind.Page,
            action = openDownloads,
        )
    }
    Spacer(Modifier.height(24.dp))
    SettingsSection("下载", footer = if (!RuntimeSafety.mode.extensions) "后台下载在$PAUSED_SETTING，退出完整安全模式后生效。" else "跟随播放音质时，下载会使用当前网络的播放音质设置。") {
        Box {
            SettingsLine(
                title = "默认下载音质",
                value = downloadSettings.preference.label,
                subtitle = "指定的音质不可用时不会自动降低音质",
                kind = SettingsRowKind.Menu,
                action = { showDownloadQuality.open() },
            )
            CodaMenu(showDownloadQuality, "默认下载音质", width = 200.dp) {
                CodaMenuItem("跟随播放音质", selected = downloadSettings.preference.followPlayback) {
                    showDownloadQuality.dismiss()
                    downloadManager.followPlaybackQuality()
                }
                CodaMenuItem("总是最高", selected = !downloadSettings.preference.followPlayback && downloadSettings.preference.alwaysHighest) {
                    showDownloadQuality.dismiss()
                    downloadManager.updateDefaultQuality(downloadSettings.preference.quality, alwaysHighest = true)
                }
                CodaMenuDivider()
                AudioQualityPolicy.settings.reversed().forEach { tier ->
                    CodaMenuItem(
                        tier.label,
                        selected = !downloadSettings.preference.followPlayback && !downloadSettings.preference.alwaysHighest &&
                            downloadSettings.preference.quality.preferenceGroup == tier.preferenceGroup,
                    ) {
                        showDownloadQuality.dismiss()
                        downloadManager.updateDefaultQuality(tier, alwaysHighest = false)
                    }
                }
            }
        }
        if (!tv) {
            SettingsDivider()
            SettingsToggle("允许移动网络下载", downloadSettings.allowMetered, downloadManager::updateAllowMetered)
        }
        SettingsDivider()
        Box {
            SettingsLine("同时下载数", "${downloadSettings.maxConcurrency} 首", kind = SettingsRowKind.Menu, action = { showConcurrency.open() })
            CodaMenu(showConcurrency, "同时下载数", width = 160.dp) {
                for (count in 1..4) {
                    CodaMenuItem("$count 首", selected = downloadSettings.maxConcurrency == count) {
                        showConcurrency.dismiss()
                        downloadManager.updateMaxConcurrency(count)
                    }
                }
            }
        }
        if (!tv && android.os.Build.VERSION.SDK_INT >= 36) {
            var liveUpdatesEnabled by remember(context) { mutableStateOf(false) }
            LifecycleResumeEffect(context) {
                liveUpdatesEnabled = DownloadNotificationManager.canPostLiveUpdates(context)
                onPauseOrDispose { }
            }
            SettingsDivider()
            SettingsLine(
                title = "实时下载通知",
                value = if (liveUpdatesEnabled) "已开启" else "前往开启",
                subtitle = "允许系统在状态栏与锁屏实时展示下载进度",
                action = {
                    DownloadNotificationManager.createPromotionSettingsIntent(context)?.let { intent ->
                        runCatching { context.startActivity(intent) }
                    }
                },
            )
        }
    }
    Spacer(Modifier.height(24.dp))
    DownloadDestinationSection(downloadManager)
    Spacer(Modifier.height(24.dp))
    SettingsSection("缓存", footer = "清除缓存不影响已下载的歌曲、封面和歌词。") {
        val snapshot = usage
        SettingsToggle("缓存在线歌曲", audioCacheEnabled, { enabled ->
            audioCacheEnabled = enabled
            scope.launch {
                withContext(NonCancellable + storageIo) { CacheCoordinator.setAudioCacheEnabled(context, enabled) }
                usage = withContext(storageIo) { CacheCoordinator.measureUsage(context) }
            }
        }, subtitle = "边听边缓存在线歌曲，离线时自动回退可用缓存")
        if (audioCacheEnabled) {
            SettingsDivider()
            Box {
                val autoLabel = snapshot?.automaticLimitBytes?.takeIf { it > 0L }?.let { "自动（${size(it)}）" } ?: "自动"
                SettingsLine(
                    "歌曲缓存上限",
                    if (limitMb == 0) autoLabel else size(limitMb.toLong() * 1_000_000L),
                    kind = SettingsRowKind.Menu,
                    action = { showLimits.open() },
                )
                CodaMenu(showLimits, "歌曲缓存上限", width = 210.dp) {
                    val choices = (listOf(0, 500, 1000, 2000, 5000, 10_000) + limitMb).distinct().sorted()
                    choices.forEach { value ->
                        CodaMenuItem(
                            if (value == 0) autoLabel else size(value.toLong() * 1_000_000L),
                            selected = value == limitMb,
                        ) {
                            limitMb = value
                            showLimits.dismiss()
                            scope.launch {
                                withContext(NonCancellable + storageIo) { CacheCoordinator.setAudioCacheLimitMegabytes(context, value) }
                                usage = withContext(storageIo) { CacheCoordinator.measureUsage(context) }
                            }
                        }
                    }
                }
            }
        }
        SettingsDivider()
        CacheCategoryRow(
            title = "歌曲缓存",
            bytes = snapshot?.totalMusicCache,
            subtitle = snapshot?.qishuiCache?.takeIf { it > 0L }?.let { "含汽水缓存 ${size(it)}" },
            icon = PlayerIcons.Note,
            clearing = clearingKind == ClearCacheKind.Music,
            busy = clearingKind != null,
            formatSize = ::size,
            onClear = { pendingClear = ClearCacheKind.Music },
        )
        SettingsDivider(withIcon = true)
        CacheCategoryRow(
            title = "封面缓存",
            bytes = snapshot?.imageCache,
            subtitle = "含动态封面，清除后将在需要时重新加载",
            icon = SettingsIcons.Image,
            clearing = clearingKind == ClearCacheKind.Images,
            busy = clearingKind != null,
            formatSize = ::size,
            onClear = { pendingClear = ClearCacheKind.Images },
        )
        SettingsDivider(withIcon = true)
        CacheCategoryRow(
            title = "歌词缓存",
            bytes = snapshot?.lyricCache,
            subtitle = "仅清除在线匹配缓存，保留导入与离线歌词",
            icon = PlayerIcons.Lyrics,
            clearing = clearingKind == ClearCacheKind.Lyrics,
            busy = clearingKind != null,
            formatSize = ::size,
            onClear = { pendingClear = ClearCacheKind.Lyrics },
        )
        SettingsDivider(withIcon = true)
        CacheCategoryRow(
            title = "其他临时缓存",
            bytes = snapshot?.otherCache,
            subtitle = null,
            icon = PlayerIcons.Folder,
            clearing = clearingKind == ClearCacheKind.Temp,
            busy = clearingKind != null,
            formatSize = ::size,
            onClear = { pendingClear = ClearCacheKind.Temp },
        )
        cacheError?.let { err ->
            Text(err, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
    }

    pendingClear?.let { kind ->
        LiquidGlassAlertDialog(
            onDismissRequest = { pendingClear = null },
            title = "清除${kind.title}？",
            message = kind.message,
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { pendingClear = null },
                LiquidDialogAction("清除", LiquidDialogActionRole.Destructive) {
                    pendingClear = null
                    clearingKind = kind
                    cacheError = null
                    scope.launch {
                        val ok = withContext(storageIo) {
                            when (kind) {
                                ClearCacheKind.Music -> { CacheCoordinator.clearMusicCache(context); true }
                                ClearCacheKind.Images -> CacheCoordinator.clearImageCache(context)
                                ClearCacheKind.Lyrics -> { CacheCoordinator.clearLyricCache(context); true }
                                ClearCacheKind.Temp -> { CacheCoordinator.clearTemporaryCache(context); true }
                            }
                        }
                        if (!ok) cacheError = "清理${kind.title}失败"
                        usage = withContext(storageIo) { CacheCoordinator.measureUsage(context) }
                        clearingKind = null
                    }
                },
            ),
        )
    }
}

@Composable
private fun CacheCategoryRow(
    title: String,
    bytes: Long?,
    subtitle: String?,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    clearing: Boolean,
    busy: Boolean,
    formatSize: (Long?) -> String,
    onClear: () -> Unit,
) {
    SettingsLine(
        title = title,
        value = formatSize(bytes),
        subtitle = subtitle,
        icon = icon,
        trailing = {
            if (clearing) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            else TextButton(
                onClick = onClear,
                enabled = !busy && (bytes ?: 0L) > 0L,
                modifier = Modifier.defaultMinSize(minWidth = 48.dp),
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) { Text("删除", fontSize = 14.sp) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StorageCapacityBar(fractions: List<Float>, caption: String) {
    val colors = MaterialTheme.colorScheme
    val barColors = listOf(CodaRed, colors.onSurface.copy(alpha = .36f), colors.onSurface.copy(alpha = .06f))
    val background = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
    val shape = RoundedCornerShape(4.dp)
    Canvas(
        Modifier.fillMaxWidth().height(18.dp).clip(shape)
            .border(.5.dp, colors.onSurface.copy(alpha = .08f), shape)
            .semantics { contentDescription = "设备存储占用，$caption" },
    ) {
        var x = 0f
        fractions.forEachIndexed { index, fraction ->
            val width = (fraction * size.width).coerceAtMost(size.width - x)
            if (width > 0f) {
                drawRect(barColors[index], topLeft = Offset(x, 0f), size = Size(width, size.height))
                x += width
                if (x < size.width && index < fractions.lastIndex) {
                    val gap = minOf(.8.dp.toPx(), width / 2)
                    drawRect(background, topLeft = Offset(x - gap, 0f), size = Size(gap, size.height))
                }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        StorageLegend("Coda", barColors[0])
        StorageLegend("其他已用", barColors[1])
        StorageLegend("可用", colors.onSurface.copy(alpha = .14f))
    }
}

@Composable
private fun StorageLegend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(7.dp).background(color, CircleShape))
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
    }
}

@Composable
private fun DownloadDestinationSection(manager: DownloadManager) {
    val context = LocalContext.current
    val destinations = remember(context) { DownloadDestinations.obtain(context) }
    val location by destinations.location.collectAsStateWithLifecycle()
    val options by destinations.options.collectAsStateWithLifecycle()
    val status by destinations.status.collectAsStateWithLifecycle()
    val menu = rememberCodaMenuState()
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    var copying by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    fun select(next: DownloadLocation) {
        scope.launch { destinations.select(next) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) select(DownloadLocation(uri.toString()))
    }
    fun pick(music: Boolean) = runWithRecoverableUiFailure("无法打开文件夹选择器", {
        val initial = if (music) android.provider.DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:Music",
        ) else location.tree
        picker.launch(initial)
    }, toast)
    val directMusic = android.os.Build.VERSION.SDK_INT >= 29
    val label = when {
        location.privateOnly -> "仅应用私有目录"
        location.systemMusic -> "Music/Coda"
        else -> location.folderName.ifBlank { "自选文件夹" }
    }
    val footer = if (location.privateOnly) "离线歌曲保存在应用内。选择外部位置可额外保存允许导出的普通音频。"
        else "保留应用内播放副本，另存允许导出的普通音频。切换目录或删除下载不会删除外部文件。已有副本保留原名。"
    val caps = rememberTvSettingsCapabilities()
    SettingsSection("下载位置", footer = footer) {
        Box {
            SettingsLine("保存到", label, icon = PlayerIcons.Folder, enabled = !copying,
                kind = SettingsRowKind.Menu, action = { menu.open() })
            CodaMenu(menu, "下载位置", width = 260.dp) {
                CodaMenuItem("仅应用私有目录", selected = location.privateOnly) {
                    menu.dismiss()
                    select(DownloadLocation(""))
                }
                if (directMusic || !caps.tvActive || caps.canOpenDocumentTree) {
                    CodaMenuItem("系统音乐目录", selected = location.systemMusic,
                        subtitle = if (directMusic) "Music/Coda" else "请选择 Music 文件夹并授权") {
                        menu.dismiss()
                        if (directMusic) select(DownloadLocation("music")) else pick(music = true)
                    }
                }
                if (!caps.tvActive || caps.canOpenDocumentTree) {
                    CodaMenuItem("选择文件夹…", selected = location.tree != null, subtitle = "支持 SD 卡") {
                        menu.dismiss()
                        pick(music = false)
                    }
                }
            }
        }
        if (!location.privateOnly) {
            SettingsDivider()
            SettingsLine("文件名预览", subtitle = options.baseName(Track("preview", "歌曲名称", "歌手", "专辑")) + ".flac")
            SettingsDivider()
            SettingsToggle("歌曲名称", options.title, { destinations.configure { from -> from.copy(title = it) } }, enabled = !copying)
            SettingsDivider()
            SettingsToggle("歌手", options.artist, { destinations.configure { from -> from.copy(artist = it) } }, enabled = !copying)
            SettingsDivider()
            SettingsToggle("专辑", options.album, { destinations.configure { from -> from.copy(album = it) } }, enabled = !copying)
            val where = if (location.systemMusic) "Download/Coda" else "音频所在目录"
            SettingsDivider()
            SettingsToggle("另存封面", options.artwork, { destinations.configure { from -> from.copy(artwork = it) } },
                subtitle = "有离线封面时保存原图到$where", enabled = !copying)
            SettingsDivider()
            SettingsToggle("另存歌词", options.lyrics, { destinations.configure { from -> from.copy(lyrics = it) } },
                subtitle = "有离线歌词时保存 LRC 或 TXT 到$where", enabled = !copying)
            SettingsDivider()
            SettingsLine(if (copying) "正在复制…" else "复制已有下载到此位置", accent = true,
                subtitle = "跳过已有文件，补全缺失的副本", enabled = !copying, action = { confirm = true })
        }
        status?.let {
            SettingsDivider()
            SettingsLine("保存结果", subtitle = it)
        }
    }
    if (confirm) {
        LiquidGlassAlertDialog(
            onDismissRequest = { confirm = false },
            title = "复制已有下载？",
            message = "将允许导出的歌曲复制到「$label」，会额外占用空间。请停留在本页，离开将停止后续复制。",
            actions = listOf(
                LiquidDialogAction("取消", LiquidDialogActionRole.Cancel) { confirm = false },
                LiquidDialogAction("复制") {
                    confirm = false
                    copying = true
                    scope.launch {
                        try {
                            destinations.copyExisting(manager.downloaded.value)
                        } finally {
                            copying = false
                        }
                    }
                },
            ),
        )
    }
}
