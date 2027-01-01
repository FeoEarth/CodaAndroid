// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Coda 0.1.7 ButtonStyles. Transform only the drawing, never the hit area or layout. */
internal enum class PressFeedback(val scale: Float, val dim: Float) {
    Card(.96f, .15f), Segment(.95f, .12f), Header(.97f, .5f), Action(.90f, .30f), Row(1f, 0f), Transport(.90f, 0f),
}

internal val CodaEaseOut = CubicBezierEasing(0f, 0f, .58f, 1f)
internal val CodaEaseInOut = CubicBezierEasing(.42f, 0f, .58f, 1f)

@Composable
internal fun pressIndication(
    style: PressFeedback, ink: Color = LocalContentColor.current, diameter: Dp = 44.dp,
): IndicationNodeFactory = PressIndication(style, ink, diameter, LocalReducedMotion.current, LocalTvEnvironment.current.active)

private data class PressIndication(
    val style: PressFeedback, val ink: Color, val diameter: Dp, val reduced: Boolean, val tv: Boolean,
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource) = PressNode(interactionSource, this)
}

// The clickable creates a node lazily. Idle list items need no animation clock or graphics layer.
private class PressNode(
    private val source: InteractionSource, private val effect: PressIndication,
) : Modifier.Node(), DrawModifierNode {
    private var amount by mutableFloatStateOf(0f)
    private var focused by mutableStateOf(false)
    private var hovering by mutableStateOf(false)
    private var press: PressInteraction.Press? = null
    private var motion: Job? = null
    private var release: CompletableDeferred<Unit>? = null
    private var dim: Paint? = null

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collect { event ->
                when (event) {
                    is PressInteraction.Press -> {
                        press = event
                        motion?.cancel()
                        if (effect.reduced) amount = 1f else {
                            val up = CompletableDeferred<Unit>()
                            release = up
                            motion = coroutineScope.launch {
                                move(true)
                                up.await()
                                move(false)
                            }
                        }
                    }
                    is PressInteraction.Release -> end(event.press, completed = true)
                    is PressInteraction.Cancel -> end(event.press, completed = false)
                    is FocusInteraction.Focus -> focused = true
                    is FocusInteraction.Unfocus -> focused = false
                    is HoverInteraction.Enter -> hovering = true
                    is HoverInteraction.Exit -> hovering = false
                }
            }
        }
    }

    private fun end(origin: PressInteraction.Press, completed: Boolean) {
        if (press !== origin) return
        press = null
        // Scrollables can send press and release together. A tap finishes the dip,
        // while cancellation and a new press interrupt the whole sequence.
        if (effect.reduced) amount = 0f
        else if (completed) release?.complete(Unit)
        else {
            motion?.cancel()
            if (amount != 0f) motion = coroutineScope.launch { move(false) }
        }
        release = null
    }

    private suspend fun move(down: Boolean) {
        val spec = when (effect.style) {
            PressFeedback.Row -> tween<Float>(if (down) 80 else 350, easing = CodaEaseOut)
            PressFeedback.Transport -> tween(if (down) 100 else 240, easing = CodaEaseOut)
            else -> if (down) tween<Float>(120, easing = CodaEaseOut)
                else spring(dampingRatio = .7f, stiffness = 322f, visibilityThreshold = .001f)
        }
        animate(amount, if (down) 1f else 0f, animationSpec = spec) { value, _ -> amount = value }
    }

    override fun onDetach() = resetFeedback()
    override fun onReset() = resetFeedback()

    private fun resetFeedback() {
        motion?.cancel()
        motion = null
        release = null
        press = null
        amount = 0f
        focused = false
        hovering = false
    }

    override fun ContentDrawScope.draw() {
        val progress = amount
        val style = effect.style
        val tv = effect.tv
        val highlight = maxOf(
            if (focused) (if (tv) .20f else .13f) else if (hovering) (if (tv) .10f else .05f) else 0f,
            progress * when (style) {
                PressFeedback.Row -> .08f
                PressFeedback.Transport -> .10f
                else -> 0f
            },
        )
        if (highlight > 0f) {
            val tint = effect.ink.copy(alpha = effect.ink.alpha * highlight)
            if (style == PressFeedback.Transport) {
                val radius = minOf(size.minDimension, effect.diameter.toPx()) * .5f
                drawCircle(tint, if (effect.reduced) radius else radius * (1f - .06f * progress))
            } else drawRoundRect(tint, cornerRadius = CornerRadius((if (tv) 14 else 10).dp.toPx()))
        }
        if (progress == 0f || style == PressFeedback.Row) {
            drawContent()
        } else {
            val anchor = if (style == PressFeedback.Header)
                Offset(if (layoutDirection == LayoutDirection.Rtl) size.width else 0f, center.y) else center
            val factor = if (effect.reduced) 1f else 1f - (1f - style.scale) * progress
            scale(factor, factor, anchor) {
                val opacity = 1f - style.dim * progress
                if (opacity >= 1f) this@draw.drawContent() else {
                    val paint = dim ?: Paint().also { dim = it }
                    paint.alpha = opacity
                    drawContext.canvas.withSaveLayer(size.toRect().inflate(12.dp.toPx()), paint) {
                        this@draw.drawContent()
                    }
                }
            }
        }
        if (tv && (focused || hovering)) {
            val ringAlpha = if (focused) .88f else .34f
            val strokePx = (if (focused) 2.2f else 1.2f).dp.toPx()
            val ringColor = effect.ink.copy(alpha = effect.ink.alpha * ringAlpha)
            if (style == PressFeedback.Transport) {
                val radius = (minOf(size.minDimension, effect.diameter.toPx()) * .5f - strokePx * .5f).coerceAtLeast(1f)
                drawCircle(ringColor, radius, style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokePx))
            } else {
                drawRoundRect(
                    color = ringColor,
                    cornerRadius = CornerRadius(14.dp.toPx()),
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = strokePx),
                )
            }
        }
    }
}
