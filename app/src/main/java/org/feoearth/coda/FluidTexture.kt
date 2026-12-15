package org.feoearth.coda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build
import android.util.LruCache
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt

internal class FluidTexture private constructor(
    val width: Int,
    val height: Int,
    private val preparedRaw: Bitmap?,
    private val srgbPixels: IntArray?,
    private var canvasBitmap: Bitmap?,
    private var featheredBitmap: Bitmap?,
    private var motifBitmap: Bitmap?,
    internal val cacheWeightBytes: Int,
) {
    val raw: Bitmap
        get() = preparedRaw ?: error("RGBA_F16 texture is only prepared on API 33+")

    val canvas: Bitmap
        get() {
            canvasBitmap?.let { return it }
            return materializeCanvasBitmaps().first
        }

    val feathered: Bitmap
        get() {
            featheredBitmap?.let { return it }
            return materializeCanvasBitmaps().second
        }

    val motif: Bitmap
        get() {
            motifBitmap?.let { return it }
            return materializeCanvasBitmaps().third
        }

    @Synchronized
    private fun materializeCanvasBitmaps(): Triple<Bitmap, Bitmap, Bitmap> {
        val existingCanvas = canvasBitmap
        val existingFeathered = featheredBitmap
        val existingMotif = motifBitmap
        if (existingCanvas != null && existingFeathered != null && existingMotif != null) {
            return Triple(existingCanvas, existingFeathered, existingMotif)
        }
        val base = checkNotNull(srgbPixels) { "Missing base pixels for Canvas fluid fallback" }
        val (edge, motifPixels) = FluidPixelPipeline.buildFeatheredLayers(base, width, height)
        val c = Bitmap.createBitmap(base, width, height, Bitmap.Config.ARGB_8888)
        val f = Bitmap.createBitmap(edge, width, height, Bitmap.Config.ARGB_8888)
        val m = Bitmap.createBitmap(motifPixels, width, height, Bitmap.Config.ARGB_8888)
        canvasBitmap = c
        featheredBitmap = f
        motifBitmap = m
        return Triple(c, f, m)
    }

    companion object {
        private val cache = object : LruCache<String, FluidTexture>(8 * 1024 * 1024) {
            override fun sizeOf(key: String, value: FluidTexture) = value.cacheWeightBytes
        }

        private val halfScratchBuffer = ThreadLocal<ByteBuffer>()

        fun cached(url: String): FluidTexture? = cache.get(url)

        suspend fun load(context: Context, url: String): FluidTexture? {
            cache.get(url)?.let { return it }
            val request = ImageRequest.Builder(context).data(coverUrl(url, 384))
                .size(320).precision(Precision.INEXACT).allowHardware(false).build()
            val decoded = context.imageLoader.execute(request).image?.toBitmap() ?: return null
            return withContext(Dispatchers.Default) {
                cache.get(url) ?: prepare(decoded).also { cache.put(url, it) }
            }
        }

        private fun prepare(source: Bitmap): FluidTexture {
            val scale = minOf(1f, 320f / maxOf(source.width, source.height))
            val w = (source.width * scale).roundToInt().coerceAtLeast(1)
            val h = (source.height * scale).roundToInt().coerceAtLeast(1)
            val bitmap = if (source.width == w && source.height == h) source else Bitmap.createScaledBitmap(source, w, h, true)
            val count = w * h
            val pixels = IntArray(count)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

            return if (Build.VERSION.SDK_INT >= 33) {
                val byteCount = count * 8
                val buffer = halfScratchBuffer.get()?.takeIf { it.capacity() >= byteCount }?.apply {
                    clear()
                    limit(byteCount)
                } ?: ByteBuffer.allocate(maxOf(byteCount, 320 * 320 * 8)).order(ByteOrder.nativeOrder()).also {
                    it.limit(byteCount)
                    halfScratchBuffer.set(it)
                }
                FluidPixelPipeline.blurToSrgbAndHalf(pixels, w, h, buffer)
                val raw = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, false, ColorSpace.get(ColorSpace.Named.SRGB))
                buffer.position(0)
                raw.copyPixelsFromBuffer(buffer)
                // Keep compact srgbPixels (4B/px) so Canvas fallback on low-power/thermal states can materialize lazily,
                // saving 8B/px (~0.82 MB per cached cover) during normal AGSL shader playback.
                FluidTexture(
                    width = w,
                    height = h,
                    preparedRaw = raw,
                    srgbPixels = pixels,
                    canvasBitmap = null,
                    featheredBitmap = null,
                    motifBitmap = null,
                    cacheWeightBytes = count * 12,
                )
            } else {
                // API 26-32 never executes AGSL RuntimeShader; skip RGBA_F16 and half-float conversion entirely.
                FluidPixelPipeline.blurToSrgb(pixels, w, h)
                val (edge, motifPixels) = FluidPixelPipeline.buildFeatheredLayers(pixels, w, h)
                FluidTexture(
                    width = w,
                    height = h,
                    preparedRaw = null,
                    srgbPixels = null,
                    canvasBitmap = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888),
                    featheredBitmap = Bitmap.createBitmap(edge, w, h, Bitmap.Config.ARGB_8888),
                    motifBitmap = Bitmap.createBitmap(motifPixels, w, h, Bitmap.Config.ARGB_8888),
                    cacheWeightBytes = count * 12,
                )
            }
        }
    }
}

