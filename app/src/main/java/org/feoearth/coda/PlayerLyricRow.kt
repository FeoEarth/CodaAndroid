// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.Canvas as NativeCanvas
import android.graphics.Paint
import android.os.Build
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Canvas as ComposeCanvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.createBitmap
import kotlin.math.roundToInt

private val LyricEaseOut = CubicBezierEasing(0f, 0f, .58f, 1f)
private val LyricBlurEasing = CubicBezierEasing(.33f, 0f, .2f, .1f)
private val LyricSnapSpec = snap<Float>()
private val LyricRowSpringSpec = spring<Float>(dampingRatio = .9f, stiffness = 100f, visibilityThreshold = .001f)
private val LyricBrowsingTweenSpec = tween<Float>(350, easing = LyricEaseOut)
private val LyricBlurTweenSpec = tween<Float>(120, easing = LyricBlurEasing)
private val LyricPressInTweenSpec = tween<Float>(100, easing = LyricEaseOut)
private val LyricPressOutTweenSpec = tween<Float>(380, easing = LyricEaseOut)
private val LyricSeekOutTweenSpec = tween<Float>(280, easing = LyricEaseOut)

private class CachedRowBlur {
    var radius = -1f
    var effect: BlurEffect? = null

    fun resolve(nextRadius: Float): BlurEffect? {
        if (nextRadius <= .01f) return null
        if (radius == nextRadius) return effect
        radius = nextRadius
        return BlurEffect(nextRadius, nextRadius, TileMode.Decal).also { effect = it }
    }
}

/** On O, give StaticLayout a styled run so line breaking and glyph bounds use the same
 * font metrics. The span changes no characters or UTF-16 indices in the timed text. */
internal fun TextMeasurer.measureLyric(
    text: String, size: Int, alignment: TextAlign, constraints: Constraints, balance: Boolean = false,
): TextLayoutResult {
    // Let StaticLayout balance TV line lengths without inserting characters into the timed text.
    val base = TextStyle(fontSize = size.sp, textAlign = alignment)
    val style = if (balance) base.copy(lineBreak = LineBreak.Heading) else base
    if (Build.VERSION.SDK_INT < 28) {
        return measure(AnnotatedString(text, SpanStyle(fontWeight = FontWeight.Bold)),
            style = style, constraints = constraints)
    }
    return measure(text, style = style.copy(fontWeight = FontWeight.Bold),
        constraints = constraints)
}

