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
    background: Color, atRoot: Boolean, dismiss: () -> Unit, title: String = "设置", content: @Composable () -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    CodaThemedDialog(onDismissRequest = dismiss, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        BoxWithConstraints(Modifier.fillMaxSize().avoidSeparatingHinge()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
            val height = maxHeight * .97f
            val density = LocalDensity.current
            val heightPx = with(density) { height.toPx() }
            val headerPx = with(density) { 56.dp.toPx() }
            val threshold = minOf(with(density) { 108.dp.toPx() }, heightPx / 3f)
            var drag by remember { mutableFloatStateOf(0f) }
            var dragging by remember { mutableStateOf(false) }
            var closing by remember { mutableStateOf(false) }
            val offset = animateFloatAsState(
                targetValue = when {
                    closing -> heightPx
                    dragging -> drag
                    else -> 0f
                },
                animationSpec = if (dragging || reducedMotion) snap() else tween(205),
                label = "Settings sheet drag",
                finishedListener = { if (closing) dismiss() },
            )
            Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 600.dp).fillMaxWidth().height(height)
                .playerVerticalDrag(
                    enabled = atRoot && !closing, direction = 1, acceptDown = { it.y <= headerPx },
                    onDrag = { dragging = true; drag = it.coerceIn(0f, heightPx) },
                    onEnd = { distance, velocity ->
                        dragging = false
                        closing = distance > 0f && (distance >= threshold || distance + velocity * .12f >= threshold * 1.4f)
                    },
                    onCancel = { dragging = false },
                )) {
                Surface(Modifier.fillMaxSize().graphicsLayer { translationY = offset.value }
                    .semantics { paneTitle = title },
                    shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp), color = background,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    val messages = remember { SnackbarHostState() }
                    val cardColor = LocalSettingsCardColor.current ?: settingsCardColor(wide = false)
                    CodaMenuHost(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.codaSystemArea.only(WindowInsetsSides.Bottom)),
                        captureContents = false, isolateScene = true) {
                        CompositionLocalProvider(LocalCodaToasts provides messages, LocalSettingsCardColor provides cardColor) {
                            GlassPage(Modifier.fillMaxSize().glassSource(), background) { content() }
                            GlassToastHost(messages, Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
                        }
                    }
                }
            }
        }
    }
}
