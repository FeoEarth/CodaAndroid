// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.snap
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt

/** The rail, snap points and label centres all use this axis, including the two ends. */
internal class SliderAxis(val width: Int, labels: Int, thumbRadius: Int, labelInset: Int, val rtl: Boolean) {
    val inset = if (labels < 2) thumbRadius else (width / (2 * labels)).coerceIn(thumbRadius, labelInset)
    val span = (width - inset * 2).coerceAtLeast(1)
    fun x(fraction: Float): Float = inset + span * if (rtl) 1f - fraction else fraction
    fun fraction(x: Float): Float {
        val start = ((x - inset) / span).coerceIn(0f, 1f)
        return if (rtl) 1f - start else start
    }
}

internal class SliderScale(val range: IntRange, val step: Int) {
    private val distance = range.last - range.first
    init {
        require(step > 0 && distance > 0 && distance % step == 0)
    }
    val intervals = distance / step
    fun fraction(value: Int) = (value.coerceIn(range) - range.first) / distance.toFloat()
    fun at(fraction: Float) = range.first + (fraction.coerceIn(0f, 1f) * intervals).roundToInt() * step
    fun nearest(value: Float) = at((value - range.first) / distance)
}

/**
 * A single adjustable accessibility node. Touch changes preview only, then commits on release.
 * A vertical scroll or a cancelled gesture restores the preview without writing a preference.
 */