/**
 * Pure-JVM linear-sRGB 85-tap separable Gaussian blur + sRGB/IEEE-754 binary16 encoder.
 * Extracted so JVM unit tests and microbenchmarks can verify accuracy and throughput directly.
 */
internal object FluidPixelPipeline {
    private const val RADIUS = 42
    private const val KERNEL_SIZE = RADIUS * 2 + 1
    private const val SRGB_LUT_STEPS = 4096

    val gaussian: FloatArray = FloatArray(KERNEL_SIZE) { exp(-((it - 42f) / 14f).pow(2) / 2f) }.let { values ->
        val sum = values.sum()
        FloatArray(values.size) { values[it] / sum }
    }

    val linearLut: FloatArray = FloatArray(256) {
        val s = it / 255f
        if (s <= .04045f) s / 12.92f else ((s + .055f) / 1.055f).pow(2.4f)
    }

    // Piecewise-linear LUT over [0, 1] with 4096 intervals: max error < 1.5e-5 (30x finer than RGBA_F16 ULP).
    private val srgbLut: FloatArray = FloatArray(SRGB_LUT_STEPS + 1) {
        val x = it.toFloat() / SRGB_LUT_STEPS
        if (x <= .0031308f) 12.92f * x else 1.055f * x.pow(1f / 2.4f) - .055f
    }

    private val floatScratch = ThreadLocal<Pair<FloatArray, FloatArray>>()

    private fun acquireBuffers(length: Int): Pair<FloatArray, FloatArray> {
        val existing = floatScratch.get()
        if (existing != null && existing.first.size >= length) return existing
        val allocSize = maxOf(length, 320 * 320 * 3)
        return (FloatArray(allocSize) to FloatArray(allocSize)).also { floatScratch.set(it) }
    }

    fun srgbFast(x: Float): Float {
        if (x <= .0031308f) return if (x <= 0f) 0f else 12.92f * x
        if (x >= 1f) return 1f
        val scaled = x * SRGB_LUT_STEPS
        val index = scaled.toInt()
        val frac = scaled - index
        val base = srgbLut[index]
        return base + (srgbLut[index + 1] - base) * frac
    }

    fun floatToHalfBits(value: Float): Short {
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val valAbs = bits and 0x7fffffff
        if (valAbs >= 0x47800000) {
            if (valAbs > 0x7f800000) {
                return (sign or 0x7c00 or ((valAbs and 0x007fffff) ushr 13).coerceAtLeast(1)).toShort()
            }
            return (sign or 0x7c00).toShort()
        }
        if (valAbs < 0x38800000) {
            if (valAbs < 0x33000000) return sign.toShort()
            val exp = valAbs ushr 23
            val mant = (valAbs and 0x007fffff) or 0x00800000
            val shift = 126 - exp
            val out = mant ushr shift
            val rem = mant and ((1 shl shift) - 1)
            val halfway = 1 shl (shift - 1)
            val rounded = out + if (rem > halfway || (rem == halfway && (out and 1) != 0)) 1 else 0
            return (sign or rounded).toShort()
        }
        val out = (valAbs - 0x38000000) ushr 13
        val rem = valAbs and 0x1fff
        val rounded = out + if (rem > 0x1000 || (rem == 0x1000 && (out and 1) != 0)) 1 else 0
        return (sign or rounded).toShort()
    }

