// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.toSize

internal enum class PlayerElement { Title, Artist, Previous, Playback, Next }
internal data class PlayerEndpoint(val layout: PlayerSharedLayout, val mini: Boolean)
internal val LocalPlayerEndpoint = compositionLocalOf<PlayerEndpoint?> { null }

/** Bounds are local to the fixed endpoint. The overlay applies the dock origin once. */
internal data class PlayerElementLayer(val bounds: Rect, val layer: GraphicsLayer)

internal class PlayerElementPositions {
    val dock = mutableStateMapOf<PlayerElement, PlayerElementLayer>()
    val player = mutableStateMapOf<PlayerElement, PlayerElementLayer>()
}

@Composable
internal fun Modifier.playerElement(element: PlayerElement): Modifier {
    val endpoint = LocalPlayerEndpoint.current ?: return this
    val shared = endpoint.layout
    if (!shared.usesSharedBounds || LocalReducedMotion.current) return this
    val mini = endpoint.mini
    val own = if (mini) shared.elements.dock else shared.elements.player
    val other = if (mini) shared.elements.player else shared.elements.dock
    val layer = rememberGraphicsLayer()
    fun unregister() {
        if (own[element]?.layer === layer) own.remove(element)
    }
    DisposableEffect(shared, mini, element, layer) { onDispose { unregister() } }
    return then(remember(shared, mini, element, layer) {
        Modifier.onGloballyPositioned { item ->
            val parent = if (mini) shared.cover.dockViewport else shared.cover.fullViewport
            val origin = if (parent?.isAttached == true && item.isAttached) parent.localPositionOf(item, Offset.Zero) else null
            if (origin != null && origin.x.isFinite() && origin.y.isFinite() && item.size.width > 0 && item.size.height > 0) {
                own[element] = PlayerElementLayer(Rect(origin, item.size.toSize()), layer)
            } else unregister()
        }.drawWithContent {
            // The spring never invalidates the recorded text/icon. Unmatched controls
            // stay in their original container and follow its normal fade.
            if (shared.motion.moving && shared.anchor != null && own[element]?.layer === layer && element in other) {
                layer.record { this@drawWithContent.drawContent() }
            } else drawContent()
        }
    })
}

/**
 * One drawing pass above both shells, below the cover. Matching labels and buttons
 * originally used linear fades and FillWidth / Center independently of the page fades.
 * Keeping their layers outside both clips also prevents the mid-transition blackout.
 */
@Composable
internal fun PlayerElementOverlay(shared: PlayerSharedLayout, modifier: Modifier) {
    Spacer(modifier.graphicsLayer().drawBehind {
        val origin = shared.anchor?.topLeft ?: return@drawBehind
        val open = shared.motion.frame.open
        val positions = shared.elements
        for (element in PlayerElement.entries) {
            val mini = positions.dock[element] ?: continue
            val full = positions.player[element] ?: continue
            val bounds = lerp(mini.bounds.translate(origin), full.bounds, open)
            if (shared.motion.settledOpen) {
                drawElement(full, bounds, open)
                drawElement(mini, bounds, 1f - open)
            } else {
                drawElement(mini, bounds, 1f - open)
                drawElement(full, bounds, open)
            }
        }
    })
}

private fun DrawScope.drawElement(source: PlayerElementLayer, target: Rect, opacity: Float) {
    val layer = source.layer
    if (opacity <= 0f || layer.isReleased) return
    layer.alpha = opacity
    layer.scaleX = target.width / source.bounds.width
    layer.scaleY = layer.scaleX
    layer.translationX = target.center.x - source.bounds.width / 2f
    layer.translationY = target.center.y - source.bounds.height / 2f
    drawLayer(layer)
}

/** The play triangle splits at the middle into two rounded pause bars. No swapped drawables. */
@Composable
internal fun PlaybackGlyph(playing: Boolean, size: Dp, tint: Color, announce: Boolean = true) {
    val amount = animateFloatAsState(if (playing) 1f else 0f,
        if (LocalReducedMotion.current) snap() else CodaMotion.press, label = "Play pause")
    val label = if (announce) {
        val description = stringResource(if (playing) R.string.media_pause else R.string.media_play)
        Modifier.semantics { contentDescription = description }
    } else Modifier
    Spacer(Modifier.size(size).then(label).drawWithCache {
            val path = Path()
            onDrawBehind {
                val t = amount.value.coerceIn(0f, 1f)
                val split = 12.25f - t * 2.25f
                val right = 12f + t * 2f
                val middle = 7f - 4f * t
                val end = 20.5f - 1.5f * t
                val tip = 11.2f - 8.2f * t
                path.rewind()
                path.moveTo(5f, 4.3f)
                path.quadraticTo(5f, 2.7f, 6.3f, 3f + .5f * (1 - t))
                path.lineTo(split - t, middle)
                path.quadraticTo(split, middle, split, middle + t)
                path.lineTo(split, 24 - middle - t)
                path.quadraticTo(split, 24 - middle, split - t, 24 - middle)
                path.lineTo(6.3f, 21f - .5f * (1 - t))
                path.quadraticTo(5f, 21.3f, 5f, 19.7f)
                path.close()
                path.moveTo(right, middle + t)
                path.quadraticTo(right, middle, right + t, middle)
                path.lineTo(end - 1f, tip)
                path.quadraticTo(end + 1f - t, tip + .8f * (1 - t), end, tip + .8f)
                path.lineTo(end, 24 - tip - .8f)
                path.quadraticTo(end + 1f - t, 24 - tip - .8f * (1 - t), end - 1f, 24 - tip)
                path.lineTo(right + t, 24 - middle)
                path.quadraticTo(right, 24 - middle, right, 24 - middle - t)
                path.close()
                scale(this.size.width / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) { drawPath(path, tint) }
            }
        })
}
