// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

internal fun renderQrBitmap(content: String, pixels: Int = 512): Bitmap? = runCatching {
    val hints = mapOf(EncodeHintType.MARGIN to 1)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, pixels, pixels, hints)
    val width = matrix.width
    val height = matrix.height
    val colors = IntArray(width * height) { i ->
        if (matrix[i % width, i / width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    Bitmap.createBitmap(colors, width, height, Bitmap.Config.ARGB_8888)
}.getOrNull()

/**
 * Persistent TV Connect pairing & paired-devices management modal.
 * Shows QR code (with fragment key), short LAN URL, 6-digit pairing PIN,
 * service toggle, and revocable paired devices list.
 */
@Composable
internal fun TvConnectPairingDialog(
    coordinator: TvConnectCoordinator,
    onDismiss: () -> Unit,
) {
    val tvPrefs = LocalTvPreferences.current
    val runtime by coordinator.state.collectAsState()
    val devices by coordinator.store.devices.collectAsState()
    val pin by coordinator.store.pairingPin.collectAsState()
    val qrKey by coordinator.store.qrKeyB64.collectAsState()
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    var addressIndex by remember(runtime.addresses) { mutableIntStateOf(0) }
    val selectedAddress = runtime.addresses.getOrNull(addressIndex)
    var securePairing by remember { mutableStateOf(false) }
    val endpoint = runtime.https
    val secure = securePairing && endpoint != null
    val shortUrl = remember(selectedAddress, runtime.port, runtime.running, secure, endpoint) {
        if (secure && selectedAddress != null) "https://${selectedAddress.ip}:${endpoint.port}"
        else if (runtime.running && selectedAddress != null) coordinator.shortUrl(selectedAddress.ip) else null
    }
    val qrUrl = remember(selectedAddress, runtime.port, runtime.running, pin, qrKey, shortUrl, secure) {
        if (secure) shortUrl else if (runtime.running && selectedAddress != null) coordinator.qrUrl(selectedAddress.ip) else null
    }
    var qrBitmap by remember(qrUrl) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(qrUrl) {
        qrBitmap = qrUrl?.let { url -> withContext(Dispatchers.Default) { renderQrBitmap(url, 512) } }
    }

    CodaThemedDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            val shape = ContinuousGlassShape(28.dp)
            FloatingGlassSurface(
                modifier = Modifier.widthIn(max = 820.dp).fillMaxWidth(),
                shape = shape,
                role = GlassRole.Panel,
                sampleSurface = !LocalTvEnvironment.current.lowEndTv,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (dark) Color(0xDC16161B) else Color(0xF2FAFAFC))
                        .border(1.dp, colors.onSurface.copy(alpha = 0.12f), shape)
                        .padding(28.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.tv_connect_title),
                                fontSize = 24.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.tv_connect_subtitle),
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        TvGlassPillButton(
                            onClick = {
                                val next = !(tvPrefs?.connectEnabled ?: runtime.enabled)
                                tvPrefs?.setConnectEnabled(next)
                                coordinator.updateTvPolicy(true, next)
                            },
                            selected = runtime.enabled,
                        ) {
                            Icon(TvIcons.Wifi, null, Modifier.size(16.dp))
                            Text(
                                text = if (runtime.enabled) "互联已开启" else "互联已关闭",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    if (!runtime.enabled) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.onSurface.copy(alpha = 0.06f))
                                .padding(18.dp),
                        ) {
                            Text(
                                text = "已关闭局域网互联，手机遥控、实时输入和远程配置当前不可用。开启后前台及后台播放期间自动保持在线。",
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    } else if (selectedAddress == null || !runtime.running) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.error.copy(alpha = 0.12f))
                                .padding(18.dp),
                        ) {
                            Text(stringResource(R.string.tv_lan_no_network), color = colors.error, fontSize = 15.sp)
                        }
                    } else {
                        if (endpoint != null) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                TvGlassPillButton({ securePairing = false }, selected = !secure) { Text(stringResource(R.string.tv_connect_standard)) }
                                TvGlassPillButton({ securePairing = true }, selected = secure) { Text(stringResource(R.string.tv_connect_air)) }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(26.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(220.dp)
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(Color.White)
                                    .padding(12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                qrBitmap?.let { bmp ->
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = stringResource(R.string.tv_connect_title),
                                        modifier = Modifier.size(196.dp),
                                        filterQuality = FilterQuality.None,
                                    )
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "${stringResource(R.string.tv_lan_url_label)}（${selectedAddress.label}）",
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                    Text(
                                        text = shortUrl.orEmpty(),
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace,
                                        color = colors.onSurface,
                                    )
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = stringResource(R.string.tv_lan_pin_label),
                                        fontSize = 13.sp,
                                        color = colors.onSurfaceVariant,
                                    )
                                    Text(
                                        text = pin.chunked(3).joinToString(" "),
                                        fontSize = 30.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        letterSpacing = 3.sp,
                                        color = colors.primary,
                                    )
                                }
                                Text(
                                    text = if (secure) stringResource(R.string.tv_connect_verify_cert)
                                        else "手机 Coda App 在「设备与连接」或「输出设备」中可自动发现本电视；手机浏览器直接扫码即可持久连接，无需反复扫码。",
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                        if (secure) {
                            Text(
                                stringResource(R.string.tv_connect_cert_label) + "\n" + endpoint.fingerprint.chunked(48).joinToString("\n"),
                                modifier = Modifier.tvReadableBlock().padding(6.dp),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 14.sp,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }

                    // Paired Devices Management
                    if (devices.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "已配对设备（${devices.size}）",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )
                            Column(
                                Modifier.fillMaxWidth().heightIn(max = 170.dp).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                devices.forEach { device ->
                                    val online = device.id in runtime.onlineDeviceIds
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(colors.onSurface.copy(alpha = if (dark) 0.07f else 0.045f))
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Icon(
                                            imageVector = if (device.clientType == "android") TvIcons.Phone else TvIcons.Wifi,
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                            tint = if (online) Color(0xFF34C759) else colors.onSurfaceVariant,
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = device.name,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = (if (device.clientType == "android") "Coda 手机 App" else "Web 浏览器") +
                                                    if (online) " · 在线" else " · 离线",
                                                fontSize = 12.sp,
                                                color = if (online) Color(0xFF34C759) else colors.onSurfaceVariant,
                                            )
                                        }
                                        TvGlassIconButton(
                                            icon = Icons.Default.Close,
                                            label = "移除 ${device.name}",
                                            onClick = { coordinator.revokeDevice(device.id) },
                                            size = 34.dp,
                                            iconSize = 16.dp,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (runtime.addresses.size > 1) {
                            TvGlassPillButton(onClick = { addressIndex = (addressIndex + 1) % runtime.addresses.size }) {
                                Text(stringResource(R.string.tv_lan_switch_ip), fontSize = 14.sp)
                            }
                        }
                        if (runtime.running) {
                            TvGlassPillButton(onClick = { coordinator.rotatePairingSecrets() }) {
                                Icon(Icons.Default.Refresh, null, Modifier.size(16.dp))
                                Text(stringResource(R.string.tv_lan_refresh_pin), fontSize = 14.sp)
                            }
                        }
                        TvGlassPillButton(onClick = onDismiss, prominent = true) {
                            Text("完成", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Mandatory TV-side confirmation modal for every sensitive remote change
 * (account credentials, plugin install, plugin permissions, LX sources, network proxy).
 */
@Composable
internal fun TvConnectApprovalDialog(
    approval: TvPendingApproval,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val shape = ContinuousGlassShape(28.dp)
    val rejectFocus = remember { FocusRequester() }
    LaunchedEffect(approval.id) {
        withFrameNanos { }
        runCatching { rejectFocus.requestFocus() }
    }

    CodaThemedDialog(
        onDismissRequest = onReject,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 36.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            FloatingGlassSurface(
                modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth(),
                shape = shape,
                role = GlassRole.Panel,
                sampleSurface = !LocalTvEnvironment.current.lowEndTv,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (dark) Color(0xE618181E) else Color(0xF6FAFAFC))
                        .border(1.dp, colors.primary.copy(alpha = 0.32f), shape)
                        .padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(colors.primary.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(TvIcons.Security, null, Modifier.size(22.dp), tint = colors.primary)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = approval.title,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface,
                            )
                            Text(
                                text = "来源设备：${approval.fromDeviceName}" +
                                    if (approval.viaBrowser) "（浏览器 · AES-256-GCM 加密）" else "（Coda 手机 App · 端到端加密）",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }

                    if (approval.viaBrowser && (approval is TvPendingApproval.LoginImport ||
                            approval is TvPendingApproval.AccountImport || approval is TvPendingApproval.SyncPayload)) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0x28FF9F0A))
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Text(
                                text = "安全提示：此敏感请求来自局域网浏览器，请确认是本人操作并在可信家庭 Wi-Fi 环境下使用。",
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = if (dark) Color(0xFFFFD60A) else Color(0xFF9E5B00),
                            )
                        }
                    }

                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.onSurface.copy(alpha = if (dark) 0.06f else 0.04f))
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        approval.details.forEach { line ->
                            Text(
                                text = "• $line",
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurface,
                            )
                        }
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                    ) {
                        TvGlassPillButton(onClick = onReject, focusRequester = rejectFocus) {
                            Text("拒绝", fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                        TvGlassPillButton(onClick = onApprove, prominent = true) {
                            Text("确认并应用", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Fallback one-shot QR companion dialog retained for contexts where persistent TV Connect
 * is manually disabled or invoked directly from plugin/text inputs.
 */
@Composable
internal fun TvQrCompanionDialog(
    mode: TvLanCompanionMode,
    onDismiss: () -> Unit,
    httpsOnlyText: Boolean = false,
    promptLabel: String = "",
    onFiles: ((List<Pair<File, String>>) -> Unit)? = null,
    onImportUrl: ((String) -> Unit)? = null,
    onText: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val coordinator = remember(context) { CodaApplication.currentOrNull()?.tvConnect }
    val runtime = coordinator?.state?.collectAsState()?.value
    if (coordinator != null && runtime?.enabled == true && runtime.running) {
        if (mode == TvLanCompanionMode.TextInput && onText != null) {
            val bridge = LocalTvRemoteInputBridge.current
            val currentOnText by rememberUpdatedState(onText)
            val currentOnDismiss by rememberUpdatedState(onDismiss)
            val targetId = remember { "qr-text-input:${System.identityHashCode(onText)}" }
            DisposableEffect(bridge, promptLabel, httpsOnlyText, targetId) {
                if (bridge != null) {
                    bridge.focus(
                        TvInputTarget(
                            id = targetId,
                            label = promptLabel.ifBlank { "手机输入" },
                            value = "",
                            submitLabel = "填入",
                            isSecret = false,
                            onValue = { value ->
                                if (!httpsOnlyText || TvLanCompanionServer.validateHttpsImportUrl(value) != null) {
                                    currentOnText(value)
                                }
                            },
                            onSubmit = { value ->
                                if (!httpsOnlyText || TvLanCompanionServer.validateHttpsImportUrl(value) != null) {
                                    currentOnText(value)
                                    currentOnDismiss()
                                }
                            },
                        ),
                    )
                    coordinator.notifyInputFocusChanged()
                }
                onDispose {
                    bridge?.blur(targetId)
                    coordinator.notifyInputFocusChanged()
                }
            }
        }
        TvConnectPairingDialog(coordinator = coordinator, onDismiss = onDismiss)
        return
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val addresses = remember(context) { discoverLanIpv4Addresses(context) }
    var addressIndex by remember(addresses) { mutableIntStateOf(0) }
    val selectedAddress = addresses.getOrNull(addressIndex)
    var server by remember { mutableStateOf<TvLanCompanionServer?>(null) }
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var shortUrl by remember { mutableStateOf<String?>(null) }
    var pin by remember { mutableStateOf<String?>(null) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var errorText by remember { mutableStateOf<String?>(null) }

    val waitingText = stringResource(R.string.tv_lan_waiting)
    val noNetworkText = stringResource(R.string.tv_lan_no_network)
    val receivedUrlText = stringResource(R.string.tv_lan_received_url)
    val receivedTextMsg = stringResource(R.string.tv_lan_received_text)

    DisposableEffect(selectedAddress, mode, httpsOnlyText, promptLabel) {
        if (selectedAddress == null) {
            errorText = noNetworkText
            onDispose {}
        } else {
            val stagingDir = File(context.cacheDir, "tv-lan-import")
            val instance = TvLanCompanionServer(
                mode = mode,
                stagingDir = stagingDir,
                bindHost = selectedAddress.ip,
                httpsOnlyText = httpsOnlyText,
                promptLabel = promptLabel,
                onSubmission = { submission ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        when (submission) {
                            is TvLanSubmission.Files -> {
                                statusText = "已收到 ${submission.items.size} 个文件，请在电视端审核确认"
                                onFiles?.invoke(submission.items)
                                onDismiss()
                            }
                            is TvLanSubmission.ImportUrl -> {
                                statusText = receivedUrlText
                                onImportUrl?.invoke(submission.url)
                                onDismiss()
                            }
                            is TvLanSubmission.Text -> {
                                statusText = receivedTextMsg
                                onText?.invoke(submission.value)
                                onDismiss()
                            }
                        }
                    }
                },
                onPinRotated = { rotated ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post { pin = rotated }
                },
                onTimeout = {
                    android.os.Handler(android.os.Looper.getMainLooper()).post { onDismiss() }
                },
            )
            runCatching { instance.start() }.onSuccess {
                server = instance
                qrUrl = instance.qrUrl
                shortUrl = instance.shortUrl
                pin = instance.pairingPin
                statusText = waitingText
                errorText = null
            }.onFailure {
                runCatching { instance.close() }
                errorText = noNetworkText
            }
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) {
                    runCatching { instance.close() }
                    onDismiss()
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                runCatching { instance.close() }
                server = null
            }
        }
    }

    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(qrUrl) {
        qrBitmap = qrUrl?.let { url -> withContext(Dispatchers.Default) { renderQrBitmap(url, 512) } }
    }

    val title = stringResource(if (mode == TvLanCompanionMode.Import) R.string.tv_lan_import_title else R.string.tv_lan_input_title)
    val subtitle = stringResource(if (mode == TvLanCompanionMode.Import) R.string.tv_lan_import_subtitle else R.string.tv_lan_input_subtitle)

    CodaThemedDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 36.dp, vertical = 24.dp), contentAlignment = Alignment.Center) {
            val shape = ContinuousGlassShape(28.dp)
            CompatibleGlassSurface(
                modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth(),
                shape = shape,
                role = GlassRole.Panel,
                sampleSurface = !LocalTvEnvironment.current.lowEndTv,
                blocksTouches = true,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (dark) Color(0xD816161B) else Color(0xF0FAFAFC))
                        .border(1.dp, colors.onSurface.copy(alpha = 0.14f), shape)
                        .padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                        Text(subtitle, fontSize = 15.sp, lineHeight = 21.sp, color = colors.onSurfaceVariant)
                    }
                    if (errorText != null) {
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.error.copy(alpha = 0.12f)).padding(18.dp)) {
                            Text(errorText.orEmpty(), color = colors.error, fontSize = 15.sp, lineHeight = 22.sp)
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier.size(220.dp).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                qrBitmap?.let { bmp ->
                                    Image(bmp.asImageBitmap(), title, Modifier.size(196.dp), filterQuality = FilterQuality.None)
                                }
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text("${stringResource(R.string.tv_lan_url_label)}（${selectedAddress?.label.orEmpty()}）", fontSize = 13.sp, color = colors.onSurfaceVariant)
                                Text(shortUrl.orEmpty(), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = colors.onSurface)
                                Text(stringResource(R.string.tv_lan_pin_label), fontSize = 13.sp, color = colors.onSurfaceVariant)
                                Text(pin.orEmpty().chunked(3).joinToString(" "), fontSize = 30.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 3.sp, color = colors.primary)
                                statusText?.let { Text(it, fontSize = 14.sp, color = colors.onSurfaceVariant) }
                            }
                        }
                    }
                    Text(stringResource(R.string.tv_lan_hint), fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurfaceVariant, textAlign = TextAlign.Start)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                        if (addresses.size > 1) {
                            TvGlassPillButton(onClick = { addressIndex = (addressIndex + 1) % addresses.size }) {
                                Text(stringResource(R.string.tv_lan_switch_ip), fontSize = 15.sp)
                            }
                        }
                        if (server != null) {
                            TvGlassPillButton(onClick = { pin = server?.rotatePin() }) {
                                Text(stringResource(R.string.tv_lan_refresh_pin), fontSize = 15.sp)
                            }
                        }
                        TvGlassPillButton(onClick = onDismiss, prominent = true) {
                            Text("关闭", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}
