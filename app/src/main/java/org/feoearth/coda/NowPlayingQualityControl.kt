// SPDX-License-Identifier: AGPL-3.0-or-later
// Badge and wave mark adapted from Coda v0.1.6's NowPlayingQualityControl.
package org.feoearth.coda

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin

@Composable
internal fun NowPlayingQualityControl(
    model: CodaModel, expanded: Boolean, onExpanded: (Boolean) -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, active: Boolean = true,
) {
    val track = model.current ?: return
    val route by CodaConnectRouter.state.collectAsState()
    if (route.phase != CodaConnectPhase.Local) {
        if (expanded) LaunchedEffect(Unit) { onExpanded(false) }
        val statusText = when (route.phase) {
            CodaConnectPhase.Switching -> route.switchingLabel
            CodaConnectPhase.Reconnecting -> "重连中…"
            CodaConnectPhase.Remote -> route.qualityLabel.ifBlank { "电视播放" }
            CodaConnectPhase.Local -> ""
        }
        val loading = route.isSwitching || route.isReconnecting
        val tint = Color.White.copy(alpha = .87f)
        Box(modifier, contentAlignment = Alignment.Center) {
            Box(
                Modifier.widthIn(min = 48.dp).height(24.dp).testTag("nowPlayingConnectStatus")
                    .clickable(enabled = enabled && !loading, role = Role.Button, onClickLabel = "电视音源状态") {
                        CodaConnectRouter.emitNotice("当前由电视端解析音源")
                    }
                    .semantics {
                        contentDescription = "播放设备状态"
                        stateDescription = statusText
                    },
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalGlassScene provides if (active) LocalGlassScene.current else null,
                ) {
                    CompatibleGlassSurface(
                        role = GlassRole.Control,
                        interactive = enabled && !loading,
                        tint = Color.White.copy(alpha = if (loading) .18f else .10f),
                    ) {
                        Row(
                            Modifier.heightIn(min = 22.dp).padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (loading) {
                                CircularProgressIndicator(Modifier.size(11.dp), color = Color.White, strokeWidth = 1.25.dp)
                            }
                            Text(
                                statusText,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = tint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        return
    }
    val mix by MixMonitor.progress.collectAsState()
    mix?.let {
        if (expanded) LaunchedEffect(Unit) { onExpanded(false) }
        AutoMixStatusPill(it, modifier, active = active)
        return
    }
    val display = model.playbackQuality
    val served = display.served.takeIf { display.trackId == track.id }
    val switching = display.trackId == track.id && display.switching
    val title = served?.quality?.let { quality ->
        val index = PlaybackQualityTarget(quality).stopIndex()
        if (index == null) quality.label else playbackQualityStops[index].label
    } ?: "音质"
    val tint = Color.White.copy(alpha = .87f)
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.widthIn(min = 48.dp).height(24.dp).testTag("nowPlayingAudioQuality")
            .clickable(enabled = enabled && !switching, role = Role.Button, onClickLabel = "打开音源优选") {
                onExpanded(true)
            }
            .semantics {
                contentDescription = "音源优选；当前实际音质"
                stateDescription = if (switching) "正在切换，$title" else title
            }, contentAlignment = Alignment.Center) {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalGlassScene provides if (active) LocalGlassScene.current else null,
            ) {
                CompatibleGlassSurface(role = GlassRole.Control, interactive = enabled,
                    tint = Color.White.copy(alpha = if (expanded || switching) .23f else .10f), dragging = { expanded }) {
                    Row(Modifier.heightIn(min = 22.dp).padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (switching) CircularProgressIndicator(Modifier.size(11.dp), color = Color.White, strokeWidth = 1.25.dp)
                        else if (served?.quality?.showsPlaybackWave == true) QualityWaveMark(tint)
                        androidx.compose.material3.Text(title, fontSize = 10.5.sp, fontWeight = FontWeight.Medium, color = tint,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (expanded) PlaybackSourcePicker(model, track) { onExpanded(false) }
}

@Composable
private fun QualityWaveMark(tint: Color) {
    Spacer(Modifier.size(15.dp, 11.dp).drawWithCache {
        val path = Path().apply {
            for (wave in 0..2) {
                val offset = wave * size.width * .14f
                for (step in 0..32) {
                    val t = step / 32f
                    val x = offset + size.width * .72f * t
                    val y = size.height * (.5f - sin(t * 2 * PI).toFloat() * .38f)
                    if (step == 0) moveTo(x, y) else lineTo(x, y)
                }
            }
        }
        val stroke = androidx.compose.ui.graphics.drawscope.Stroke(.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawBehind { drawPath(path, tint, style = stroke) }
    })
}

// Coda v0.1.6 NowPlayingQualityControl. Only the badge observes whole-percent changes.
@Composable
private fun AutoMixStatusPill(status: MixStatus, modifier: Modifier, active: Boolean = true) {
    val text = "${status.percent}%"
    val tint = Color.White.copy(alpha = .86f)
    val reduced = LocalReducedMotion.current
    val opacity = if (reduced || !active) null else rememberInfiniteTransition(label = "混音波形").animateFloat(
        initialValue = 1f, targetValue = .55f,
        animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "波形透明度")
    val progress = animateFloatAsState(status.percent.coerceIn(0, 100) / 100f,
        if (reduced) snap() else tween(120, easing = LinearEasing), label = "混音进度")
    Box(modifier.height(24.dp).testTag("nowPlayingAutoMixStatus").clearAndSetSemantics {
        contentDescription = "自动混音中"
        stateDescription = status.incomingTitle?.takeIf { it.isNotBlank() }?.let { "正在过渡到$it，$text" } ?: text
    }, contentAlignment = Alignment.Center) {
        Row(Modifier.height(21.dp).background(Color.White.copy(alpha = .16f), CircleShape)
            .border(.75.dp, Color.White.copy(alpha = .28f), CircleShape).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(PlayerIcons.AutoMix, null, Modifier.size(11.dp).graphicsLayer { alpha = opacity?.value ?: 1f }, tint = tint)
            Text("混音中", fontSize = 10.5.sp, fontWeight = FontWeight.Medium, color = tint, maxLines = 1)
            Spacer(Modifier.size(30.dp, 3.dp).drawWithCache {
                val radius = androidx.compose.ui.geometry.CornerRadius(size.height / 2)
                onDrawBehind {
                    drawRoundRect(Color.White.copy(alpha = .25f), cornerRadius = radius)
                    drawRoundRect(Color.White.copy(alpha = .9f), size = size.copy(width = size.width * progress.value),
                        cornerRadius = radius)
                }
            })
            Text(text, Modifier.widthIn(min = 24.dp), fontSize = 10.5.sp, fontWeight = FontWeight.Medium,
                color = tint, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.End,
                style = androidx.compose.ui.text.TextStyle(fontFeatureSettings = "tnum"))
        }
    }
}
