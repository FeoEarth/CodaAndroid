// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun CodaAction(
    onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    prominent: Boolean = false, selected: Boolean? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val pressed by interactions.collectIsPressedAsState()
    val reduced = LocalReducedMotion.current
    val scale by animateFloatAsState(if (pressed && !reduced) .95f else 1f,
        if (reduced) snap() else CodaMotion.press, label = "Action press")
    val action = if (selected == null) Modifier.clickable(interactions, indication = null, enabled = enabled,
        role = Role.Button, onClick = onClick)
    else Modifier.selectable(selected, interactions, indication = null, enabled = enabled, role = Role.RadioButton, onClick = onClick)
    val tint = when {
        prominent -> CodaRed
        selected == true -> colors.primary.copy(alpha = .18f)
        else -> Color.Transparent
    }
    val ink = when {
        prominent -> Color.White
        selected == true -> colors.primary
        else -> colors.onSurface
    }
    Box(modifier.then(action).graphicsLayer {
        scaleX = scale
        scaleY = scale
        alpha = if (enabled) 1f else .46f
    }.background(tint, CircleShape).then(if (focused) Modifier.border(2.dp, colors.primary, CircleShape) else Modifier)) {
        CompositionLocalProvider(LocalContentColor provides ink) {
            Row(Modifier.align(Alignment.Center).heightIn(min = 44.dp).padding(horizontal = 15.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                content = content)
        }
    }
}

@Composable
internal fun CodaFilter(
    selected: Boolean, onClick: () -> Unit, leadingIcon: (@Composable () -> Unit)? = null, label: @Composable () -> Unit,
) = CodaAction(onClick, selected = selected) {
    leadingIcon?.invoke()
    label()
}

@Composable
internal fun CodaCheck(checked: Boolean) {
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        val mark = if (checked) Modifier.background(CodaRed, CircleShape)
            else Modifier.border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape)
        Box(Modifier.size(24.dp).then(mark)) {
            if (checked) Icon(Icons.Default.Check, null, Modifier.align(Alignment.Center).size(17.dp), tint = Color.White)
        }
    }
}
