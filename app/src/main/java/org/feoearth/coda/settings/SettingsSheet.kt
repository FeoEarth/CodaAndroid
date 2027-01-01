// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun SettingsSheet(
    background: Color, atRoot: Boolean, dismiss: () -> Unit, title: String = "设置",
    done: () -> Unit = dismiss, wideTv: Boolean = false, content: @Composable (close: () -> Unit) -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val motion = rememberPanelMotion(done)
    CodaThemedDialog(onDismissRequest = if (atRoot || motion.closing) motion.close else dismiss, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        BoxWithConstraints(Modifier.fillMaxSize().avoidSeparatingHinge()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
            val height = if (wideTv) maxHeight else maxHeight * .97f
            val density = LocalDensity.current
            val heightPx = with(density) { height.toPx() }
            val headerPx = with(density) { 56.dp.toPx() }
            val threshold = minOf(with(density) { 108.dp.toPx() }, heightPx / 3f)
            var drag by remember { mutableFloatStateOf(0f) }
            var dragging by remember { mutableStateOf(false) }
            val offset = animateFloatAsState(
                targetValue = if (dragging || motion.closing) drag else 0f,
                animationSpec = if (dragging || reducedMotion) snap() else tween(205),
                label = "Settings sheet drag",
            )
            Box(Modifier.align(Alignment.BottomCenter).widthIn(max = if (wideTv) maxWidth else 600.dp).fillMaxWidth().height(height)
                .playerVerticalDrag(
                    enabled = !wideTv && atRoot && !motion.closing, direction = 1, acceptDown = { it.y <= headerPx },
                    onDrag = { dragging = true; drag = it.coerceIn(0f, heightPx) },
                    onEnd = { distance, velocity ->
                        dragging = false
                        if (distance > 0f && (distance >= threshold || distance + velocity * .12f >= threshold * 1.4f)) {
                            motion.close()
                        } else drag = 0f
                    },
                    onCancel = { dragging = false; drag = 0f },
                )) {
                Surface(Modifier.fillMaxSize().blockWhileClosing(motion).graphicsLayer {
                    translationY = heightPx - (heightPx - offset.value) * motion.progress.value
                }
                    .semantics { paneTitle = title },
                    shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp), color = background,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    val messages = remember { SnackbarHostState() }
                    val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
                    CodaMenuHost(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.codaSystemArea.only(WindowInsetsSides.Bottom)),
                        captureContents = false, isolateScene = true) {
                        CompositionLocalProvider(LocalCodaToasts provides messages, LocalSettingsCardColor provides cardColor) {
                            TvWindowFocus {
                                GlassPage(Modifier.fillMaxSize().glassSource(), background) { content(motion.close) }
                            }
                            GlassToastHost(messages, Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
                        }
                    }
                }
            }
        }
    }
}
