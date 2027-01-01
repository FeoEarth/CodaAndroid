// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/** One finger owns one axis. Keep partial steps across frames, but drop them on reversal. */
internal class TvPadSwipe(private val slop: Float, private val step: Float) {
    private var distance = Offset.Zero
    private var horizontal: Boolean? = null
    val dragging get() = horizontal != null

    private var cross = 0f
    private var lastStepAt = 0L

    fun move(delta: Offset, threshold: Float = step, time: Long = 0L): TvRemoteKey? {
        if (!dragging) {
            distance += delta
            if (distance.getDistance() <= slop) return null
            horizontal = abs(distance.x) >= abs(distance.y)
        } else {
            val previous = if (horizontal == true) distance.x else distance.y
            val change = if (horizontal == true) delta.x else delta.y
            val perpendicular = if (horizontal == true) delta.y else delta.x
            if (cross * perpendicular < 0) cross = 0f
            cross += perpendicular
            // Match Web's 42 dp axis unlock, without treating diagonal jitter as a turn.
            if (abs(cross) >= step * 42f / 32f && (abs(cross) > abs(change) * 1.75f || time - lastStepAt > 150)) {
                horizontal = horizontal != true
                distance = if (horizontal == true) Offset(cross, 0f) else Offset(0f, cross)
                cross = 0f
            } else {
                if (previous * change < 0) distance = Offset.Zero
                distance += delta
            }
        }
        val xAxis = horizontal == true
        val travel = if (xAxis) distance.x else distance.y
        val count = (abs(travel) / threshold).toInt().coerceAtMost(4)
        if (count == 0) return null
        cross = 0f
        lastStepAt = time
        val remainder = travel % threshold
        distance = if (xAxis) Offset(remainder, 0f) else Offset(0f, remainder)
        val key = if (xAxis) {
            if (travel > 0) "right" else "left"
        } else {
            if (travel > 0) "down" else "up"
        }
        return TvRemoteKey(key, count)
    }
}

/** Web uses CSS pixels per millisecond. Here the equivalent unit is dp per millisecond. */
internal class TvPadVelocity {
    private val samples = ArrayDeque<Pair<Long, Offset>>()
    private var velocity = Offset.Zero

    fun record(time: Long, positionDp: Offset): Float {
        samples.addLast(time to positionDp)
        while (samples.size > 2 && samples[1].first < time - 95) samples.removeFirst()
        if (samples.size < 2) return 32f
        val (first, origin) = samples.first()
        velocity = (positionDp - origin) / (time - first).coerceAtLeast(12).toFloat()
        return 40f - 22f * ((velocity.getDistance() - .25f) / .95f).coerceIn(0f, 1f)
    }

    fun coast(time: Long, key: String): List<Long> {
        if (samples.size < 2 || time - samples.last().first > 75) return emptyList()
        val speed = when (key) {
            "right" -> velocity.x
            "left" -> -velocity.x
            "down" -> velocity.y
            else -> -velocity.y
        }
        val count = when {
            speed >= 2.5f -> 4
            speed >= 1.8f -> 3
            speed >= 1.25f -> 2
            speed >= .78f -> 1
            else -> 0
        }
        var interval = (105f - speed * 18f).coerceIn(54f, 82f)
        return List(count) { interval.toLong().also { interval *= 1.38f } }
    }
}

