// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

private enum class FlowNavigation { Hidden, Hover, Keys }

/** Only the toolbar animates. The live row and the flip overlay keep the same origin,
 * bounds, drag scale and animation clock across every navigation change. */
@Composable
internal fun TvCoverFlowStage(
    stage: FocusRequester, bar: FocusRequester, dark: Boolean, active: Boolean,
    horizontalInset: Dp, topInset: Dp, navigation: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    var mode by remember { mutableStateOf(FlowNavigation.Hidden) }
    var hovering by remember { mutableStateOf(false) }
    val revealed = mode != FlowNavigation.Hidden
    val reduced = LocalReducedMotion.current
    var placed by remember(revealed) { mutableStateOf(false) }
    fun returnToStage() {
        if (stage.tryTvFocus()) mode = FlowNavigation.Hidden
    }
    BackHandler(active && mode == FlowNavigation.Keys) { returnToStage() }
    LaunchedEffect(active, mode, placed) {
        if (active && placed && mode == FlowNavigation.Keys) bar.tryTvFocus()
    }
    LaunchedEffect(mode, hovering) {
        if (mode == FlowNavigation.Hover && !hovering) {
            delay(1400)
            mode = FlowNavigation.Hidden
        }
    }
    LaunchedEffect(active) {
        if (!active) mode = FlowNavigation.Hidden
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(CoverFlowReflection.floorColor(dark))) {
        val rail = if (maxWidth - horizontalInset * 2 < 700.dp) 44.dp else 52.dp
        val header = topInset + rail + 8.dp
        Column(Modifier.fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (!active || event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionUp, Key.Menu -> {
                        mode = FlowNavigation.Keys
                        true
                    }
                    Key.DirectionDown -> {
                        if (revealed) returnToStage()
                        true
                    }
                    else -> {
                        if (mode == FlowNavigation.Hover) mode = FlowNavigation.Hidden
                        false
                    }
                }
            }
            .pointerInput(active, header) {
                if (!active) return@pointerInput
                val trigger = (topInset + 18.dp).toPx()
                val bottom = header.toPx()
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pointer = event.changes.firstOrNull() ?: continue
                        if (event.type == PointerEventType.Exit) hovering = false
                        else if ((event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                            pointer.type == PointerType.Mouse && !pointer.pressed) {
                            val y = pointer.position.y
                            hovering = y <= bottom
                            if (y <= trigger && mode != FlowNavigation.Keys) mode = FlowNavigation.Hover
                        }
                    }
                }
            }) {
            Box(Modifier.fillMaxWidth().height(header).padding(top = topInset, start = horizontalInset, end = horizontalInset),
                contentAlignment = Alignment.TopCenter) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = revealed,
                    enter = if (reduced) EnterTransition.None else fadeIn(tween(155)) + slideInVertically(tween(190)) { -it },
                    exit = if (reduced) ExitTransition.None else fadeOut(tween(120)) + slideOutVertically(tween(155)) { -it },
                ) {
                    val gate = if (revealed) Modifier.onGloballyPositioned { placed = true }
                        else Modifier.inactivePage().tvFocusBlocked(true)
                    Box(gate.fillMaxWidth()) { navigation() }
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f).clipToBounds()) { content() }
        }
    }
}
