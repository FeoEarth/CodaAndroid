// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

internal fun segmentAt(x: Float, width: Int, count: Int, rtl: Boolean): Int {
    return railPosition(x, width, count, rtl).roundToInt()
}

@Composable
internal fun CodaSegmentedControl(
    options: List<String>, selected: Int, label: String,
    modifier: Modifier = Modifier, enabled: Boolean = true, glass: Boolean = true, onSelect: (Int) -> Unit,
) {
    require(selected in options.indices)
    val count = options.size
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reduced = LocalReducedMotion.current
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val position = rememberRailPosition(selected.toFloat(), count)
    val current by rememberUpdatedState(selected)
    val commit by rememberUpdatedState(onSelect)
    val active by remember(position, selected) { derivedStateOf { position.finger?.roundToInt() ?: selected } }
    val presses = remember(count) { List(count) { MutableInteractionSource() } }
    val selectedPress by presses[selected].collectIsPressedAsState()
    Box(modifier.fillMaxWidth().semantics { contentDescription = label }) {
        // LazyColumn gives the selector unlimited height. Measure the accessible text row
        // first, then give the track and glass an exact, nonzero height via matchParentSize.
        Box(Modifier.matchParentSize().padding(vertical = 3.dp)) {
            val track = Modifier
                .background(colors.onSurface.copy(alpha = if (dark) .11f else .09f), CircleShape)
            val pill = Modifier.matchParentSize().padding(3.dp).layout { child, bounds ->
                val cell = bounds.maxWidth.toFloat() / count
                val item = child.measure(Constraints.fixed(cell.roundToInt(), bounds.maxHeight))
                layout(bounds.maxWidth, bounds.maxHeight) {
                    item.placeRelative((cell * position.value).roundToInt(), 0)
                }
            }
            if (glass) {
                // Sample only the sibling rail. Capturing the scrolling parent could
                // replay a cached RenderNode containing the pill itself.
                GlassScene {
                    Spacer(Modifier.matchParentSize().glassSource().then(track))
                    CompatibleGlassSurface(pill, shape = CircleShape, role = GlassRole.Segment,
                        underlay = LocalInlineGlass.current, dragging = { position.dragging || selectedPress })
                }
            } else {
                Spacer(Modifier.matchParentSize().then(track))
                Spacer(pill.background(colors.primary.copy(alpha = .12f), CircleShape))
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 3.dp).selectableGroup()
            .pointerInput(count, rtl, enabled) {
                if (!enabled) return@pointerInput
                try {
                    detectHorizontalDragGestures(
                        onDragStart = { position.finger = railPosition(it.x, size.width, count, rtl) },
                        onHorizontalDrag = { change, _ ->
                            position.finger = railPosition(change.position.x, size.width, count, rtl)
                            change.consume()
                        },
                        onDragEnd = {
                            val next = position.value.roundToInt()
                            position.release()
                            if (next != current) commit(next)
                        },
                        onDragCancel = position::release,
                    )
                } finally { if (position.dragging) position.release() }
            }, verticalAlignment = Alignment.CenterVertically) {
            options.forEachIndexed { index, title ->
                val interaction = presses[index]
                val pressed by interaction.collectIsPressedAsState()
                val focused by interaction.collectIsFocusedAsState()
                val scale = animateFloatAsState(if (pressed && !reduced) .95f else 1f,
                    if (reduced) snap() else CodaMotion.press, label = "Segment press")
                Box(Modifier.weight(1f).heightIn(min = 48.dp)
                    .then(if (focused) Modifier.border(2.dp, colors.primary, CircleShape) else Modifier)
                    .selectable(enabled = enabled, selected = selected == index, interactionSource = interaction, indication = null,
                        role = Role.RadioButton) { if (selected != index) onSelect(index) }
                    .padding(horizontal = 4.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
                    Text(title, Modifier.graphicsLayer { scaleX = scale.value; scaleY = scale.value },
                        color = if (active == index) colors.onSurface else colors.onSurfaceVariant,
                        fontSize = 14.sp, lineHeight = 18.sp, textAlign = TextAlign.Center,
                        fontWeight = if (active == index) FontWeight.SemiBold else FontWeight.Normal)
                }
            }
        }
    }
}
