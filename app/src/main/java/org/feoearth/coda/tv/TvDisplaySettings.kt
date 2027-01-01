// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

internal fun notificationSettingsIntent(context: Context): Intent =
    if (android.os.Build.VERSION.SDK_INT >= 26) {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    } else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())

@Immutable
internal data class TvSettingsCapabilities(
    val tvActive: Boolean,
    val canCreateDocument: Boolean,
    val canOpenDocumentTree: Boolean,
    val canOpenBrowser: Boolean,
    val canOpenNotifications: Boolean,
    val canOpenDefaultApps: Boolean,
    val canOpenAppDetails: Boolean,
)

@Composable
internal fun rememberTvSettingsCapabilities(): TvSettingsCapabilities {
    val context = LocalContext.current
    val tv = LocalTvEnvironment.current.active
    return remember(context, tv) {
        if (!tv) {
            TvSettingsCapabilities(
                tvActive = false,
                canCreateDocument = true,
                canOpenDocumentTree = true,
                canOpenBrowser = true,
                canOpenNotifications = true,
                canOpenDefaultApps = android.os.Build.VERSION.SDK_INT >= 24,
                canOpenAppDetails = true,
            )
        } else {
            val pm = context.packageManager
            fun handles(intent: Intent): Boolean =
                runCatching { pm.resolveActivity(intent, 0) != null }.getOrDefault(false)
            TvSettingsCapabilities(
                tvActive = true,
                canCreateDocument = handles(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                }),
                canOpenDocumentTree = handles(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)),
                canOpenBrowser = handles(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"))),
                canOpenNotifications = handles(notificationSettingsIntent(context)),
                canOpenDefaultApps = android.os.Build.VERSION.SDK_INT >= 24 &&
                    handles(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)),
                canOpenAppDetails = handles(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
                ),
            )
        }
    }
}

/**
 * Dedicated TV Display & Remote settings hub surfaced at the top of the TV sidebar (Option 1.A).
 * Consolidates interface mode, Cover Flow, fullscreen lyrics scale, Overscan safe margins,
 * TV Connect quick access, and hardware/graphics profile diagnostics in one place.
 */
