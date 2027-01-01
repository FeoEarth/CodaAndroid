// SPDX-License-Identifier: AGPL-3.0-or-later
// Android port of CurrentPlaybackDeviceButton in Coda v0.1.5.
package org.feoearth.coda

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.media.AudioManager
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.testTag

@Composable
internal fun AudioOutputButton(
    iconOnly: Boolean = false,
    enabled: Boolean = true,
    model: CodaModel? = null,
    routeOverride: CodaConnectRouteState? = null,
    savedTvsOverride: List<SavedTvEndpoint>? = null,
    onSwitchToTv: ((SavedTvEndpoint) -> Unit)? = null,
    onSwitchToLocal: (() -> Unit)? = null,
    onDisconnectTv: (() -> Unit)? = null,
    playerUtility: Boolean = false,
) {
    val context = LocalContext.current
    val devices by PlaybackOutput.devices.collectAsState()
    val localName = devices.map(PlaybackDevice::name).distinct().joinToString("、")
    val localIcon = devices.first().kind
    val tv = LocalTvEnvironment.current.active
    val tablet = !tv && LocalConfiguration.current.smallestScreenWidthDp >= 600
    val ink = if (iconOnly) LocalContentColor.current else Color.White.copy(alpha = .85f)
    val modifier = if (playerUtility) Modifier.size(44.dp)
        else if (iconOnly) Modifier.size(32.dp, 36.dp) else Modifier.sizeIn(minWidth = 44.dp, minHeight = 44.dp)

    val tvRemote = if (!tv) remember { CodaApplication.currentOrNull()?.tvRemote } else null
    val menu = rememberCodaMenuState("audio-output")
    val remote = LocalPlayerRemote.current
    val controlTarget = LocalRemoteTarget.current

    if (menu.expanded && tvRemote != null) {
        DisposableEffect(tvRemote) {
            tvRemote.retainDiscovery()
            onDispose { tvRemote.releaseDiscovery() }
        }
    }
    val liveRoute by CodaConnectRouter.state.collectAsState()
    val route = routeOverride ?: liveRoute
    val savedTvs = savedTvsOverride ?: tvRemote?.savedTvs?.collectAsState()?.value.orEmpty()
    val discoveredTvs = tvRemote?.discoveredTvs?.collectAsState()?.value.orEmpty()

    val isRemoteOrSwitching = !tv && route.phase != CodaConnectPhase.Local
    val displayIcon = when {
        tv && localIcon == PlaybackDeviceKind.Local -> PlaybackDeviceKind.Display
        !tv && route.isRemote -> PlaybackDeviceKind.Display
        !tv && route.isSwitching && !route.switchingToLocal -> PlaybackDeviceKind.Display
        else -> localIcon
    }
    val displayName = when {
        tv -> localName
        route.isSwitching -> route.switchingLabel
        route.isReconnecting && route.activeTv != null -> "${route.activeTv.tvName} · 重连中"
        route.isRemote && route.activeTv != null -> route.activeTv.tvName
        else -> localName
    }
    val switchToTvAction: (SavedTvEndpoint) -> Unit = onSwitchToTv ?: { saved -> model?.switchPlaybackToTv(saved) }
    val switchToLocalAction: () -> Unit = onSwitchToLocal ?: { model?.switchPlaybackToLocal() }
    val disconnectTvAction: () -> Unit = onDisconnectTv ?: { model?.disconnectConnectTv() }

    Box {
        Row(modifier.clip(RoundedCornerShape(12.dp))
            .testTag("audioOutputButton")
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = "选择播放设备") {
                if (tv || (tvRemote == null && savedTvsOverride == null)) showPlaybackDevices(context) else menu.open()
            }
            .semantics { contentDescription = "当前播放设备：$displayName" }
            .padding(horizontal = if (iconOnly) 0.dp else 8.dp),
            horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (!tv && (route.isSwitching || route.isReconnecting)) {
                CircularProgressIndicator(
                    modifier = Modifier.size(if (iconOnly) 15.dp else 16.dp),
                    color = ink,
                    strokeWidth = 1.6.dp,
                )
            } else {
                PlaybackDeviceGlyph(
                    displayIcon,
                    tablet,
                    ink.copy(alpha = if (enabled) ink.alpha else .4f),
                    Modifier.size(if (iconOnly) 20.5.dp else 24.dp).padding(2.dp),
                )
            }
            if (!iconOnly) Text(
                displayName,
                color = ink,
                fontSize = 13.sp,
                fontWeight = if (isRemoteOrSwitching) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (!tv && (tvRemote != null || savedTvsOverride != null)) {
            CodaMenu(menu, "播放设备", width = 264.dp) {
                val localSelected = route.phase == CodaConnectPhase.Local
                val localTitle = if (route.isSwitching && route.switchingToLocal) {
                    "本机（切回中…）"
                } else {
                    "本机（$localName）"
                }
                CodaMenuItem(
                    title = localTitle,
                    selected = localSelected,
                    enabled = !route.isSwitching,
                ) {
                    menu.dismiss()
                    if (route.isRemote) switchToLocalAction()
                }
                CodaMenuItem("系统音频输出") {
                    menu.dismiss()
                    showPlaybackDevices(context)
                }
                if (savedTvs.isNotEmpty() || route.isRemote) {
                    CodaMenuDivider()
                }
                savedTvs.forEach { saved ->
                    val isActive = route.isRemote && route.activeTv?.deviceId == saved.deviceId
                    val isTargetSwitching = route.isSwitching && route.targetTv?.deviceId == saved.deviceId
                    val itemTitle = when {
                        isTargetSwitching -> "${saved.tvName}（切换中…）"
                        isActive && route.isReconnecting -> "${saved.tvName}（重连中…）"
                        isActive -> "${saved.tvName}（当前播放）"
                        else -> saved.tvName
                    }
                    CodaMenuItem(
                        title = itemTitle,
                        icon = TvIcons.Tv,
                        selected = isActive,
                        enabled = !route.isSwitching,
                    ) {
                        menu.dismiss()
                        switchToTvAction(saved)
                    }
                }
                if (route.isRemote && route.activeTv != null) {
                    CodaMenuItem("断开与「${route.activeTv.tvName}」的连接") {
                        menu.dismiss()
                        disconnectTvAction()
                    }
                }
                CodaMenuDivider()
                val unsaved = discoveredTvs.filter { d -> savedTvs.none { it.endpointKey == d.endpointKey } }
                unsaved.forEach { item ->
                    CodaMenuItem("配对电视：${item.serviceName}", icon = TvIcons.Tv) {
                        menu.dismiss()
                        remote?.devices(item)
                    }
                }
                if (controlTarget != null) {
                    CodaMenuItem("打开「${controlTarget.tvName}」遥控器", icon = TvIcons.Remote) {
                        menu.dismiss()
                        remote?.open(controlTarget)
                    }
                    if (!route.isRemote && route.phase == CodaConnectPhase.Local) {
                        CodaMenuItem("在本机接续电视播放", icon = TvIcons.Phone) {
                            menu.dismiss()
                            model?.switchPlaybackToLocal(controlTarget.deviceId)
                        }
                    }
                }
                CodaMenuItem("电视遥控与配对…", icon = TvIcons.Tv) {
                    menu.dismiss()
                    remote?.devices()
                }
            }
        }
    }
}

@Composable
internal fun PlaybackDeviceGlyph(kind: PlaybackDeviceKind, tablet: Boolean, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            val stroke = Stroke(1.7f)
            fun rect(x: Float, y: Float, w: Float, h: Float, corner: Float = 1.5f) =
                drawRoundRect(color, Offset(x, y), Size(w, h), CornerRadius(corner), style = stroke)
            fun line(x: Float, y: Float, endX: Float, endY: Float) =
                drawLine(color, Offset(x, y), Offset(endX, endY), 1.7f)
            when (kind) {
                PlaybackDeviceKind.Local -> {
                    if (tablet) { rect(3f, 3f, 18f, 18f, 2.4f); drawCircle(color, .8f, Offset(12f, 19f)) }
                    else { rect(6.5f, 2f, 11f, 20f, 2.8f); line(10f, 4.8f, 14f, 4.8f) }
                }
                PlaybackDeviceKind.Headphones, PlaybackDeviceKind.AirPodsMax -> {
                    drawArc(color, 180f, 180f, false, Offset(3f, 3.4f), Size(18f, 18f), style = stroke)
                    line(3f, 12f, 3f, 15f); line(21f, 12f, 21f, 15f)
                    rect(3f, 13f, if (kind == PlaybackDeviceKind.AirPodsMax) 5f else 4f, 7f, 2f)
                    rect(if (kind == PlaybackDeviceKind.AirPodsMax) 16f else 17f, 13f,
                        if (kind == PlaybackDeviceKind.AirPodsMax) 5f else 4f, 7f, 2f)
                }
                PlaybackDeviceKind.AirPods, PlaybackDeviceKind.AirPodsPro -> {
                    val pro = kind == PlaybackDeviceKind.AirPodsPro
                    rect(3f, 5f, 7f, if (pro) 6f else 7f, 2.8f)
                    rect(14f, 5f, 7f, if (pro) 6f else 7f, 2.8f)
                    line(8f, 11.5f, 8f, if (pro) 16.5f else 20f)
                    line(16f, 11.5f, 16f, if (pro) 16.5f else 20f)
                }
                PlaybackDeviceKind.Usb -> {
                    rect(7f, 4f, 10f, 11f, 2f)
                    line(10f, 2f, 10f, 4f); line(14f, 2f, 14f, 4f)
                    drawPath(Path().apply { moveTo(12f, 15f); lineTo(12f, 18f); quadraticTo(12f, 21f, 16f, 21f) },
                        color, style = stroke)
                }
                PlaybackDeviceKind.Speaker -> {
                    rect(5f, 2.5f, 14f, 19f, 2.8f)
                    drawCircle(color, 3f, Offset(12f, 15.3f), style = stroke)
                    drawCircle(color, 1.2f, Offset(12f, 7.5f))
                }
                PlaybackDeviceKind.Display -> {
                    rect(2.5f, 4f, 19f, 12.5f); line(12f, 16.5f, 12f, 20.5f); line(8f, 20.5f, 16f, 20.5f)
                }
            }
        }
    }
}

