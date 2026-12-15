// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.net.toUri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import coil3.annotation.ExperimentalCoilApi
import coil3.imageLoader
import java.io.File
import java.io.FileNotFoundException
import java.io.OutputStream

/** Opaque, app-only revision URIs work both in Coil and Media3's bitmap loader. A caller
 * cannot supply an arbitrary source URI. Only small sampled images enter the existing cache. */
@OptIn(ExperimentalCoilApi::class)
class LocalArtworkProvider : ContentProvider() {
    private val absent = LruCache<String, Boolean>(2048)
    override fun onCreate() = true
    override fun getType(uri: Uri) = "image/jpeg"

    @Synchronized
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val key = uri.lastPathSegment?.takeIf { it.matches(Regex("[0-9a-f-]{36}")) } ?: throw FileNotFoundException()
        if (mode != "r" || absent[key] == true) throw FileNotFoundException()
        val context = requireNotNull(context)
        val custom = File(context.filesDir, "local-art/$key.jpg")
        if (custom.isFile) return ParcelFileDescriptor.open(custom, ParcelFileDescriptor.MODE_READ_ONLY)
        val cache = context.imageLoader.diskCache ?: throw FileNotFoundException()
        val cacheKey = "local-art:$key"
        fun cached() = cache.openSnapshot(cacheKey)?.use {
            ParcelFileDescriptor.open(it.data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        cached()?.let { return it }
        val source = context.localMusic.index.artworkSource(key) ?: throw FileNotFoundException()
        val retriever = MediaMetadataRetriever()
        val bytes = try {
            retriever.setDataSource(context, source.toUri())
            retriever.embeddedPicture
        } catch (_: RuntimeException) {
            null
        } finally { runCatching { retriever.release() } }
        if (bytes == null || bytes.size > MAX_ART_BYTES) {
            absent.put(key, true)
            throw FileNotFoundException()
        }
        val editor = cache.openEditor(cacheKey) ?: throw FileNotFoundException()
        try {
            editor.data.toFile().outputStream().use { thumbnail(bytes, it) }
            editor.commit()
        } catch (_: Exception) {
            runCatching { editor.abort() }
            throw FileNotFoundException()
        }
        return cached() ?: throw FileNotFoundException()
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    internal companion object {
        const val MAX_ART_BYTES = 8 * 1024 * 1024
        fun thumbnail(bytes: ByteArray, out: OutputStream) {
            require(bytes.size in 1..MAX_ART_BYTES)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outWidth in 1..32768 && bounds.outHeight in 1..32768)
            val options = BitmapFactory.Options().apply {
                while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize.coerceAtLeast(1) > 960) {
                    inSampleSize = inSampleSize.coerceAtLeast(1) * 2
                }
            }
            val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
            try { check(image.compress(Bitmap.CompressFormat.JPEG, 88, out)) } finally { image.recycle() }
        }
    }
}
