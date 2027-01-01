// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun KeyEvent.verticalDirection(): FocusDirection? {
    if (type != KeyEventType.KeyDown) return null
    return when (key) {
        Key.DirectionUp -> FocusDirection.Up
        Key.DirectionDown -> FocusDirection.Down
        else -> null
    }
}

/** Single-line editors consume up/down even when the caret cannot move vertically. */
@Composable
internal fun Modifier.tvFieldNavigation(singleLine: Boolean = true, value: TextFieldValue? = null): Modifier {
    if (!singleLine || !LocalTvEnvironment.current.active) return this
    val focus = LocalFocusManager.current
    return onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        val caret = value?.selection?.takeIf { it.collapsed }?.start
        when {
            event.key == Key.DirectionRight && value != null && caret == value.text.length -> focus.moveFocus(FocusDirection.Right)
            event.key == Key.DirectionLeft && caret == 0 -> focus.moveFocus(FocusDirection.Left)
            else -> event.verticalDirection()?.let { focus.moveFocus(it) } ?: false
        }
    }
}

/** Let normal focus search compose the next item first. Long notes and loading sections
 * can leave a viewport with no next control, so allow scrolling through those gaps too. */
@Composable
internal fun Modifier.tvListNavigation(state: LazyListState): Modifier {
    if (!LocalTvEnvironment.current.active) return this
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    return onKeyEvent { event ->
        val direction = event.verticalDirection() ?: return@onKeyEvent false
        val down = direction == FocusDirection.Down
        val scrollable = if (down) state.canScrollForward else state.canScrollBackward
        if (!scrollable) return@onKeyEvent false
        if (!focus.moveFocus(direction) && !state.isScrollInProgress) {
            val step = state.layoutInfo.viewportSize.height * .65f
            scope.launch { state.scrollBy(if (down) step else -step) }
        }
        true
    }
}

/** Decorate an existing clickable/selectable without adding a second focus stop or click handler. */
@Composable
internal fun Modifier.tvControlOutline(shape: Shape = RoundedCornerShape(10.dp)): Modifier {
    if (!LocalTvEnvironment.current.active) return this
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val ring = if (colors.isDarkAppearance()) androidx.compose.ui.graphics.Color.White else colors.primary
    return onFocusChanged { focused = it.isFocused }
        .then(if (focused && !TvRemoteCursor.visible) Modifier.border(2.dp, ring, shape) else Modifier)
}
