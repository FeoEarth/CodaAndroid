package org.feoearth.coda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.os.Build
import android.graphics.RuntimeShader
import android.graphics.Shader
import androidx.annotation.RequiresApi
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

internal interface FluidRenderer {
    fun draw(canvas: Canvas, width: Float, height: Float, current: FluidTexture, previous: FluidTexture?,
        blend: Float, motion: FluidMotion, dark: Float, contrast: Boolean)
}

internal class FluidShaderUniforms {
    // Packed outputs ready for RuntimeShader.setFloatUniform
    var invW = 0f; var invH = 0f; var aspectX = 1f; var aspectY = 1f
    var invAspectX = 1f; var invAspectY = 1f
    var time = 0f; var fold = 0f; var detailScale = 0f; var blend = 1f
    var mainSin = 0f; var mainCos = 1f; var invDiagZoom = 1f; var invSideZoom = 1f
    var l0Sin = 0f; var l0Cos = 1f; var tiltSin = 0f; var tiltCos = 1f
    var l1Sin = 0f; var l1Cos = 1f; var l1OffX = 0f; var l1OffY = 0f
    var l2Sin = 0f; var l2Cos = 1f; var l2OffX = 0f; var l2OffY = 0f
    var motifCenterX = .5f; var motifCenterY = .48f; var driftX = 0f; var driftY = 0f
    var invCurMotifX = 1f; var invCurMotifY = 1f; var invPrevMotifX = 1f; var invPrevMotifY = 1f
    var darkScale = .98f; var colorAllowance = .65f; var ceiling = .80f; var darkness = 0f
    var contrastShade = 0f; var edgeDark = 0f
    val lensA = FloatArray(PLAYBACK_BANDS * 4)
    val lensB = FloatArray(PLAYBACK_BANDS * 4)

