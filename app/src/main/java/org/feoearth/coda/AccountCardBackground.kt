// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.ceil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberAccountCardFlow(visible: Boolean): State<Double> {
    if (RuntimeSafety.mode.simpleGraphics) return remember { mutableDoubleStateOf(-1.0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val reduced = LocalReducedMotion.current
    val power = rememberFluidPower()
    val clock = remember { mutableDoubleStateOf(-1.0) }
    LaunchedEffect(lifecycle, visible, reduced, power) {
        if (reduced || power.lowPower || power.overheated) clock.doubleValue = -1.0
        if (!visible || reduced || power.lowPower || power.overheated) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = 0L
            while (true) withFrameNanos { now ->
                if (last == 0L || now - last >= 41_666_667L) {
                    if (last == 0L) {
                        if (clock.doubleValue < 0.0) clock.doubleValue = now / 1e9
                    } else {
                        clock.doubleValue += (now - last) / 1e9
                    }
                    last = now
                }
            }
        }
    }
    return clock
}

private data class AccountCloud(val color: Int, val opacity: Float, val w: Float, val h: Float, val blur: Float,
    val x: Float, val y: Float, val angle: Float, val dx: Float, val dy: Float, val swing: Float,
    val periodX: Double, val periodY: Double, val periodZ: Double)

private val clouds = listOf(
    AccountCloud(0, 1f, 1.1f, .26f, 26f, -.22f, -.24f, 28f, 52f, 34f, 16f, 7.5, 6.1, 9.7),
    AccountCloud(3, .9f, .8f, .3f, 24f, -.25f, -.02f, -18f, 64f, 40f, 20f, 8.3, 6.7, 10.9),
    AccountCloud(2, 1f, .5f, .11f, 16f, .16f, -.06f, -14f, 58f, 46f, 28f, 6.7, 7.9, 8.9),
    AccountCloud(0, .85f, .95f, .12f, 24f, .02f, .17f, -24f, 60f, 38f, 18f, 9.1, 7.1, 10.1),
)

private object AccountCloudTextures {
    private val images = linkedMapOf<List<Color>, List<ImageBitmap>>()

    @Synchronized
    fun load(palette: List<Color>): List<ImageBitmap> = images.getOrPut(palette) {
        if (images.size >= 8) images.remove(images.keys.first())
        clouds.map { cloud ->
            val width = cloud.w * 250f
            val height = cloud.h * 334f
            val margin = cloud.blur * 3
            val bitmap = Bitmap.createBitmap(ceil((width + margin * 2) / 4).toInt(),
                ceil((height + margin * 2) / 4).toInt(), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.scale(.25f, .25f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = palette[cloud.color].copy(alpha = cloud.opacity).toArgb()
                maskFilter = BlurMaskFilter(cloud.blur, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.drawOval(margin, margin, margin + width, margin + height, paint)
            bitmap.asImageBitmap()
        }
    }
}

private val CloudEase = CubicBezierEasing(.42f, 0f, .58f, 1f)

@Composable
internal fun Modifier.accountCardBackground(provider: MusicProvider, enabled: Boolean, clock: State<Double>): Modifier {
    val palette = pluginPalette(provider)
    if (RuntimeSafety.mode.simpleGraphics) {
        val color = palette[1]
        return drawWithCache { onDrawBehind { drawRect(if (enabled) color else muted(color)) } }
    }
    val images = produceState(emptyList<ImageBitmap>(), palette, enabled) {
        value = if (enabled) withContext(Dispatchers.Default) { AccountCloudTextures.load(palette) } else emptyList()
    }
    return drawWithCache {
        val start = if (enabled) palette[1] else muted(palette[1])
        val end = if (enabled) palette[3] else muted(palette[2])
        val backing = Brush.verticalGradient(listOf(start, end))
        val shade = Brush.verticalGradient(.5f to palette[0].copy(alpha = 0f), 1f to palette[2].copy(alpha = .55f))
        val scale = maxOf(size.width / 250f, size.height / 334f)
        onDrawBehind {
            drawRect(backing)
            if (enabled) {
                val time = clock.value
                fun swing(amount: Float, period: Double, shift: Double): Float {
                    if (time < 0) return 0f
                    val phase = ((time + provider.ordinal * 7.4 + shift) % (period * 2) / period).toFloat()
                    val eased = CloudEase.transform(if (phase <= 1f) phase else 2f - phase)
                    return amount * (2 * eased - 1)
                }
                images.value.forEachIndexed { index, bitmap ->
                    val cloud = clouds[index]
                    val center = Offset(size.width / 2 + scale * (250f * cloud.x + swing(cloud.dx, cloud.periodX, index * 2.3)),
                        size.height / 2 + scale * (334f * cloud.y + swing(cloud.dy, cloud.periodY, index * 3.91)))
                    withTransform({
                        translate(center.x, center.y)
                        rotate(cloud.angle + swing(cloud.swing, cloud.periodZ, index * 1.38), Offset.Zero)
                        scale(scale * 4f, scale * 4f, Offset.Zero)
                    }) { drawImage(bitmap, Offset(-bitmap.width / 2f, -bitmap.height / 2f)) }
                }
                drawRect(shade)
            }
        }
    }
}

private fun muted(color: Color): Color {
    val gray = color.red * .299f + color.green * .587f + color.blue * .114f
    return Color((gray + (color.red - gray) * .22f) * .82f, (gray + (color.green - gray) * .22f) * .82f,
        (gray + (color.blue - gray) * .22f) * .82f)
}
