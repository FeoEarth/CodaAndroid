// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics

/** Retain the current destination until the last exit frame, including a back press during entry. */
internal class PanelMotion(val progress: State<Float>, val closing: Boolean, val close: () -> Unit)

/** Keep actions such as saving and downloading from firing again during the last exit frames. */
internal fun Modifier.blockWhileClosing(motion: PanelMotion?): Modifier {
    return if (motion?.closing == true) inactivePage() else this
}

/** Outgoing pages remain composed for drawing but cannot accept a second tap or stray focus. */
internal fun Modifier.inactivePage(): Modifier = clearAndSetSemantics {}
    .focusProperties { canFocus = false }
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

@Composable
internal fun rememberPanelMotion(dismiss: () -> Unit): PanelMotion {
    val reduced = LocalReducedMotion.current
    val finished by rememberUpdatedState(dismiss)
    var closing by remember { mutableStateOf(false) }
    val progress = remember { Animatable(if (reduced) 1f else 0f) }
    val exiting = closing
    LaunchedEffect(exiting, reduced) {
        when {
            reduced -> progress.snapTo(if (exiting) 0f else 1f)
            exiting -> progress.animateTo(0f, tween(205, easing = FastOutLinearInEasing))
            else -> progress.animateTo(1f, tween(305, easing = LinearOutSlowInEasing))
        }
        if (exiting) finished()
    }
    return remember(reduced, closing) {
        PanelMotion(progress.asState(), closing) {
            if (reduced) finished() else closing = true
        }
    }
}