    fun compute(
        width: Float, height: Float,
        curW: Float, curH: Float, prevW: Float, prevH: Float,
        blend: Float, motion: FluidMotion, dark: Float, contrast: Boolean,
    ) {
        val safeW = width.coerceAtLeast(1f)
        val safeH = height.coerceAtLeast(1f)
        val shortSide = minOf(safeW, safeH)
        val side = maxOf(safeW, safeH)
        invW = 1f / safeW
        invH = 1f / safeH
        aspectX = safeW / shortSide
        aspectY = safeH / shortSide
        invAspectX = shortSide / safeW
        invAspectY = shortSide / safeH

        val t = motion.time.toFloat()
        val lowSwell = motion.lowSwell
        val energy = motion.energy
        val pulse = motion.pulse
        val melody = motion.melody
        val melodyPulse = motion.melodyPulse
        time = t
        fold = 0.065f + energy * 0.02f + lowSwell * 0.08f + pulse * 0.06f + melody * 0.04f + melodyPulse * 0.028f
        detailScale = motion.detail * 0.008f
        this.blend = blend

        val mainAngle = sin(t * 0.10f) * 0.13f + pulse * 0.04f
        mainSin = sin(mainAngle)
        mainCos = cos(mainAngle)
        val zoom = 1f + energy * 0.02f + lowSwell * 0.053f + pulse * 0.06f + melodyPulse * 0.03f
        invDiagZoom = 1f / (hypot(safeW, safeH) * zoom)
        invSideZoom = 1f / (side * zoom)

        val a0 = t * 0.065f
        l0Sin = sin(a0); l0Cos = cos(a0)
        val tilt = sin(t * 0.19f) * 0.11f
        tiltSin = sin(tilt); tiltCos = cos(tilt)

        val offAmp = 0.12f + melody * 0.045f
        val a1 = -t * 0.085f + 1.7f
        l1Sin = sin(a1); l1Cos = cos(a1)
        l1OffX = -0.36f + sin(t * 0.09f + 1f) * offAmp
        l1OffY = -0.27f + cos(t * 0.07f + 1f) * offAmp

        val a2 = t * 0.055f + 3.8f
        l2Sin = sin(a2); l2Cos = cos(a2)
        l2OffX = 0.32f + sin(t * 0.09f + 2f) * offAmp
        l2OffY = 0.30f + cos(t * 0.07f + 2f) * offAmp

        val ratio = safeW / safeH
        val wideT = ((ratio - 1.0f) / 0.6f).coerceIn(0f, 1f)
        val wide = wideT * wideT * (3f - 2f * wideT)
        motifCenterX = 0.5f + (0.65f - 0.5f) * wide
        motifCenterY = 0.48f
        driftX = sin(t * 0.27f) * 0.085f * shortSide
        driftY = sin(t * 0.21f) * 0.055f * shortSide

        val breathing = 1f + energy * 0.013f + lowSwell * 0.06f + pulse * 0.027f
        val curMax = maxOf(curW, curH).coerceAtLeast(1f)
        val prevMax = maxOf(prevW, prevH).coerceAtLeast(1f)
        val motifFactor = shortSide * 1.42f * breathing
        invCurMotifX = curMax / (curW.coerceAtLeast(1f) * motifFactor)
        invCurMotifY = curMax / (curH.coerceAtLeast(1f) * motifFactor)
        invPrevMotifX = prevMax / (prevW.coerceAtLeast(1f) * motifFactor)
        invPrevMotifY = prevMax / (prevH.coerceAtLeast(1f) * motifFactor)

        val cFlag = if (contrast) 1f else 0f
        darkness = dark
        darkScale = 0.98f + (0.73f - 0.98f) * dark
        colorAllowance = 0.65f * (1f - dark) * (1f - cFlag)
        ceiling = (0.80f + (0.68f - 0.80f) * dark) - cFlag * 0.10f
        contrastShade = cFlag * 0.10f
        edgeDark = 0.10f * dark

        val bands = motion.bands
        for (i in 0 until PLAYBACK_BANDS) {
            val base = i shl 2
            val level = bands[i]
            if (level < 0.001f) {
                lensA[base + 2] = 0f
                continue
            }
            val phase = i * 1.7f
            val cx = LensHomeX[i] + sin(t * 0.07f + phase) * 0.07f + LensOutX[i] * level * 0.12f
            val cy = LensHomeY[i] + cos(t * 0.06f + phase * 1.3f) * 0.07f + LensOutY[i] * level * 0.12f
            val radius = LensRadius[i] * (0.9f + level * 0.15f)
            lensA[base] = cx
            lensA[base + 1] = cy
            lensA[base + 2] = level
            lensA[base + 3] = 1f / (radius * radius)

            val rot = t * 0.05f + i * 1.1f
            lensB[base] = sin(rot)
            lensB[base + 1] = cos(rot)
            lensB[base + 2] = 1f / (1f + level * 0.60f)
            lensB[base + 3] = 1f + level * 0.20f
        }
    }

    companion object {
        internal val LensHomeX = floatArrayOf(0.24f, 0.78f, 0.30f, 0.72f, 0.46f, 0.82f)
        internal val LensHomeY = floatArrayOf(0.82f, 0.76f, 0.48f, 0.42f, 0.20f, 0.14f)
        internal val LensRadius = floatArrayOf(0.60f, 0.54f, 0.46f, 0.42f, 0.37f, 0.32f)
        internal val LensWeight = floatArrayOf(0.413f, 0.387f, 0.333f, 0.320f, 0.307f, 0.307f)
        internal val LensTwist = floatArrayOf(0.336f, -0.304f, 0.288f, -0.288f, 0.304f, -0.320f)
        private val LensOutX = FloatArray(PLAYBACK_BANDS) { i ->
            val dx = LensHomeX[i] - 0.5f; val dy = LensHomeY[i] - 0.5f
            dx / hypot(dx, dy)
        }
        private val LensOutY = FloatArray(PLAYBACK_BANDS) { i ->
            val dx = LensHomeX[i] - 0.5f; val dy = LensHomeY[i] - 0.5f
            dy / hypot(dx, dy)
        }
    }
}

