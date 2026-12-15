// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Same offline index, disk cache and network policy as Coda covers. No service-owned HTTP client. */
internal suspend fun Context.systemCover(
    data: Any?, pixels: Int, network: Boolean = false,
): Bitmap? = withContext(Dispatchers.IO) {
    val source = when (data) {
        is String -> if (data.localCoverUri()) Uri.parse(data) else OfflineMetadataStore.obtain(this@systemCover).artworkFile(data)
            ?: data.takeIf { it.startsWith("https://") }?.let { coverUrl(it, 512) }
        is ByteArray -> data.takeIf { it.size <= 4 * 1024 * 1024 }
        else -> null
    } ?: return@withContext null
    val request = ImageRequest.Builder(this@systemCover).data(source)
        .size(pixels).allowHardware(false).precision(Precision.EXACT)
        .networkCachePolicy(if (network) CachePolicy.ENABLED else CachePolicy.DISABLED).build()
    imageLoader.execute(request).image?.toBitmap()
}

@UnstableApi
internal class SystemArtwork(
    private val context: Context, private val scope: CoroutineScope,
    private val canFetch: () -> Boolean,
) : BitmapLoader {
    override fun supportsMimeType(mimeType: String) = mimeType.startsWith("image/")
    override fun decodeBitmap(data: ByteArray) = load(data)
    override fun loadBitmap(uri: Uri) = load(CarArtwork.lookup(uri) ?: uri.toString())
    private fun load(data: Any) = scope.mediaFuture {
        context.systemCover(data, 384, canFetch()) ?: throw IOException("封面不可用")
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun Bundle.putPlaybackProgress(position: Long, duration: Long) {
    if (duration <= 0) return
    val fraction = (position.toDouble() / duration).coerceIn(0.0, 1.0)
    putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, when (fraction) {
        0.0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
        1.0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
        else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
    })
    putDouble(MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE, fraction)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun Context.recentItem(track: Track, position: Long): MediaItem = withContext(Dispatchers.IO) {
    val metadata = track.systemMetadata().setArtworkUri(null)
    if (track.duration > 0) metadata.setExtras(Bundle().apply { putPlaybackProgress(position, track.duration) })
    systemCover(track.artwork, 192)?.let { cover ->
        val encoded = ByteArrayOutputStream()
        if (cover.compress(Bitmap.CompressFormat.JPEG, 82, encoded) && encoded.size() <= 96 * 1024) {
            metadata.setArtworkData(encoded.toByteArray(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
    }
    MediaItem.Builder().setMediaId(track.systemId()).setMediaMetadata(metadata.build()).build()
}
