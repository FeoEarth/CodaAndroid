// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.provider.MediaStore.Images.Media
import androidx.core.graphics.createBitmap
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
@Suppress("DEPRECATION")
class ReportAlbumTest {
    private val resolver get() = RuntimeEnvironment.getApplication().contentResolver

    @Test fun publishesAfterWriting() {
        val shadow = shadowOf(resolver)
        saveReportToAlbum(resolver, createBitmap(24, 36))
        val row = shadow.insertStatements.single().contentValues
        assertEquals("Pictures/Coda", row.getAsString(Media.RELATIVE_PATH))
        assertEquals("image/png", row.getAsString(Media.MIME_TYPE))
        assertEquals(1, row.getAsInteger(Media.IS_PENDING))
        assertEquals(0, shadow.updateStatements.single().contentValues.getAsInteger(Media.IS_PENDING))
    }

    @Test fun discardsPartialImageOnFailure() {
        val shadow = shadowOf(resolver)
        shadow.registerOutputStream(Media.EXTERNAL_CONTENT_URI.buildUpon().appendPath("1").build(),
            object : OutputStream() {
                override fun write(b: Int) = Unit
                override fun close() = throw IOException("disk full")
            })
        assertThrows(IOException::class.java) { saveReportToAlbum(resolver, createBitmap(24, 36)) }
        assertTrue(shadow.updateStatements.isEmpty())
        assertEquals(1, shadow.deleteStatements.size)
    }

    @Test @Config(sdk = [26])
    fun indexesCompletedLegacyImage() {
        val shadow = shadowOf(resolver)
        saveReportToAlbum(resolver, createBitmap(24, 36))
        val row = shadow.insertStatements.single().contentValues
        val file = File(row.getAsString(Media.DATA))
        assertTrue(file.length() > 0)
        assertTrue(file.parent!!.endsWith("Pictures/Coda"))
        assertEquals(file.length(), row.getAsLong(Media.SIZE))
        file.delete()
    }
}