@RequiresApi(33)
internal class AgslFluidRenderer(context: Context) : FluidRenderer {
    private val shader = RuntimeShader(shaderSource(context))
    private val paint = Paint().apply { shader = this@AgslFluidRenderer.shader }
    private val uniforms = FluidShaderUniforms()
    private var lastCurrent: FluidTexture? = null
    private var lastPrevious: FluidTexture? = null
    private var lastWidth = Float.NaN
    private var lastHeight = Float.NaN
    private var lastDark = Float.NaN
    private var lastContrast = -1
    private val lastLensActive = BooleanArray(PLAYBACK_BANDS) { true }

    override fun draw(canvas: Canvas, width: Float, height: Float, current: FluidTexture, previous: FluidTexture?,
        blend: Float, motion: FluidMotion, dark: Float, contrast: Boolean) {
        val prior = previous ?: current
        if (lastCurrent !== current) {
            shader.setInputShader("currentCover", bitmapShader(current.raw))
            shader.setFloatUniform("currentSize", current.width.toFloat(), current.height.toFloat())
            lastCurrent = current
        }
        if (lastPrevious !== prior) {
            shader.setInputShader("previousCover", bitmapShader(prior.raw))
            shader.setFloatUniform("previousSize", prior.width.toFloat(), prior.height.toFloat())
            lastPrevious = prior
        }
        val u = uniforms
        u.compute(
            width, height,
            current.width.toFloat(), current.height.toFloat(),
            prior.width.toFloat(), prior.height.toFloat(),
            blend, motion, dark, contrast,
        )
        if (lastWidth != width || lastHeight != height) {
            shader.setFloatUniform("size", width, height)
            shader.setFloatUniform("geom", u.invW, u.invH, u.aspectX, u.aspectY)
            shader.setFloatUniform("invAspect", u.invAspectX, u.invAspectY)
            lastWidth = width
            lastHeight = height
        }
        val contrastFlag = if (contrast) 1 else 0
        if (lastDark != dark || lastContrast != contrastFlag) {
            shader.setFloatUniform("gradeA", u.darkScale, u.colorAllowance, u.ceiling, u.darkness)
            shader.setFloatUniform("gradeB", u.contrastShade, u.edgeDark, 0f, 0f)
            lastDark = dark
            lastContrast = contrastFlag
        }
        shader.setFloatUniform("frameA", u.time, u.fold, u.detailScale, u.blend)
        shader.setFloatUniform("frameRot", u.mainSin, u.mainCos, u.invDiagZoom, u.invSideZoom)
        shader.setFloatUniform("layer0Rot", u.l0Sin, u.l0Cos, u.tiltSin, u.tiltCos)
        shader.setFloatUniform("layer1Params", u.l1Sin, u.l1Cos, u.l1OffX, u.l1OffY)
        shader.setFloatUniform("layer2Params", u.l2Sin, u.l2Cos, u.l2OffX, u.l2OffY)
        shader.setFloatUniform("motifFrame", u.motifCenterX, u.motifCenterY, u.driftX, u.driftY)
        shader.setFloatUniform("motifInvScale", u.invCurMotifX, u.invCurMotifY, u.invPrevMotifX, u.invPrevMotifY)
        val a = u.lensA
        val b = u.lensB
        for (i in 0 until PLAYBACK_BANDS) {
            val base = i shl 2
            val active = a[base + 2] >= 0.001f
            if (active || lastLensActive[i]) {
                shader.setFloatUniform(LensANames[i], a[base], a[base + 1], a[base + 2], a[base + 3])
                if (active) {
                    shader.setFloatUniform(LensBNames[i], b[base], b[base + 1], b[base + 2], b[base + 3])
                }
                lastLensActive[i] = active
            }
        }
        canvas.drawRect(0f, 0f, width, height, paint)
    }

    private fun bitmapShader(bitmap: Bitmap) = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        .apply { setFilterMode(BitmapShader.FILTER_MODE_LINEAR) }