@Composable
internal fun TvDisplaySettingsPage(navigate: (SettingsPage) -> Unit) {
    val tv = LocalTvEnvironment.current
    val tvPrefs = LocalTvPreferences.current
    val coordinator = remember { CodaApplication.currentOrNull()?.tvConnect }
    val runtime = coordinator?.state?.collectAsState()?.value ?: TvConnectRuntimeState()
    val devices = coordinator?.store?.devices?.collectAsState()?.value.orEmpty()
    val controller = LocalGlassController.current
    val simpleGraphics = RuntimeSafety.mode.simpleGraphics
    var showPairing by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        SettingsSection(
            "电视显示与交互",
            footer = "这些偏好仅保存在当前电视设备本地，不会同步覆盖手机或平板端设置。",
        ) {
            if (tvPrefs != null) {
                val autoLabel = stringResource(R.string.tv_interface_auto)
                val tvLabel = stringResource(R.string.tv_interface_tv)
                val stdLabel = stringResource(R.string.tv_interface_standard)
                SettingsChoice(
                    title = stringResource(R.string.tv_interface_mode),
                    selected = tvPrefs.interfaceMode,
                    options = InterfaceMode.entries,
                    label = {
                        when (it) {
                            InterfaceMode.Auto -> autoLabel
                            InterfaceMode.Tv -> tvLabel
                            InterfaceMode.Standard -> stdLabel
                        }
                    },
                    subtitle = stringResource(R.string.tv_interface_mode_subtitle),
                    choose = tvPrefs::selectInterfaceMode,
                )
                SettingsDivider()
                val exitLabels = TvExitMode.entries.associateWith { stringResource(it.label) }
                SettingsChoice(
                    title = stringResource(R.string.tv_exit_setting),
                    selected = tvPrefs.exitMode,
                    options = TvExitMode.entries,
                    label = exitLabels::getValue,
                    subtitle = stringResource(R.string.tv_exit_subtitle),
                    choose = tvPrefs::selectExitMode,
                )
                SettingsDivider()
                SettingsToggle(
                    title = "默认使用封面流视图",
                    checked = tvPrefs.coverFlowEnabled && !simpleGraphics,
                    change = { tvPrefs.setCoverFlowEnabled(it) },
                    enabled = !simpleGraphics,
                    subtitle = if (simpleGraphics) PAUSED_SETTING else "在推荐与音乐库页面以大屏封面流展示专辑与歌单",
                )
                SettingsDivider()
                SettingsChoice(
                    title = "全屏歌词默认字号",
                    selected = tvPrefs.pureLyricsScale,
                    options = TvPureLyricsScale.entries,
                    label = { it.fallbackTitle },
                    subtitle = "适配客厅观看距离，也可在播放页随时切换",
                    choose = tvPrefs::selectPureLyricsScale,
                )
                SettingsDivider()
                SettingsChoice(
                    title = "屏幕安全边距（Overscan）",
                    selected = tvPrefs.overscanPreset,
                    options = TvOverscanPreset.entries,
                    label = { it.title },
                    subtitle = "老式电视若画面裁边可调为「宽松」，无边框电视或投影仪可调为「紧凑」",
                    choose = tvPrefs::selectOverscanPreset,
                )
            }
        }

        SettingsSection(
            "电视互联与手机遥控",
            footer = "一次扫码或局域网发现配对后，可用手机 Coda 或浏览器遥控电视、实时输入文字、完成平台登录并安全导出诊断日志。",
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
                    runtime.running && runtime.onlineDeviceIds.isNotEmpty() ->
                        "运行中 · 在线 ${runtime.onlineDeviceIds.size} 台设备（端口 ${runtime.port}）"
                    runtime.running -> "运行中 · 等待手机连接（端口 ${runtime.port}）"
                    else -> "未检测到可用局域网"
                },
            )
            SettingsDivider()
            SettingsLine(
                title = "配对二维码与已配对设备",
                value = if (devices.isNotEmpty()) "${devices.size} 台已配对" else null,
                subtitle = "查看连接二维码、6 位配对码或管理已授权手机与浏览器",
                kind = SettingsRowKind.Page,
                enabled = coordinator != null,
            ) { showPairing = true }
            SettingsDivider()
            SettingsLine(
                title = "详细互联与授权管理",
                kind = SettingsRowKind.Page,
                subtitle = "查看局域网地址并逐台撤销授权设备",
            ) { navigate(SettingsPage.TvConnect) }
        }

        SettingsSection(
            "设备运行画像",
            footer = "Coda 会根据电视内存和系统版本自动设定玻璃特效上限，避免入门级电视盒子掉帧卡顿。",
        ) {
            Column(Modifier.fillMaxWidth().tvReadableBlock()) {
                SettingsLine(
                    title = "硬件档位",
                    value = if (tv.lowEndTv) "轻量 TV 档位" else "标准 TV 档位",
                    subtitle = buildString {
                        append(if (tv.hardwareTv) "系统识别为 Android TV" else "手动开启 TV 模式")
                        if (tv.lowMemory) append(" · 低内存设备")
                    },
                )
                SettingsDivider()
                SettingsLine(
                    title = "图形渲染上限",
                    value = controller?.runtime?.tier?.title ?: tv.glassCap?.title ?: "自动",
                    subtitle = if (simpleGraphics) "安全模式下已简化图形渲染"
                    else controller?.runtime?.reason ?: "按设备内存与 API 自动适配",
                )
                SettingsDivider()
                SettingsLine(
                    title = "日志与远程排障",
                    kind = SettingsRowKind.Page,
                    subtitle = "查看电视健康状态并通过手机或浏览器安全导出脱敏诊断包",
                ) { navigate(SettingsPage.Diagnostics) }
            }
        }
    }

    if (showPairing && coordinator != null) {
        TvConnectPairingDialog(coordinator = coordinator, onDismiss = { showPairing = false })
    }
}

/**
 * Fallback QR dialog for external URLs on Android TV devices that lack a system web browser.
 */
@Composable
internal fun TvExternalLinkQrDialog(
    title: String,
    url: String,
    onDismiss: () -> Unit,
) {
    val qrBitmap = remember(url) { renderSmallQrBitmap(url, 320) }
    LiquidGlassAlertDialog(
        onDismissRequest = onDismiss,
        title = title,
        message = "当前电视未安装可用浏览器，请使用手机扫码打开此页面。",
        maxWidth = 420.dp,
        actions = listOf(
            LiquidDialogAction("关闭", LiquidDialogActionRole.Cancel, onClick = onDismiss),
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (qrBitmap != null) {
                Box(
                    modifier = Modifier
                        .background(Color.White, RoundedCornerShape(16.dp))
                        .padding(12.dp),
                ) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = title,
                        modifier = Modifier.size(180.dp),
                        filterQuality = FilterQuality.None,
                    )
                }
            }
            Text(
                text = url,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun renderSmallQrBitmap(content: String, sizePx: Int): Bitmap? = runCatching {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val w = matrix.width
    val h = matrix.height
    val pixels = IntArray(w * h) { idx ->
        if (matrix.get(idx % w, idx / w)) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
}.getOrNull()
