// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal val TvShelfInset = 12.dp

/** Measured after overscan and navigation. Keep a partial next cover in view. */
internal class TvShelfLayout(width: Dp, height: Dp) {
    val gap = (width * .02f).coerceIn(12.dp, 20.dp)
    private val available = (width - TvShelfInset * 2).coerceAtLeast(1.dp)
    private fun cell(preferred: Dp, minimum: Dp): Dp {
        val minimumCount = if (available >= minimum * 2 + gap) 2 else 1
        val count = ((available + gap) / (preferred + gap)).roundToInt().coerceAtLeast(minimumCount)
        return ((available + gap) / (count + .28f) - gap).coerceIn(minimum, preferred * 1.14f)
    }
    val cover = cell(150.dp, 120.dp)
    val featureWidth = minOf(cell(182.dp, 144.dp), (height * .49f).coerceIn(144.dp, 224.dp))
    val featureHeight = featureWidth * (334f / 250f)
    val songWidth = (available + gap) / ((available + gap) / 280.dp).toInt().coerceAtLeast(1) - gap
    val songRows = if (height >= 340.dp) 3 else 2
}

internal val LocalTvShelfLayout = staticCompositionLocalOf<TvShelfLayout> { error("Missing TV shelf bounds") }

@Composable
internal fun TvBrowseViewport(modifier: Modifier, content: @Composable () -> Unit) {
    BoxWithConstraints(modifier) {
        val layout = remember(maxWidth, maxHeight) { TvShelfLayout(maxWidth, maxHeight) }
        CompositionLocalProvider(LocalTvShelfLayout provides layout, content = content)
    }
}

/** Reuse the collection color cache. Fast D-pad traversal never starts a lookup per key repeat. */
@Composable
internal fun TvBrowseBackdrop(artwork: () -> String?) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkAppearance()
    val reduced = LocalReducedMotion.current
    val target = if (LocalTvEnvironment.current.lowEndTv) null else artwork()
    var settled by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(target) {
        if (target != null) delay(240)
        settled = target
    }
    val palette = rememberDetailAppearance(settled, dark)
    val neutral = if (dark) Color(0xFF414569) else Color(0xFFA9B5E6)
    val tint = animateColorAsState(
        if (palette.artwork == null) neutral else palette.background,
        if (reduced) snap() else tween(520), label = "TV artwork tint",
    )
    Spacer(Modifier.fillMaxSize().drawWithCache {
        val maxDim = size.maxDimension.coerceAtLeast(1f)
        val glow = Brush.radialGradient(
            listOf(colors.primary.copy(alpha = if (dark) .09f else .05f), Color.Transparent),
            center = Offset(size.width * .8f, 0f), radius = maxDim * .72f,
        )
        val tintCenter = Offset(size.width * .28f, size.height * .28f)
        val tintRadius = maxDim * .9f
        val tintAlpha = if (dark) .34f else .14f
        var cachedColor = Color.Unspecified
        var cachedLight: Brush? = null
        onDrawBehind {
            drawRect(colors.background)
            val currentTint = tint.value
            val light = if (cachedLight != null && currentTint == cachedColor) {
                cachedLight!!
            } else {
                cachedColor = currentTint
                Brush.radialGradient(
                    listOf(currentTint.copy(alpha = tintAlpha), Color.Transparent),
                    center = tintCenter, radius = tintRadius,
                ).also { cachedLight = it }
            }
            drawRect(light)
            drawRect(glow)
        }
    })
}