    companion object {
        private val LensANames = arrayOf("lensA0", "lensA1", "lensA2", "lensA3", "lensA4", "lensA5")
        private val LensBNames = arrayOf("lensB0", "lensB1", "lensB2", "lensB3", "lensB4", "lensB5")
        @Volatile private var cachedSource: String? = null

        internal fun prewarm(context: Context) {
            if (Build.VERSION.SDK_INT >= 33) shaderSource(context.applicationContext)
        }

        private fun shaderSource(context: Context): String = cachedSource ?: synchronized(this) {
            cachedSource ?: context.resources.openRawResource(R.raw.artwork_flow)
                .bufferedReader().use { it.readText() }.also { cachedSource = it }
        }
    }
}

/** Canvas approximates the same inverse warp on a reusable grid without a full-screen layer. */
internal class CanvasFluidRenderer(private val mesh: Int, private val lite: Boolean = false) : FluidRenderer {
    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint()
    private val edgeShade = Paint()
    private val vertices = FloatArray((mesh + 1) * (mesh + 1) * 2)
    private val lens = CanvasWarp(mesh)
    private val color = ColorMatrix()
    private val invMesh = 1f / mesh
    private var lastDarkStep = -1
    private var lastContrast = false
    private var lastWidth = 0f
    private var lastHeight = 0f

    override fun draw(canvas: Canvas, width: Float, height: Float, current: FluidTexture, previous: FluidTexture?,
        blend: Float, motion: FluidMotion, dark: Float, contrast: Boolean) {
        val darknessStep = (dark * 16f).roundToInt()
        if (lastDarkStep != darknessStep || lastContrast != contrast || lastWidth != width || lastHeight != height) {
            lastDarkStep = darknessStep
            lastContrast = contrast
            lastWidth = width
            lastHeight = height
            updateColor(width, height, darknessStep / 16f, contrast)
        }
        lens.update(width, height, motion)
        if (previous != null && blend < .999f) drawCover(canvas, previous, width, height, motion, 1f)
        drawCover(canvas, current, width, height, motion, if (previous == null) 1f else blend)
        canvas.drawRect(0f, 0f, width, height, shade)
        if (darknessStep > 0 && !lite) canvas.drawRect(0f, 0f, width, height, edgeShade)
    }

    private fun drawCover(canvas: Canvas, cover: FluidTexture, width: Float, height: Float, motion: FluidMotion, opacity: Float) {
        if (opacity <= .001f) return
        val t = motion.time.toFloat()
        val side = maxOf(width, height)
        val short = minOf(width, height)
        val zoom = 1f + motion.energy * .02f + motion.lowSwell * .053f + motion.pulse * .06f + motion.melodyPulse * .03f
        // Extend the base so inverse mesh approximation cannot expose the corners.
        val diagonal = hypot(width, height) * zoom * 1.08f
        drawLayer(canvas, cover.canvas, width, height, width / 2, height / 2,
            diagonal, diagonal, t * .065f, opacity, motif = false)
        val spread = .12f + motion.melody * .045f
        val wide = side * zoom
        for (i in 1..2) {
            if (lite && i == 2) break
            val dx = (if (i == 1) -.36f else .32f) + sin(t * .09f + i) * spread
            val dy = (if (i == 1) -.27f else .30f) + cos(t * .07f + i) * spread
            val angle = if (i == 1) -t * .085f + 1.7f else t * .055f + 3.8f
            drawLayer(canvas, cover.feathered, width, height, width / 2 + dx * wide,
                height / 2 + dy * wide, wide, wide, angle, .78f * opacity, motif = false)
        }
        val aspect = maxOf(cover.width, cover.height).toFloat()
        val breath = short * 1.42f * (1f + motion.energy * .013f + motion.lowSwell * .06f + motion.pulse * .027f)
        val cx = width * (.5f + .15f * fluidSmooth(1f, 1.6f, width / height)) + sin(t * .27f) * .085f * short
        val cy = height * .48f + sin(t * .21f) * .055f * short
        drawLayer(canvas, cover.motif, width, height, cx, cy, breath * cover.width / aspect, breath * cover.height / aspect,
            sin(t * .19f) * .11f, .54f * opacity, motif = true)
    }

