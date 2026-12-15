// SPDX-License-Identifier: AGPL-3.0-or-later
// Android adaptation of Coda's KaraokeGlyphRenderer and KaraokeGlyphVisualState.
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color as NativeColor
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.createBitmap
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val RestingLyricAlpha = .28f

/** One paragraph raster, no per-letter bitmaps or repeated shaping. See KaraokeLayout. */
internal class KaraokeRenderer private constructor(
    private val source: Bitmap,
    private val runs: List<KaraokeRun>,
    private val fontPixels: Float,
    private val padding: Int,
    private val rasterScale: Float,
) {
    private val scratch = MutableKaraokeGlyphPhase()
    private val bounds = RectF()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint(bitmapPaint)
    private val glowPaint = Paint(bitmapPaint).apply {
        colorFilter = PorterDuffColorFilter(NativeColor.WHITE, PorterDuff.Mode.SRC_IN)
    }
    private fun mask() = Paint().apply {
        shader = LinearGradient(0f, 0f, 1f, 0f, NativeColor.TRANSPARENT, NativeColor.WHITE, Shader.TileMode.CLAMP)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
    }
    private val inkMask = mask()
    private val glowMask = mask()
    private val gradientTransform = Matrix()
    private val glowRadius = fontPixels * .24f
    private val lightLayer = if (Build.VERSION.SDK_INT >= 31) GlowLayer(source.width, source.height, glowRadius) else null
    // One shared Gaussian silhouette on Android 8–11, including wrapped text. Never blur on each tick.
    private val softGlow by lazy(LazyThreadSafetyMode.NONE) { blurLyricMask(source, glowRadius) }
    private val softBounds = RectF()

    private var lastTime = Double.NaN

    fun draw(canvas: Canvas, time: Double, reducedMotion: Boolean, strength: Float = 1f, baseInk: Float = RestingLyricAlpha) {
        // An outgoing line fades from its own last displayed sample. The next
        // active line may already have a different time after a seek.
        val sample = if (time.isFinite()) time.also { lastTime = it } else lastTime
        val amount = if (sample.isFinite()) strength.coerceIn(0f, 1f) else 0f
        dimPaint.alpha = (baseInk.coerceIn(RestingLyricAlpha, 1f) * 255).roundToInt()
        val alpha = (dimPaint.alpha + (255 - dimPaint.alpha) * amount).roundToInt()
        bitmapPaint.alpha = alpha
        // Keep the unrevealed portion at its own opacity through the release.
        inkMask.alpha = 255 - (dimPaint.alpha * 255f / alpha).roundToInt()
        var hasGlow = false
        var dim = true
        var bright = true
        for (i in runs.indices) {
            val run = runs[i]
            run.evaluate(if (amount == 0f) Double.NEGATIVE_INFINITY else sample, reducedMotion, scratch)
            val phase = run.phase
            if (amount < 1f) {
                phase.lift *= amount
                phase.emphasis *= amount
                phase.glow *= amount
            }
            if (phase.isGlowing) hasGlow = true
            if (phase.reveal != 0f || phase.lift != 0f || phase.emphasis != 0f) dim = false
            if (phase.reveal != 1f || phase.lift != 0f || phase.emphasis != 0f) bright = false
        }
        val save = canvas.save()
        if (rasterScale != 1f) canvas.scale(1f / rasterScale, 1f / rasterScale)
        canvas.translate(-padding.toFloat(), -padding.toFloat())
        if (dim || bright && !hasGlow) {
            canvas.drawBitmap(source, 0f, 0f, if (dim) dimPaint else bitmapPaint)
        } else {
            if (hasGlow) {
                if (Build.VERSION.SDK_INT >= 31 && lightLayer != null && canvas.isHardwareAccelerated)
                    lightLayer.draw(canvas) { drawRuns(it, glow = true, soft = false) }
                else drawRuns(canvas, glow = true, soft = true)
            }
            drawRuns(canvas, glow = false, soft = false)
        }
        canvas.restoreToCount(save)
    }

    private fun drawRuns(canvas: Canvas, glow: Boolean, soft: Boolean) {
        for (i in runs.indices) {
            val run = runs[i]
            val phase = run.phase
            if (glow && !phase.isGlowing) continue
            bounds.set(run.crop)
            val moved = phase.lift != 0f || phase.emphasis != 0f
            if (moved) {
                canvas.save()
                canvas.translate(0f, -phase.lift * fontPixels * .065f)
                val scale = 1f + phase.emphasis * .075f * minOf(1f, fontPixels * 1.5f / bounds.width())
                if (scale != 1f) canvas.scale(scale, scale, bounds.centerX(), bounds.centerY())
            }
            val partial = phase.reveal > 0f && phase.reveal < 1f
            val region = if (!soft) bounds else softBounds.apply {
                set(bounds)
                inset(-glowRadius, -glowRadius)
                intersect(run.glowLeft, run.glowTop, run.glowRight, run.glowBottom)
            }
            // Fade the one shaped copy between .28 and 1. Painting dim then bright ink
            // twice changes antialias coverage at the last frame of every reveal.
            val layer = if (partial) canvas.saveLayer(region, null) else 0
            if (glow) {
                glowPaint.alpha = (phase.glow * .65f * 255).roundToInt()
                if (soft) {
                    canvas.save()
                    canvas.clipRect(region)
                    softGlow.draw(canvas, glowPaint)
                    canvas.restore()
                } else canvas.drawBitmap(source, run.crop, bounds, glowPaint)
            } else canvas.drawBitmap(source, run.crop, bounds, if (phase.reveal <= 0f) dimPaint else bitmapPaint)
            if (partial) {
                applyWipe(canvas, run, region, if (glow) glowMask else inkMask)
                canvas.restoreToCount(layer)
            }
            if (moved) canvas.restore()
        }
    }

    private fun applyWipe(canvas: Canvas, run: KaraokeRun, region: RectF, paint: Paint) {
        val feather = minOf(bounds.width() * .45f, fontPixels * .22f)
        val front = region.left - feather + (region.width() + 2 * feather) * run.phase.reveal
        gradientTransform.setScale((if (run.rtl) -2f else 2f) * feather, 1f)
        gradientTransform.postTranslate(if (run.rtl) region.right + region.left - front + feather else front - feather, 0f)
        requireNotNull(paint.shader).setLocalMatrix(gradientTransform)
        canvas.drawRect(region, paint)
    }

    @RequiresApi(31)
    private class GlowLayer(width: Int, height: Int, radius: Float) {
        private val padding = ceil(radius * 2 + 2).toInt()
        private val node = RenderNode("Karaoke glow").apply {
            setPosition(-padding, -padding, width + padding, height + padding)
            setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
        }

        fun draw(canvas: Canvas, record: (Canvas) -> Unit) {
            val layer = node.beginRecording()
            try {
                layer.translate(padding.toFloat(), padding.toFloat())
                record(layer)
            } finally {
                node.endRecording()
            }
            canvas.drawRenderNode(node)
        }
    }

    companion object {
        fun create(
            text: TextLayoutResult, timings: List<KaraokeGlyphTiming>, fontPixels: Float,
        ): KaraokeRenderer? {
            val (width, height) = text.size
            if (timings.isEmpty() || width <= 0 || height <= 0 || !fontPixels.isFinite() || fontPixels <= 0f) return null
            // Keep one shaped paragraph and the original display cadence at
            // large accessibility sizes. Only the bounded backing raster scales.
            val margin = ceil(fontPixels * .24f).toInt().coerceIn(1, 96)
            val scale = lyricRasterScale(width, height, margin)
            val padding = ceil(margin * scale).toInt()
            val w = ceil(width * scale).toInt() + 2 * padding
            val h = ceil(height * scale).toInt() + 2 * padding
            if (!canRasterizeLyrics(w, h)) return null
            // Both whole-paragraph and cropped draws use physical pixels, even
            // when a secondary display has a different density from the process.
            val image = createBitmap(w, h).apply { density = Bitmap.DENSITY_NONE }
            val canvas = Canvas(image)
            canvas.translate(padding.toFloat(), padding.toFloat())
            canvas.scale(scale, scale)
            text.multiParagraph.paint(ComposeCanvas(canvas), color = Color.White)
            val runs = KaraokeLayout.shape(text, image, padding, timings, scale)
            if (runs.isEmpty()) return null
            return KaraokeRenderer(image, runs, fontPixels * scale, padding, scale)
        }
    }
}

