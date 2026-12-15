// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

internal data class PlatformMarkAsset(val plugin: String, val digest: String, val path: String, val assets: String?)

/** Decode a bounded, package-local image. Never pass a plugin string to a URI loader. */
internal class PlatformMarkImage(private val bitmap: ImageBitmap, val tintable: Boolean) {
    fun painter() = object : Painter() {
        override val intrinsicSize = Size(bitmap.width.toFloat(), bitmap.height.toFloat())

        // Preserve a multicolor/opaque logo: SrcIn would turn it into a solid rectangle.
        override fun applyColorFilter(colorFilter: ColorFilter?) = !tintable

        override fun DrawScope.onDraw() {
            val ratio = minOf(size.width / bitmap.width, size.height / bitmap.height)
            val w = (bitmap.width * ratio).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
            drawImage(bitmap, dstSize = IntSize(w, h),
                dstOffset = IntOffset(((size.width - w) / 2).roundToInt(), ((size.height - h) / 2).roundToInt()))
        }
    }
}

internal object PlatformMarkImages {
    private data class Entry(val image: PlatformMarkImage?)
    private val cache = FastLruCache<PlatformMarkAsset, Entry>(32)
    private val reading = Mutex()

    @Composable
    fun rememberImage(asset: PlatformMarkAsset): PlatformMarkImage? = key(asset) {
        // A hit includes a previously rejected asset. Repeated rows need no worker for either.
        val cached = remember(asset) { cache[asset] }
        if (cached != null) cached.image else produceState<PlatformMarkImage?>(null, asset) {
            val entry = withContext(Dispatchers.IO) {
                reading.withLock {
                    cache.getOrPut(asset) {
                        Entry(runRequest {
                            decode(PluginHub.packages.directory(asset.plugin, asset.digest), asset.path, asset.assets)
                        }.getOrNull())
                    }
                }
            }
            value = entry.image
        }.value
    }

    internal fun decode(directory: File, path: String, assets: String?): PlatformMarkImage? {
        if (!safePluginPath(path)) return null
        val root = directory.canonicalFile
        return sequenceOf(path, assets?.let { "$it/$path" }).filterNotNull().filter(::safePluginPath)
            .map { File(root, it) }.firstNotNullOfOrNull { file ->
                if (file.canonicalFile == file && file.isFile && file.length() in 1..1_048_576) decodeFile(file)
                else null
            }
    }

    private fun decodeFile(file: File): PlatformMarkImage? {
        val data = file.readBytes()
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        if (options.outWidth !in 1..2048 || options.outHeight !in 1..2048 ||
            options.outMimeType !in setOf("image/png", "image/jpeg", "image/webp")) return null
        options.inJustDecodeBounds = false
        while (maxOf(options.outWidth, options.outHeight) > 128 * options.inSampleSize) options.inSampleSize *= 2
        val image = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: return null
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val first = pixels.firstOrNull { it ushr 24 >= 32 }
        // A blank or single-color rectangle would obscure the actual fallback drawing.
        if (first == null || pixels.all { it == first }) {
            image.recycle()
            return null
        }
        val mask = pixels.any { it ushr 24 < 32 } && pixels.all {
            it ushr 24 < 32 || (it and 0xffffff) == (first and 0xffffff)
        }
        return PlatformMarkImage(image.asImageBitmap(), mask)
    }
}
