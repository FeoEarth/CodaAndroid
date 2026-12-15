// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalMusicMetadataTest {
    @Test fun inspectPcmAndEditOrResetMetadataWithoutModifyingAudio() {
        val context = RuntimeEnvironment.getApplication()
        val source = File.createTempFile("music", ".wav", context.cacheDir)
        val data = ByteBuffer.allocate(44 + 24_000).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + 24_000).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(48_000).putInt(288_000).putShort(6).putShort(24)
            .put("data".toByteArray()).putInt(24_000).array()
        val name = UUID.randomUUID().toString()
        val db = LocalMusicIndex(context, name).open()
        try {
            source.writeBytes(data)
            val uri = Uri.fromFile(source).toString()
            val file = LocalFile(uri, uri, "Artist - Song.wav", "Music", source.length(), source.lastModified())
            val probe = LocalMetadata(context).inspect(file)
            val tags = requireNotNull(probe.tags)
            assertEquals(48_000, tags.rate)
            assertEquals(24, tags.bits)
            assertEquals(2, tags.channels)
            assertEquals("Song", tags[LocalField.Title])
            assertEquals("Artist", tags[LocalField.Artist])
            db.beginScan()
            db.stage(listOf(probe))
            db.finishScan(MANUAL_AUDIO, false)
            val original = db.page(LocalQuery()).songs.single().track
            val cover = UUID.randomUUID().toString()
            db.setCover(original.id, cover)
            db.edit(original.id, mapOf(LocalField.Title to "Updated", LocalField.Year to "2026"))
            val result = db.details(original.id)!!
            assertTrue(result.track.artwork!!.endsWith("/$cover"))
            assertEquals("Updated", result.track.title)
            assertEquals(2026, result.track.localInfo!!.year)
            assertThrows(IllegalArgumentException::class.java) {
                db.edit(original.id, mapOf(LocalField.Year to "202607"))
            }
            assertEquals(result, db.details(original.id))
            assertEquals(cover, db.setCover(original.id, null))
            db.edit(original.id, null)
            assertEquals(original, db.find(original.id)?.track)
            assertArrayEquals(data, source.readBytes())
        } finally {
            source.delete()
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun artworkIsDownsampledAndProviderRejectsWriteAndUntrustedPaths() {
        val bitmap = Bitmap.createBitmap(1920, 640, Bitmap.Config.ARGB_8888)
        val png = ByteArrayOutputStream()
        try {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, png))
        } finally { bitmap.recycle() }
        val jpeg = ByteArrayOutputStream()
        LocalArtworkProvider.thumbnail(png.toByteArray(), jpeg)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size(), bounds)
        assertEquals("image/jpeg", bounds.outMimeType)
        assertEquals(960, bounds.outWidth)
        assertEquals(320, bounds.outHeight)
        assertThrows(IllegalArgumentException::class.java) {
            LocalArtworkProvider.thumbnail(byteArrayOf(1, 2), ByteArrayOutputStream())
        }
        val provider = LocalArtworkProvider()
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(Uri.parse("content://test/${UUID.randomUUID()}"), "rw")
        }
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(Uri.parse("content://test/%2F..%2Fsecret"), "r")
        }
    }
}
