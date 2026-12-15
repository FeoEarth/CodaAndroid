// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentResolver
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore.Images.Media
import java.io.File

/** Publish only complete PNGs. On older versions the file must exist before it is indexed. */
@Suppress("DEPRECATION")
internal fun saveReportToAlbum(resolver: ContentResolver, image: Bitmap) {
    val now = System.currentTimeMillis()
    val data = ContentValues().apply {
        put(Media.MIME_TYPE, "image/png")
        put(Media.DATE_TAKEN, now)
        put(Media.WIDTH, image.width)
        put(Media.HEIGHT, image.height)
    }
    if (Build.VERSION.SDK_INT < 29) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Coda")
        check(dir.mkdirs() || dir.isDirectory)
        val file = File.createTempFile("Coda-$now-", ".png", dir)
        try {
            file.outputStream().use { writeReportPng(image, it) }
            data.put(Media.DATA, file.absolutePath)
            data.put(Media.DISPLAY_NAME, file.name)
            data.put(Media.SIZE, file.length())
            checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, data))
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
        return
    }
    data.put(Media.DISPLAY_NAME, "Coda-$now.png")
    data.put(Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Coda")
    data.put(Media.IS_PENDING, 1)
    val uri = checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, data))
    try {
        checkNotNull(resolver.openOutputStream(uri)).use { writeReportPng(image, it) }
        val publish = ContentValues().apply { put(Media.IS_PENDING, 0) }
        check(resolver.update(uri, publish, null, null) == 1)
    } catch (failure: Exception) {
        runRequest { resolver.delete(uri, null, null) }
        throw failure
    }
}