@Composable
internal fun CodaSlider(
    value: Int, valueRange: IntRange, label: String, stateDescription: String,
    onValueChange: (Int) -> Unit, onValueChangeFinished: (Int) -> Unit,
    modifier: Modifier = Modifier, increment: Int = 1, tickLabels: List<String> = emptyList(), enabled: Boolean = true,
) {
    val scale = remember(valueRange, increment) { SliderScale(valueRange, increment) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val density = LocalDensity.current
    val radius = with(density) { 16.dp.roundToPx() }
    val maxInset = with(density) { 34.dp.roundToPx() }
    val count = tickLabels.size
    require(count != 1)
    fun axis(width: Int) = SliderAxis(width, count, radius, maxInset, rtl)
    val current by rememberUpdatedState(value.coerceIn(valueRange))
    val preview by rememberUpdatedState(onValueChange)
    val commit by rememberUpdatedState(onValueChangeFinished)
    var pressed by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val fraction = rememberRailPosition(scale.fraction(value))
    fun adjust(next: Int): Boolean {
        if (!enabled || next == current) return false
        preview(next)
        commit(next)
        return true
    }
    val gesture = if (!enabled) Modifier else Modifier.pointerInput(scale, count, rtl, density) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val geometry = axis(size.width)
            val original = current
            var pending = original
            var dragging = false
            var finished = false
            val delta = down.position.x - geometry.x(fraction.value)
            val grip = if (abs(delta) <= radius && down.position.y <= 34.dp.toPx()) delta else 0f
            pressed = true
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.isConsumed || change.id != down.id || size.width != geometry.width) break
                    val travel = change.position - down.position
                    if (!dragging && travel.getDistance() > viewConfiguration.touchSlop) {
                        if (abs(travel.y) >= abs(travel.x)) break
                        dragging = true
                    }
                    if (dragging || !change.pressed) {
                        change.consume()
                        val x = change.position.x - if (dragging) grip else 0f
                        val progress = geometry.fraction(x)
                        fraction.finger = progress
                        val next = scale.at(progress)
                        if (pending != next) {
                            pending = next
                            preview(next)
                        }
                    }
                    if (!change.pressed) {
                        finished = true
                        if (pending != original) commit(pending)
                        break
                    }
                }
            } finally {
                pressed = false
                if (fraction.dragging) fraction.release()
                if (!finished && pending != original) preview(original)
            }
        }
    }
    val tv = LocalTvEnvironment.current.active
    val colors = MaterialTheme.colorScheme
    val track = colors.onSurface.copy(alpha = .17f)
    val accent = colors.primary
    val middle = with(density) { (if (count == 0) 24.dp else 18.dp).roundToPx() }
    val tvOutline = if (tv && focused) {
        Modifier.border(2.dp, colors.onSurface.copy(alpha = .85f), RoundedCornerShape(14.dp))
    } else Modifier
    Layout(
        modifier = modifier.fillMaxWidth()
            .then(tvOutline)
            .graphicsLayer { alpha = if (enabled) 1f else .44f }
            .semantics(mergeDescendants = true) {
                contentDescription = label
                this.stateDescription = stateDescription
                progressBarRangeInfo = ProgressBarRangeInfo(current.toFloat(),
                    valueRange.first.toFloat()..valueRange.last.toFloat(), scale.intervals - 1)
                if (!enabled) disabled()
                else setProgress { it.isFinite() && adjust(scale.nearest(it)) }
            }
            .onKeyEvent { event ->
                if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                val next = when (event.key) {
                    Key.DirectionRight -> current + if (rtl) -increment else increment
                    Key.DirectionLeft -> current + if (rtl) increment else -increment
                    Key.DirectionUp -> if (tv) return@onKeyEvent false else current + increment
                    Key.DirectionDown -> if (tv) return@onKeyEvent false else current - increment
                    Key.MoveHome -> valueRange.first
                    Key.MoveEnd -> valueRange.last
                    else -> return@onKeyEvent false
                }
                val clamped = next.coerceIn(valueRange)
                if (tv && clamped == current && (event.key == Key.DirectionLeft || event.key == Key.DirectionRight)) {
                    // Let DPAD_LEFT at the minimum value return to the left sidebar in two-pane TV settings.
                    return@onKeyEvent event.key != Key.DirectionLeft
                }
                adjust(clamped)
                true
            }
            .onFocusChanged { focused = it.isFocused }.focusable(enabled).then(gesture),
        content = {
            GlassScene {
                Spacer(Modifier.glassSource()
                    .drawBehind {
                        val geometry = axis(size.width.roundToInt())
                        val center = middle.toFloat()
                        val height = 5.dp.toPx()
                        val start = geometry.x(0f)
                        val end = geometry.x(1f)
                        val selected = geometry.x(fraction.value)
                        fun rail(to: Float, color: Color) {
                            drawRoundRect(color, Offset(minOf(start, to), center - height / 2),
                                Size(abs(to - start), height), CornerRadius(height / 2))
                        }
                        rail(end, track)
                        rail(selected, accent)
                        repeat(count) { index ->
                            val ratio = index.toFloat() / (count - 1)
                            drawCircle(if (ratio < fraction.value) Color.White.copy(alpha = .86f)
                                else colors.onSurface.copy(alpha = .48f),
                                1.5.dp.toPx(), Offset(geometry.x(ratio), center))
                        }
                    })
                CompatibleGlassSurface(
                    if (focused) Modifier.border(2.dp, accent, CircleShape) else Modifier,
                    role = GlassRole.Handle, underlay = LocalInlineGlass.current, dragging = { pressed },
                )
            }
            tickLabels.forEachIndexed { index, tick ->
                val selected = scale.at(index.toFloat() / (count - 1)) == current
                Text(tick, Modifier.clearAndSetSemantics {}, textAlign = TextAlign.Center,
                    color = if (selected) accent else colors.onSurfaceVariant,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    fontSize = 11.sp, lineHeight = 14.sp)
            }
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val geometry = axis(width)
        val rail = children.first().measure(Constraints.fixed(width, middle * 2))
        val thumb = children[1].measure(Constraints.fixed(29.dp.roundToPx(), 20.dp.roundToPx()))
        // Long captions can borrow space beside shorter neighbours. At very large font
        // scales alternate rows before adjacent captions collide, keeping every centre fixed.
        val step = geometry.span / (count - 1).coerceAtLeast(1)
        val gap = 3.dp.roundToPx()
        val labels = children.drop(2).mapIndexed { index, child ->
            val cell = if (index == 0 || index == count - 1) geometry.inset * 2 else 2 * step - gap
            child.measure(Constraints(maxWidth = cell.coerceIn(1, width.coerceAtLeast(1))))
        }
        val stagger = (1 until count).any { labels[it - 1].width + labels[it].width > (step - gap) * 2 }
        val rowHeight = labels.maxOfOrNull { it.height } ?: 0
        val top = 33.dp.roundToPx()
        val bottom = top + rowHeight * if (stagger) 2 else 1
        layout(width, maxOf(48.dp.roundToPx(), bottom)) {
            rail.place(0, 0)
            thumb.place((geometry.x(fraction.value) - thumb.width / 2f).roundToInt(), middle - thumb.height / 2)
            labels.forEachIndexed { index, text ->
                val center = geometry.x(index.toFloat() / (count - 1))
                val y = if (stagger && index % 2 == 1) top + rowHeight else top
                text.place((center - text.width / 2f).roundToInt(), y)
            }
        }
    }
}
