// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Equal segments when possible. Give long plugin names their minimum first,
 * then share any remaining space without rounding past the viewport. */
internal fun searchScopeWidths(minimums: List<Int>, viewport: Int): List<Int> {
    val widths = minimums.toMutableList()
    var room = viewport
    minimums.indices.sortedByDescending { minimums[it] }.forEachIndexed { index, tab ->
        widths[tab] = maxOf(minimums[tab], room / (minimums.size - index))
        room -= widths[tab]
    }
    return widths
}

internal fun searchScopeScroll(start: Int, width: Int, viewport: Int, current: Int): Int =
    current.coerceIn((start + width - viewport).coerceIn(0, start), start)

@Composable
internal fun SearchScopePicker(
    providers: List<MusicProvider>, selected: MusicProvider?, modifier: Modifier, select: (MusicProvider?) -> Unit,
) {
    val choices = listOf(null) + providers
    val labels = choices.map { it?.shortLabel ?: "综合" }
    val index = choices.indexOf(selected).coerceAtLeast(0)
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val style = LocalTextStyle.current.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    val markSize = 14.dp
    val gap = 4.dp
    val measurer = rememberTextMeasurer()
    val minimums = remember(labels, style, measurer, density) {
        with(density) {
            labels.mapIndexed { i, label ->
                val text = measurer.measure(label, style, maxLines = 1, softWrap = false)
                val leading = if (i == 0) 0 else markSize.roundToPx() + gap.roundToPx()
                maxOf(48.dp.roundToPx(), text.size.width + leading + 20.dp.roundToPx())
            }
        }
    }
    val reduced = LocalReducedMotion.current
    val scroll = rememberScrollState()
    BoxWithConstraints(modifier.fillMaxWidth().clip(RoundedCornerShape(9.dp))
        .background(colors.onSurface.copy(alpha = .08f)).padding(2.dp)) {
        val viewport = constraints.maxWidth
        val widths = remember(minimums, viewport) { searchScopeWidths(minimums, viewport) }
        val start = widths.take(index).sum()
        val width = widths[index]
        LaunchedEffect(index, widths, viewport) {
            val target = searchScopeScroll(start, width, viewport, scroll.value)
            if (target != scroll.value) {
                if (reduced) scroll.scrollTo(target) else scroll.animateScrollTo(target)
            }
        }
        val animation = if (reduced) snap<Int>() else tween<Int>(220)
        val offset = animateIntAsState(start, animation, label = "Search platform")
        val size = animateIntAsState(width, animation, label = "Search platform width")
        Box(Modifier.horizontalScroll(scroll)) {
            Spacer(Modifier.matchParentSize().layout { child, bounds ->
                val pill = child.measure(Constraints.fixed(size.value, bounds.maxHeight))
                layout(bounds.maxWidth, bounds.maxHeight) { pill.placeRelative(offset.value, 0) }
            }.background(colors.surface, RoundedCornerShape(7.dp)))
            Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
                choices.forEachIndexed { i, provider ->
                    val active = i == index
                    Row(Modifier.width(with(density) { widths[i].toDp() }).heightIn(min = 48.dp)
                        .tvControlOutline().selectable(active, role = Role.Tab) { select(provider) }.padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically) {
                        val ink = if (active) colors.onSurface else colors.onSurfaceVariant
                        if (provider != null) Icon(PlatformMarks[provider], null, Modifier.size(markSize),
                            tint = platformTint(provider, ink, colors.surface))
                        Text(labels[i], style = style, maxLines = 1, softWrap = false, color = ink,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}