@Composable
internal fun PlayerLyricRow(
    line: LyricLine, timings: List<KaraokeGlyphTiming>, index: Int, distance: Int, active: Boolean,
    readings: List<KaraokeGlyphTiming>, singer: String?, browsing: Boolean, seekTarget: Boolean, fontSize: Int, width: Int, measurer: TextMeasurer,
    showTranslation: Boolean, showRomanization: Boolean, reduceMotion: Boolean, highContrast: Boolean,
    anchors: MutableMap<Int, LyricRowAnchor>, readingHeight: Int,
    suppressBlur: Boolean, readTime: () -> Double, scrollOffset: () -> Float, seek: () -> Unit,
) {
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val tvPureLyrics = LocalTvPureLyricsStyle.current.active
    val alignment = when {
        line.agent?.group == true -> TextAlign.Center
        line.agent?.flipped == true -> TextAlign.End
        tvPureLyrics -> TextAlign.Center
        else -> TextAlign.Start
    }
    val romanization = line.romanization?.takeIf { showRomanization }
    val translation = line.translation?.takeIf { showTranslation }
    val mainText = line.text.ifEmpty { "♪" }
    val spokenText = remember(mainText, translation, romanization, singer) {
        AnnotatedString(listOfNotNull(singer, romanization, mainText, translation).joinToString("\n"))
    }
    val readingSize = if (tvPureLyrics) (fontSize * 0.34f).roundToInt().coerceIn(19, 32) else 16
    val singerSize = if (tvPureLyrics) (fontSize * 0.27f).roundToInt().coerceIn(16, 26) else 14
    val translationSize = if (tvPureLyrics) (fontSize * 0.44f).roundToInt().coerceIn(24, 42) else 20
    // An annotation arriving later may change the row height, never the shaping or clocks of the lyric.
    val constraints = if (alignment == TextAlign.Start && !rtl) Constraints(maxWidth = width.coerceAtLeast(1))
        else Constraints.fixedWidth(width.coerceAtLeast(1))
    val tv = LocalTvEnvironment.current.active
    val main = remember(measurer, mainText, constraints, fontSize, density, alignment, rtl, tv) {
        measurer.measureLyric(mainText, fontSize, alignment, constraints, balance = tv)
    }
    val reading = remember(measurer, romanization, constraints, readingSize, density, alignment, rtl) {
        romanization?.let { measurer.measureLyric(it, readingSize, alignment, constraints) }
    }
    val ink = remember(measurer, main, reading, translation, width, density, singer, alignment, rtl, tvPureLyrics, fontSize) {
        LyricRowInk(
            singer = singer?.let { measurer.measureLyric(it, singerSize, alignment, constraints) },
            main = main,
            reading = reading,
            translation = translation?.let { measurer.measureLyric(it, translationSize, alignment, constraints) },
            width = width,
            readingGap = with(density) { (if (tvPureLyrics) (fontSize * 0.14f).roundToInt().coerceIn(6, 14) else 5).dp.roundToPx() },
            translationGap = with(density) { (if (tvPureLyrics) (fontSize * 0.18f).roundToInt().coerceIn(8, 18) else 7).dp.roundToPx() },
            translationBottom = with(density) { (if (tvPureLyrics) (fontSize * 0.10f).roundToInt().coerceIn(4, 10) else 4).dp.roundToPx() },
            shadowRadius = with(density) { (if (tvPureLyrics) (fontSize * 0.30f).coerceIn(16f, 28f) else 12f).dp.toPx() },
            glowAlpha = if (tvPureLyrics) 0.26f else 0.14f,
        )
    }
    val timed = timings.isNotEmpty()
    DisposableEffect(anchors, index, main, ink.mainTop, line.time, line.syllables, readingHeight) {
        val anchor = LyricRowAnchor(main, ink.mainTop, timings, readingHeight)
        anchors[index] = anchor
        onDispose { if (anchors[index] === anchor) anchors.remove(index) }
    }
    val bleed = with(density) { (fontSize.sp.toPx() * if (tvPureLyrics) .42f else .35f).roundToInt() }
    // Retain the final sample while the line leaves the active set. Drawing the
    // plain paragraph immediately would drop its lift and full brightness in one frame.
    val strength = animateFloatAsState(if (active) 1f else 0f,
        if (active || reduceMotion) LyricSnapSpec else LyricSeekOutTweenSpec, label = "Lyric release")
    // A progressive upgrade of the same active line starts at the opacity
    // already on screen. Do not flash the entire unplayed tail on a new row.
    val timedBaseAlpha = if (tvPureLyrics && active) .42f else RestingLyricAlpha
    val baseInk = animateFloatAsState(if (timed) timedBaseAlpha else 1f,
        if (reduceMotion || !active) LyricSnapSpec else LyricSeekOutTweenSpec, label = "Lyric timing upgrade")
    val karaoke = remember(main, line.time, line.syllables, density, fontSize, timed) {
        lazy(LazyThreadSafetyMode.NONE) {
            if (timed) KaraokeRenderer.create(main, timings, with(density) { fontSize.sp.toPx() }) else null
        }
    }
    val readingRenderer = remember(reading, line.time, line.romanizationSyllables, density, readingSize, readings.isNotEmpty()) {
        lazy(LazyThreadSafetyMode.NONE) {
            if (readings.isNotEmpty() && reading != null)
                KaraokeRenderer.create(reading, readings, with(density) { readingSize.sp.toPx() })
            else null
        }
    }
    val interactions = remember { MutableInteractionSource() }
    val tvFocus = tv && interactions.collectIsFocusedAsState().value
    val appearance = LyricRowAppearance.resolve(distance, active, browsing, seekTarget || tvFocus, highContrast, tvPureLyrics = tvPureLyrics)
    val rowOpacity = animateFloatAsState(appearance.alpha, when {
        reduceMotion -> LyricSnapSpec
        browsing -> LyricBrowsingTweenSpec
        else -> LyricRowSpringSpec
    }, label = "Lyric opacity")
    val scale = animateFloatAsState(appearance.scale, if (reduceMotion) LyricSnapSpec else LyricRowSpringSpec, label = "Lyric scale")
    val targetBlur = if (suppressBlur) 0f else appearance.blur
    val animatedBlur = animateFloatAsState(targetBlur, if (reduceMotion || suppressBlur) LyricSnapSpec else
        LyricBlurTweenSpec, label = "Lyric blur")

    val pressed by interactions.collectIsPressedAsState()
    val pressScale = animateFloatAsState(if (pressed && !reduceMotion) .96f else 1f,
        if (reduceMotion) LyricSnapSpec else if (pressed) LyricPressInTweenSpec else LyricPressOutTweenSpec, label = "Lyric press")
    val pressFill = animateFloatAsState(if (pressed || seekTarget || tvFocus) .12f else 0f,
        if (reduceMotion) LyricSnapSpec else if (pressed) LyricPressInTweenSpec else LyricSeekOutTweenSpec, label = "Lyric seek feedback")
    val cachedBlur = remember { CachedRowBlur() }

    Canvas(
        Modifier.fillMaxWidth().height(with(density) { ink.height.toDp() })
            .testTag("syncedLyricLine-$index")
            .semantics { selected = active; text = spokenText }
            .graphicsLayer { translationY = scrollOffset() }
            .clickable(interactionSource = interactions, indication = null, role = Role.Button,
                onClickLabel = "跳转到这句歌词", onClick = seek)
            .graphicsLayer {
                val p = pressScale.value
                scaleX = p
                scaleY = p
            }
            .drawBehind {
                val fill = pressFill.value
                if (fill > 0f) {
                    val pad = (if (tvPureLyrics) 14.dp else 8.dp).toPx()
                    drawRoundRect(Color.White.copy(alpha = fill), topLeft = Offset(0f, -pad),
                        size = Size(size.width, size.height + pad * 2), cornerRadius = CornerRadius(20.dp.toPx()))
                }
            }
            // Supply vertical space to the alpha/blur layer without changing
            // the measured row, pointer target or lazy-list spacing.
            .layout { measurable, constraints ->
                val height = constraints.maxHeight
                val child = measurable.measure(constraints.copy(
                    minHeight = height + 2 * bleed, maxHeight = height + 2 * bleed))
                layout(child.width, height) { child.place(0, -bleed) }
            }
            .graphicsLayer {
                alpha = rowOpacity.value.coerceIn(0f, 1f)
                transformOrigin = TransformOrigin(when {
                    alignment == TextAlign.Center -> .5f
                    rtl != (alignment == TextAlign.End) -> 1f
                    else -> 0f
                }, .5f)
                val s = scale.value
                scaleX = s
                scaleY = s
                val radius = if (suppressBlur) 0f else animatedBlur.value.dp.toPx()
                renderEffect = if (Build.VERSION.SDK_INT >= 31) cachedBlur.resolve(radius) else null
            },
    ) {
        drawIntoCanvas { canvas ->
            val amount = if (active) 1f else strength.value.coerceIn(0f, 1f)
            val renderer = if (active || amount > 0 && karaoke.isInitialized()) karaoke.value else null
            val ruby = if (active || amount > 0 && readingRenderer.isInitialized()) readingRenderer.value else null
            val blur = if (Build.VERSION.SDK_INT < 31 && !suppressBlur && !active && renderer == null && ruby == null)
                animatedBlur.value.dp.toPx() else 0f
            canvas.save()
            canvas.translate(0f, bleed.toFloat())
            if (blur <= .01f || !ink.drawLegacyBlur(canvas.nativeCanvas, blur, targetBlur.dp.toPx(), timed)) {
                val time = if (active && (renderer != null || ruby != null)) readTime() else Double.NaN
                ink.draw(canvas, active, timed, renderer, time, reduceMotion, ruby, amount, baseInk.value)
            }
            canvas.restore()
        }
    }
}