internal class LyricBlurMask(private val bitmap: Bitmap, left: Int, top: Int) {
    val bounds = RectF(left.toFloat(), top.toFloat(), (left + bitmap.width).toFloat(), (top + bitmap.height).toFloat())

    fun draw(canvas: Canvas, paint: Paint) {
        canvas.drawBitmap(bitmap, null, bounds, paint)
    }
}

internal fun blurLyricMask(bitmap: Bitmap, radius: Float, left: Int = 0, top: Int = 0): LyricBlurMask {
    val origin = IntArray(2)
    val paint = Paint().apply { maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL) }
    val mask = bitmap.extractAlpha(paint, origin)
    return LyricBlurMask(mask, left + origin[0], top + origin[1])
}

internal fun canRasterizeLyrics(width: Int, height: Int): Boolean =
    width in 1..8192 && height in 1..8192 && width.toLong() * height <= 2_500_000

internal fun lyricRasterScale(width: Int, height: Int, margin: Int): Float {
    if (canRasterizeLyrics(width + 2 * margin, height + 2 * margin)) return 1f
    val w = width.toDouble() + margin * 2
    val h = height.toDouble() + margin * 2
    // Allow for rounding the bounds and each edge of the margin separately.
    return minOf(8188.0 / maxOf(w, h), kotlin.math.sqrt(2_440_000.0 / (w * h))).toFloat()
}
