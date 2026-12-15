// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 0.1.7 AggregateHomeModel.swift and FeaturedCard.swift.
package org.feoearth.coda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import coil3.BitmapImage
import coil3.asImage
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

private const val CoverPixels = 512

private fun String?.coverOrNull(): String? = this?.trim()?.takeIf(String::isNotEmpty)

/** Borrow only metadata already available to this signed-in provider. Keep raw URLs for offline lookup. */
internal class FeaturedMixCovers(home: ProviderHomeData, accountPlaylists: (MusicProvider) -> List<CatalogEntry>) {
    private val albums = home.daily.tracks.asSequence().mapNotNull { it.artwork.coverOrNull() }
    val daily = albums.firstOrNull()

    // A plugin can offer several continuous mixes. Give each a different album when possible.
    private val alternatives = sequence {
        yieldAll(albums)
        val playlists = home.feeds[DiscoveryFeed.Playlists]?.entries.orEmpty()
        // Prefer playlists past the four that can already have their own cards.
        yieldAll(playlists.asSequence().drop(4).mapNotNull { it.artwork.coverOrNull() })
        yieldAll(playlists.asSequence().take(4).mapNotNull { it.artwork.coverOrNull() })
        if (daily == null && playlists.none { it.artwork.coverOrNull() != null }) {
            yieldAll(accountPlaylists(home.provider).asSequence().filter { it.provider == home.provider }
                .mapNotNull { it.artwork.coverOrNull() })
        }
    }.distinctBy { coverUrl(it, CoverPixels) }.drop(if (daily == null) 0 else 1).iterator()

    private var firstAlternative: String? = null

    fun next(): String? {
        if (!alternatives.hasNext()) return firstAlternative ?: daily
        return alternatives.next().also { if (firstAlternative == null) firstAlternative = it }
    }
}

/** Shared by visible cards in one shelf. Acquire and release on the composition dispatcher. */
internal class FeaturedArtworkLoader(private val scope: CoroutineScope) {
    private class Request(val result: Deferred<FeaturedArtwork?>, var readers: Int = 0)
    private val pending = mutableMapOf<String, Request>()
    // Only remember Coil keys. Both bitmaps follow the shared memory budget and cache clearing.
    private val sourceKeys = FastLruCache<String, MemoryCache.Key>(32)

    @Composable
    fun image(raw: String?): FeaturedArtwork? {
        val url = raw.coverOrNull() ?: return null
        val context = LocalContext.current.applicationContext
        val target = remember(url) { coverUrl(url, CoverPixels) }
        // The slot key stays constant when a playlist or album changes. Never show its previous image.
        return key(target, this) {
            val cached = remember {
                sourceKeys[target]?.let { FeaturedArtwork.cached(it, context.imageLoader.memoryCache) }
            }
            cached ?: produceState<FeaturedArtwork?>(null) { value = load(context, url, target) }.value
        }
    }

    private suspend fun load(context: Context, url: String, target: String): FeaturedArtwork? {
        val request = pending.getOrPut(target) {
            Request(scope.async(Dispatchers.IO) {
                runRequest {
                    val data = OfflineMetadataStore.obtain(context).artworkFile(url) ?: target
                    val image = ImageRequest.Builder(context).data(data).size(CoverPixels)
                        .precision(Precision.INEXACT).allowHardware(false).build()
                    val loader = context.imageLoader
                    val result = loader.execute(image) as? SuccessResult ?: return@runRequest null
                    val cover = (result.image as? BitmapImage)?.bitmap ?: result.image.toBitmap()
                    val artwork = withContext(Dispatchers.Default) { FeaturedArtwork.prepare(cover, loader.memoryCache) }
                    result.memoryCacheKey?.let { sourceKeys[target] = it }
                    artwork
                }.getOrNull()
            })
        }
        request.readers++
        return try {
            request.result.await()
        } finally {
            if (--request.readers == 0) {
                pending.remove(target)
                request.result.cancel()
            }
        }
    }
}

internal class FeaturedArtwork private constructor(val cover: Bitmap, val reflection: Bitmap) {
    companion object {
        // The existing linear-light Gaussian has sigma 14 px. At 175 px it matches 10 pt on 125 pt.
        private const val Sample = 175

        private fun mirrorKey(cover: Bitmap) = MemoryCache.Key("coda:featured:mirror:${cover.generationId}")

        fun cached(sourceKey: MemoryCache.Key, cache: MemoryCache?): FeaturedArtwork? {
            val cover = (cache?.get(sourceKey)?.image as? BitmapImage)?.bitmap ?: return null
            val reflection = (cache[mirrorKey(cover)]?.image as? BitmapImage)?.bitmap ?: return null
            return FeaturedArtwork(cover, reflection)
        }

        fun prepare(cover: Bitmap, cache: MemoryCache?): FeaturedArtwork {
            val key = mirrorKey(cover)
            val cached = (cache?.get(key)?.image as? BitmapImage)?.bitmap
            if (cached != null) return FeaturedArtwork(cover, cached)

            val side = minOf(cover.width, cover.height)
            val x = (cover.width - side) / 2
            val y = (cover.height - side) / 2
            val preview = Bitmap.createBitmap(Sample, Sample, Bitmap.Config.ARGB_8888)
            Canvas(preview).drawBitmap(cover, Rect(x, y, x + side, y + side), Rect(0, 0, Sample, Sample),
                Paint(Paint.FILTER_BITMAP_FLAG))
            val pixels = IntArray(Sample * Sample)
            preview.getPixels(pixels, 0, Sample, 0, 0, Sample, Sample)
            FluidPixelPipeline.blurToSrgb(pixels, Sample, Sample)
            preview.setPixels(pixels, 0, Sample, 0, 0, Sample, Sample)
            cache?.set(key, MemoryCache.Value(preview.asImage()))
            return FeaturedArtwork(cover, preview)
        }
    }
}

/** Both shaders are recorded once per image and size. No live blur or offscreen mask during scrolling. */
internal class FeaturedArtworkPainter(art: FeaturedArtwork, private val side: Float) {
    private val clamp = Shader.TileMode.CLAMP
    private val span = side * 1.15f
    private val mirrorBottom = side * .66f + (side + span) / 2f
    private val mirror = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(art.reflection, clamp, clamp).apply {
            setLocalMatrix(Matrix().apply {
                setScale(span / art.reflection.width, -span / art.reflection.height)
                postTranslate((side - span) / 2f, mirrorBottom)
            })
        }
    }
    private val sharp = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        val scale = side / minOf(art.cover.width, art.cover.height)
        val image = BitmapShader(art.cover, clamp, clamp).apply {
            setLocalMatrix(Matrix().apply {
                setScale(scale, scale)
                postTranslate((side - art.cover.width * scale) / 2f, (side - art.cover.height * scale) / 2f)
            })
        }
        val mask = LinearGradient(0f, side * .78f, 0f, side, android.graphics.Color.BLACK, 0, clamp)
        shader = ComposeShader(image, mask, PorterDuff.Mode.DST_IN)
    }

    fun draw(canvas: Canvas, height: Float) {
        canvas.drawRect(0f, mirrorBottom - span, side, height, mirror)
        canvas.drawRect(0f, 0f, side, side, sharp)
    }
}