@Composable
internal fun TvRemotePad(height: androidx.compose.ui.unit.Dp = 192.dp, showHint: Boolean = true,
    haptic: Boolean = true, sensitivity: Int = 100, onKey: (String, Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val send by rememberUpdatedState(onKey)
    val scope = rememberCoroutineScope()
    val reduced = LocalReducedMotion.current
    val coast = remember { mutableStateOf<Job?>(null) }
    var feedback by remember { mutableStateOf<TvRemoteKey?>(null) }
    var pulse by remember { mutableIntStateOf(0) }
    LaunchedEffect(pulse) {
        if (feedback != null) {
            delay(500L)
            feedback = null
        }
    }
    fun press(key: String, count: Int = 1) {
        if (haptic && key != "long_center") haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        feedback = TvRemoteKey(key, count)
        pulse++
        send(key, count)
    }

    val pad = ContinuousGlassShape(30.dp)
    val face = Brush.verticalGradient(listOf(colors.onSurface.copy(.115f), colors.onSurface.copy(.055f)))
    val selected = feedback?.key
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().height(height)
                .clip(pad).background(face).border(1.dp, colors.onSurface.copy(.07f), pad)
                .combinedClickable(
                    role = Role.Button, onLongClickLabel = "长按确认", onLongClick = { press("long_center") },
                    onClick = { press("center") },
                )
                .semantics { contentDescription = "确认" }
                .pointerInput(reduced, sensitivity) {
                    awaitEachGesture {
                        // Taps and holds belong to combinedClickable (including the four edges).
                        // Take over only after slop, before the surrounding page can scroll.
                        val down = awaitFirstDown(requireUnconsumed = false)
                        coast.value?.cancel()
                        val swipe = TvPadSwipe(viewConfiguration.touchSlop, 32.dp.toPx())
                        val velocity = TvPadVelocity()
                        var direction: String? = null
                        while (true) {
                            val change = awaitPointerEvent().changes.singleOrNull() ?: break
                            if (change.id != down.id || change.isConsumed) break
                            if (!change.pressed) {
                                val key = direction ?: break
                                if (!reduced) {
                                    val delays = velocity.coast(change.uptimeMillis, key)
                                    coast.value = scope.launch {
                                        for (wait in delays) {
                                            delay(wait)
                                            send(key, 1)
                                        }
                                    }
                                }
                                break
                            }
                            val threshold = velocity.record(change.uptimeMillis, change.position / density)
                            val step = swipe.move(change.positionChange(), threshold * density * 100f / sensitivity.coerceIn(50, 200), change.uptimeMillis)
                            if (swipe.dragging) change.consume()
                            if (step != null) {
                                direction = step.key
                                press(step.key, step.count)
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            @Composable
            fun Edge(key: String, label: String, alignment: Alignment, angle: Float) {
                val active = key == selected
                Box(
                    Modifier.align(alignment).size(minOf(56.dp, height / 3)).clip(CircleShape)
                        .background(if (active) colors.primary.copy(.13f) else Color.Transparent)
                        .combinedClickable(
                            role = Role.Button, onLongClickLabel = "长按确认", onLongClick = { press("long_center") },
                            onClick = { press(key) },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.KeyboardArrowUp, label, Modifier.size(29.dp).rotate(angle),
                        tint = if (active) colors.primary else colors.onSurface.copy(.55f))
                }
            }
            Edge("up", "向上", Alignment.TopCenter, 0f)
            Edge("down", "向下", Alignment.BottomCenter, 180f)
            Edge("left", "向左", Alignment.CenterStart, -90f)
            Edge("right", "向右", Alignment.CenterEnd, 90f)
            val pressed = selected == "center" || selected == "long_center"
            val ink = if (pressed) colors.primary else colors.onSurface
            Box(
                Modifier.size(minOf(58.dp, height / 3)).background(ink.copy(if (pressed) .14f else .035f), CircleShape)
                    .border(1.dp, ink.copy(if (pressed) .65f else .14f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Spacer(Modifier.size(9.dp).background(ink.copy(if (pressed) 1f else .38f), CircleShape))
            }
        }
        val hint = when (selected) {
            "up" -> "向上"
            "down" -> "向下"
            "left" -> "向左"
            "right" -> "向右"
            "center" -> "已确认"
            "long_center" -> "长按确认"
            else -> "滑动移动 · 轻点确认 · 长按菜单"
        }
        val count = feedback?.count ?: 1
        if (showHint) Text(if (count > 1) "$hint × $count" else hint, Modifier.padding(top = 6.dp), fontSize = 12.sp,
            lineHeight = 16.sp, color = if (selected != null) colors.primary else colors.onSurfaceVariant)
    }
}