private fun ResolveInfo.isSystemOutputHandler() = activityInfo?.let {
    it.exported && it.applicationInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
} == true

/** Compatibility intents follow AndroidX MediaRouter's SystemOutputSwitcherDialogController. */
@Suppress("DEPRECATION")
internal fun showPlaybackDevices(context: Context) {
    fun Context.startPanel(intent: Intent): Boolean {
        val target = packageManager.queryIntentActivities(intent, 0).firstOrNull(ResolveInfo::isSystemOutputHandler)
            ?.activityInfo ?: return false
        return runCatching {
            startActivity(intent.setComponent(ComponentName(target.packageName, target.name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }
    if (Build.VERSION.SDK_INT >= 34 && runCatching { MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)) return
    if (Build.VERSION.SDK_INT in 31..33) {
        val intent = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").setPackage("com.android.systemui")
            .putExtra("package_name", context.packageName)
        if (context.packageManager.queryBroadcastReceivers(intent, 0).any(ResolveInfo::isSystemOutputHandler) &&
            runCatching { context.sendBroadcast(intent) }.isSuccess) return
    }
    if (Build.VERSION.SDK_INT in 30..33 && context.startPanel(Intent("com.android.settings.panel.action.MEDIA_OUTPUT")
            .putExtra("com.android.settings.panel.extra.PACKAGE_NAME", context.packageName))) return
    if (Build.VERSION.SDK_INT >= 29 && runCatching { context.startActivity(Intent(Settings.Panel.ACTION_VOLUME)) }.isSuccess) return
    context.getSystemService(AudioManager::class.java)
        ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_SAME, AudioManager.FLAG_SHOW_UI)
}