    fun blurLinear(pixels: IntArray, w: Int, h: Int, layer: FloatArray, scratch: FloatArray) {
        val count = w * h
        val lin = linearLut
        var outIdx = 0
        for (i in 0 until count) {
            val pixel = pixels[i]
            val a = pixel ushr 24
            if (a == 255) {
                layer[outIdx] = lin[(pixel shr 16) and 255]
                layer[outIdx + 1] = lin[(pixel shr 8) and 255]
                layer[outIdx + 2] = lin[pixel and 255]
            } else if (a == 0) {
                layer[outIdx] = 0f
                layer[outIdx + 1] = 0f
                layer[outIdx + 2] = 0f
            } else {
                val alpha = a * (1f / 255f)
                layer[outIdx] = lin[(pixel shr 16) and 255] * alpha
                layer[outIdx + 1] = lin[(pixel shr 8) and 255] * alpha
                layer[outIdx + 2] = lin[pixel and 255] * alpha
            }
            outIdx += 3
        }
        blurHorizontal(layer, scratch, w, h)
        blurVerticalRowStreaming(scratch, layer, w, h)
    }

    fun blurToSrgb(pixels: IntArray, w: Int, h: Int) {
        val count = w * h
        val (layer, scratch) = acquireBuffers(count * 3)
        blurLinear(pixels, w, h, layer, scratch)
        var idx = 0
        for (i in 0 until count) {
            val r = srgbFast(layer[idx])
            val g = srgbFast(layer[idx + 1])
            val b = srgbFast(layer[idx + 2])
            idx += 3
            pixels[i] = (255 shl 24) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
        }
    }