private class LyricRowInk(
    val main: TextLayoutResult,
    val reading: TextLayoutResult?,
    private val singer: TextLayoutResult?,
    private val translation: TextLayoutResult?,
    private val width: Int,
    readingGap: Int,
    translationGap: Int,
    translationBottom: Int,
    shadowRadius: Float,
    glowAlpha: Float = .14f,
) {
    private val readingTop = singer?.let { it.size.height + readingGap } ?: 0
    val mainTop = readingTop + (reading?.let { it.size.height + readingGap } ?: 0)
    private val translationTop = mainTop + main.size.height + translationGap
    val height = translation?.let { translationTop + it.size.height + translationBottom } ?: mainTop + main.size.height
    private val shadow = Shadow(Color.White.copy(alpha = glowAlpha), blurRadius = shadowRadius)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { color = android.graphics.Color.WHITE }
    private var restingMask: Bitmap? = null
    private var blurredMask: LyricBlurMask? = null
    private var maskRadius = 0f
    private var maskTimed = false

    fun draw(canvas: ComposeCanvas, active: Boolean, timed: Boolean, karaoke: KaraokeRenderer?, time: Double, reduced: Boolean,
        ruby: KaraokeRenderer? = null, strength: Float = 0f, baseInk: Float = RestingLyricAlpha) {
        val annotation = Color.White.copy(alpha = .25f + .51f * strength)
        val glow = shadow.takeIf { active && !timed }
        singer?.multiParagraph?.paint(canvas, color = annotation)
        if (reading != null) {
            canvas.save()
            canvas.translate(0f, readingTop.toFloat())
            if (ruby != null) ruby.draw(canvas.nativeCanvas, time, reduced, strength)
            else reading.multiParagraph.paint(canvas, color = annotation, shadow = glow)
            canvas.restore()
        }
        canvas.save()
        canvas.translate(0f, mainTop.toFloat())
        if (karaoke != null) karaoke.draw(canvas.nativeCanvas, time, reduced, strength, baseInk)
        else main.multiParagraph.paint(canvas, color = Color.White.copy(alpha = if (timed) baseInk else 1f), shadow = glow)
        canvas.restore()
        translation?.let {
            canvas.save()
            canvas.translate(0f, translationTop.toFloat())
            it.multiParagraph.paint(canvas, color = annotation, shadow = glow)
            canvas.restore()
        }
    }

    /** Pre-RenderEffect Android blends cached Gaussian masks without filtering on every frame. */
    fun drawLegacyBlur(canvas: NativeCanvas, radius: Float, targetRadius: Float, timed: Boolean): Boolean {
        if (!canRasterizeLyrics(width, height)) return false
        val source = restingMask?.takeIf { maskTimed == timed } ?: createBitmap(width, height, Bitmap.Config.ALPHA_8)
            .also { bitmap ->
                bitmap.density = Bitmap.DENSITY_NONE
                draw(ComposeCanvas(NativeCanvas(bitmap)), active = false, timed = timed, karaoke = null, time = 0.0, reduced = true)
                restingMask = bitmap
                blurredMask = null
                maskRadius = 0f
                maskTimed = timed
            }
        val settledRadius = if (radius > targetRadius) maxOf(radius, maskRadius) else targetRadius
        val blur = blurredMask?.takeIf { maskRadius == settledRadius } ?: blurLyricMask(source, settledRadius).also {
            blurredMask = it
            maskRadius = settledRadius
        }
        val blend = (radius / settledRadius).coerceIn(0f, 1f)
        if (blend < 1f) {
            bitmapPaint.alpha = ((1f - blend) * 255).toInt()
            canvas.drawBitmap(source, 0f, 0f, bitmapPaint)
        }
        bitmapPaint.alpha = (blend * 255).toInt()
        blur.draw(canvas, bitmapPaint)
        return true
    }
}