    private fun drawLayer(canvas: Canvas, bitmap: Bitmap, width: Float, height: Float, cx: Float, cy: Float,
        layerWidth: Float, layerHeight: Float, angle: Float, opacity: Float, motif: Boolean) {
        val c = cos(angle)
        val s = sin(angle)
        val invWidth = 1f / width
        val invHeight = 1f / height
        var out = 0
        for (row in 0..mesh) {
            val y = (row * invMesh - .5f) * layerHeight
            val baseX = cx - s * y
            val baseY = cy + c * y
            for (col in 0..mesh) {
                val x = (col * invMesh - .5f) * layerWidth
                val sx = (baseX + c * x) * invWidth
                val sy = (baseY + s * x) * invHeight
                lens.inverse(sx, sy, motif, vertices, out)
                vertices[out++] *= width
                vertices[out++] *= height
            }
        }
        imagePaint.alpha = (255f * opacity).roundToInt()
        canvas.drawBitmapMesh(bitmap, mesh, mesh, vertices, 0, null, 0, imagePaint)
    }

    private fun updateColor(width: Float, height: Float, dark: Float, contrast: Boolean) {
        val factor = (.8f - .12f * dark - if (contrast) .10f else 0f) * if (contrast) .90f else 1f
        // Saturation and ceiling are folded into the per-texture filter on Canvas.
        color.setSaturation(1.65f)
        val values = color.array
        for (i in values.indices) values[i] *= if (i < 15) factor else 1f
        imagePaint.colorFilter = ColorMatrixColorFilter(color)
        val bottom = ((.05f + dark * .09f) * 255f).roundToInt() shl 24
        shade.shader = LinearGradient(0f, 0f, 0f, height, intArrayOf(0, 0, bottom),
            floatArrayOf(0f, .55f - dark * .4f, 1f), Shader.TileMode.CLAMP)
        val edge = (dark * .10f * 255f).roundToInt() shl 24
        edgeShade.shader = RadialGradient(width / 2, height / 2, hypot(width, height) / 2,
            intArrayOf(0, 0, edge), floatArrayOf(0f, .40f, 1f), Shader.TileMode.CLAMP)
    }
}

/** Stores displacement in screen coordinates so every texture layer reuses it. */
private class CanvasWarp(private val grid: Int) {
    private val stride = grid + 1
    private val invGrid = 1f / grid
    private val warped = FloatArray(stride * stride * 2)
    private val bent = FloatArray(warped.size)
    private val cx = FloatArray(6)
    private val cy = FloatArray(6)
    private val c = FloatArray(6)
    private val s = FloatArray(6)
    private val invRadius = FloatArray(6)
    private val activeBands = IntArray(6)