    fun blurToSrgbAndHalf(pixels: IntArray, w: Int, h: Int, halfOut: ByteBuffer) {
        val count = w * h
        val (layer, scratch) = acquireBuffers(count * 3)
        blurLinear(pixels, w, h, layer, scratch)
        val halfOne = 0x3c00.toShort()
        var idx = 0
        var bytePos = 0
        for (i in 0 until count) {
            val r = srgbFast(layer[idx])
            val g = srgbFast(layer[idx + 1])
            val b = srgbFast(layer[idx + 2])
            idx += 3
            halfOut.putShort(bytePos, floatToHalfBits(r))
            halfOut.putShort(bytePos + 2, floatToHalfBits(g))
            halfOut.putShort(bytePos + 4, floatToHalfBits(b))
            halfOut.putShort(bytePos + 6, halfOne)
            bytePos += 8
            pixels[i] = (255 shl 24) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)
        }
    }

    fun buildFeatheredLayers(rgbPixels: IntArray, w: Int, h: Int): Pair<IntArray, IntArray> {
        val count = w * h
        val edge = IntArray(count)
        val motif = IntArray(count)
        val edgeCol = FloatArray(w)
        val motifCol = FloatArray(w)
        val invW = 1f / w
        for (col in 0 until w) {
            val x = (col + .5f) * invW
            val marginX = minOf(x, 1f - x)
            edgeCol[col] = fluidSmooth(0f, .24f, marginX)
            motifCol[col] = fluidSmooth(0f, .18f, marginX)
        }
        val invH = 1f / h
        var i = 0
        for (row in 0 until h) {
            val y = (row + .5f) * invH
            val marginY = minOf(y, 1f - y)
            val edgeY = fluidSmooth(0f, .24f, marginY)
            val motifY = fluidSmooth(0f, .18f, marginY)
            for (col in 0 until w) {
                val color = rgbPixels[i] and 0x00ffffff
                val edgeAlpha = byte(minOf(edgeCol[col], edgeY))
                val motifAlpha = byte(motifCol[col] * motifY)
                edge[i] = (edgeAlpha shl 24) or color
                motif[i] = (motifAlpha shl 24) or color
                i++
            }
        }
        return edge to motif
    }

    private fun blurHorizontal(input: FloatArray, output: FloatArray, w: Int, h: Int) {
        val kernel = gaussian
        val centerWeight = kernel[RADIUS]
        val rowStride = w * 3
        val interiorStart = RADIUS.coerceAtMost(w)
        val interiorEnd = (w - RADIUS).coerceAtLeast(interiorStart)
        val maxCol = w - 1

        for (y in 0 until h) {
            val rowBase = y * rowStride
            // Left border [0, interiorStart)
            for (x in 0 until interiorStart) {
                val center = rowBase + x * 3
                var r = input[center] * centerWeight
                var g = input[center + 1] * centerWeight
                var b = input[center + 2] * centerWeight
                for (k in 1..RADIUS) {
                    val weight = kernel[RADIUS + k]
                    val lx = (x - k).coerceAtLeast(0)
                    val rx = (x + k).coerceAtMost(maxCol)
                    val lAt = rowBase + lx * 3
                    val rAt = rowBase + rx * 3
                    r += (input[lAt] + input[rAt]) * weight
                    g += (input[lAt + 1] + input[rAt + 1]) * weight
                    b += (input[lAt + 2] + input[rAt + 2]) * weight
                }
                output[center] = r
                output[center + 1] = g
                output[center + 2] = b
            }
            // Branchless interior [interiorStart, interiorEnd)
            for (x in interiorStart until interiorEnd) {
                val center = rowBase + x * 3
                var r = input[center] * centerWeight
                var g = input[center + 1] * centerWeight
                var b = input[center + 2] * centerWeight
                for (k in 1..RADIUS) {
                    val weight = kernel[RADIUS + k]
                    val step = k * 3
                    val lAt = center - step
                    val rAt = center + step
                    r += (input[lAt] + input[rAt]) * weight
                    g += (input[lAt + 1] + input[rAt + 1]) * weight
                    b += (input[lAt + 2] + input[rAt + 2]) * weight
                }
                output[center] = r
                output[center + 1] = g
                output[center + 2] = b
            }
            // Right border [interiorEnd, w)
            for (x in interiorEnd until w) {
                val center = rowBase + x * 3
                var r = input[center] * centerWeight
                var g = input[center + 1] * centerWeight
                var b = input[center + 2] * centerWeight
                for (k in 1..RADIUS) {
                    val weight = kernel[RADIUS + k]
                    val lx = (x - k).coerceAtLeast(0)
                    val rx = (x + k).coerceAtMost(maxCol)
                    val lAt = rowBase + lx * 3
                    val rAt = rowBase + rx * 3
                    r += (input[lAt] + input[rAt]) * weight
                    g += (input[lAt + 1] + input[rAt + 1]) * weight
                    b += (input[lAt + 2] + input[rAt + 2]) * weight
                }
                output[center] = r
                output[center + 1] = g
                output[center + 2] = b
            }
        }
    }

    /**
     * Row-streaming vertical Gaussian blur: keeps the output row hot in L1 cache and traverses
     * each source row sequentially (unit-stride vectorizable FMA loop instead of strided column jumps).
     */
    private fun blurVerticalRowStreaming(input: FloatArray, output: FloatArray, w: Int, h: Int) {
        val kernel = gaussian
        val centerWeight = kernel[RADIUS]
        val rowStride = w * 3
        val maxRow = h - 1
        for (y in 0 until h) {
            val outBase = y * rowStride
            for (i in 0 until rowStride) {
                output[outBase + i] = input[outBase + i] * centerWeight
            }
            for (k in 1..RADIUS) {
                val weight = kernel[RADIUS + k]
                val topBase = (y - k).coerceAtLeast(0) * rowStride
                val botBase = (y + k).coerceAtMost(maxRow) * rowStride
                if (topBase == botBase) {
                    val w2 = weight * 2f
                    for (i in 0 until rowStride) {
                        output[outBase + i] += input[topBase + i] * w2
                    }
                } else {
                    for (i in 0 until rowStride) {
                        output[outBase + i] += (input[topBase + i] + input[botBase + i]) * weight
                    }
                }
            }
        }
    }

    private fun byte(value: Float): Int = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
}

internal fun fluidSmooth(start: Float, end: Float, value: Float): Float {
    val x = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}