    fun update(width: Float, height: Float, motion: FluidMotion) {
        val t = motion.time.toFloat()
        val short = minOf(width, height)
        val ax = width / short
        val ay = height / short
        val invAx = 1f / ax
        val invAy = 1f / ay
        var activeCount = 0
        for (i in 0 until 6) {
            val strength = motion.bands[i]
            if (strength < .001f) continue
            activeBands[activeCount++] = i
            val phase = i * 1.7f
            cx[i] = HomeX[i] + sin(t * .07f + phase) * .07f + OutwardDirX[i] * strength
            cy[i] = HomeY[i] + cos(t * .06f + phase * 1.3f) * .07f + OutwardDirY[i] * strength
            val angle = t * .05f + i * 1.1f
            c[i] = cos(angle)
            s[i] = sin(angle)
            val value = Radius[i] * (.9f + strength * .15f)
            invRadius[i] = -1f / (value * value)
        }
        val fold = .065f + motion.energy * .02f + motion.lowSwell * .08f + motion.pulse * .06f +
            motion.melody * .04f + motion.melodyPulse * .028f
        val rotation = sin(t * .10f) * .13f + motion.pulse * .04f
        val ws = sin(rotation) * .84f
        val wc = cos(rotation) * .84f
        val detailAmp = motion.detail * .008f
        val t31 = t * .31f
        val t13 = t * .13f
        val t27 = t * .27f
        val t11 = t * .11f
        var at = 0
        for (row in 0..grid) {
            val y = row * invGrid
            for (col in 0..grid) {
                val x = col * invGrid
                var bx = 0f
                var by = 0f
                if (activeCount > 0) {
                    var shiftX = 0f
                    var shiftY = 0f
                    var pull = 0f
                    for (k in 0 until activeCount) {
                        val i = activeBands[k]
                        val strength = motion.bands[i]
                        val dx = (x - cx[i]) * ax
                        val dy = (y - cy[i]) * ay
                        val qx = (c[i] * dx + s[i] * dy) / (1f + strength * .60f)
                        val qy = (c[i] * dy - s[i] * dx) * (1f + strength * .20f)
                        val falloff = exp((qx * qx + qy * qy) * invRadius[i]) * strength
                        val twist = Twist[i] * falloff
                        val ts = sin(twist)
                        val tc = cos(twist)
                        val weight = falloff * Lens[i]
                        val keep = 1f - weight
                        shiftX += ((tc * dx + ts * dy) * keep - dx) * invAx
                        shiftY += ((tc * dy - ts * dx) * keep - dy) * invAy
                        pull += weight
                    }
                    val cap = minOf(1f, .44f / maxOf(pull, .001f))
                    bx = shiftX * cap
                    by = shiftY * cap
                }
                bent[at] = bx
                bent[at + 1] = by
                val px = x + bx - .5f
                val py = y + by - .5f
                val u = px + sin(py * 7f + t31) * detailAmp + sin(py * 4.8f + t13) * fold
                val v = py + cos(px * 6f - t27) * detailAmp + cos(px * 4.1f - t11) * fold
                warped[at++] = wc * u + ws * v + .5f - x
                warped[at++] = wc * v - ws * u + .5f - y
            }
        }
    }

    fun inverse(x: Float, y: Float, motif: Boolean, output: FloatArray, at: Int) {
        val field = if (motif) bent else warped
        val gridFloat = grid.toFloat()
        val maxCell = grid - 1
        val rowOffset = stride * 2
        var guessX = x
        var guessY = y
        repeat(2) {
            val gx = (guessX * grid).coerceIn(0f, gridFloat)
            val gy = (guessY * grid).coerceIn(0f, gridFloat)
            val col = gx.toInt().coerceAtMost(maxCell)
            val row = gy.toInt().coerceAtMost(maxCell)
            val i = (row * stride + col) * 2
            val wx = gx - col
            val wy = gy - row
            val j = i + rowOffset
            guessX = x - interpolate(field, i, j, wx, wy)
            guessY = y - interpolate(field, i + 1, j + 1, wx, wy)
        }
        output[at] = guessX
        output[at + 1] = guessY
    }

    private fun interpolate(values: FloatArray, i: Int, j: Int, x: Float, y: Float): Float {
        val a = values[i] + (values[i + 2] - values[i]) * x
        val b = values[j] + (values[j + 2] - values[j]) * x
        return a + (b - a) * y
    }

    private companion object {
        val HomeX = floatArrayOf(.24f, .78f, .30f, .72f, .46f, .82f)
        val HomeY = floatArrayOf(.82f, .76f, .48f, .42f, .20f, .14f)
        val OutwardDirX = FloatArray(6) {
            val dx = HomeX[it] - .5f
            val dy = HomeY[it] - .5f
            dx / hypot(dx, dy) * .12f
        }
        val OutwardDirY = FloatArray(6) {
            val dx = HomeX[it] - .5f
            val dy = HomeY[it] - .5f
            dy / hypot(dx, dy) * .12f
        }
        val Radius = floatArrayOf(.60f, .54f, .46f, .42f, .37f, .32f)
        val Lens = floatArrayOf(.413f, .387f, .333f, .32f, .307f, .307f)
        val Twist = floatArrayOf(.336f, -.304f, .288f, -.288f, .304f, -.32f)
    }
}
