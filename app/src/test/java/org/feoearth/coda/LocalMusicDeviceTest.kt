// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 35])
class LocalMusicDeviceTest {
    class Media : ContentProvider() {
        var generation = 1L
        var queries = 0
        var selection = ""
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
            queries++
            this.selection = selection.orEmpty()
            require(uri == MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)
            return MatrixCursor(requireNotNull(projection)).also { rows ->
                rows.addRow(projection.map { key ->
                    when (key) {
                        "_id" -> 22L
                        "_display_name" -> "Song.flac"
                        "_size" -> 1_000_000L
                        "date_modified" -> 100L
                        "generation_modified" -> generation
                        "relative_path" -> "Music/"
                        "volume_name" -> "external_primary"
                        else -> error("Unexpected column $key")
                    }
                })
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("write attempted")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
            error("write attempted")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("delete attempted")
    }

    @Test fun deviceQueriesOnlyRunWithAudioPermissionAndRespectProviderGeneration() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val permission = audioPermission(Build.VERSION.SDK_INT)
        val media = Robolectric.setupContentProvider(Media::class.java, "media")
        val name = UUID.randomUUID().toString()
        val db = LocalMusicIndex(context, name).open()
        fun scanner() = LocalMusicScanner(context, db, {}) { file ->
            LocalProbe(file, LocalTags(mapOf(LocalField.Title to "Song"), 2000))
        }
        try {
            shadowOf(context).denyPermissions(permission)
            assertTrue(runCatching { scanner().device() }.exceptionOrNull() is SecurityException)
            assertEquals(0, media.queries)
            shadowOf(context).grantPermissions(permission)
            assertEquals(1, scanner().device().delta.added)
            assertTrue(media.selection.contains("is_music"))
            assertEquals(Build.VERSION.SDK_INT >= 29, media.selection.contains("is_pending"))
            assertEquals(Build.VERSION.SDK_INT >= 30, media.selection.contains("is_trashed"))
            val track = db.page(LocalQuery()).songs.single().track
            assertEquals("22", Uri.parse(track.localUri).lastPathSegment)
            assertEquals(0, scanner().device().inspected)
            media.generation++
            assertEquals(if (Build.VERSION.SDK_INT >= 30) 1 else 0, scanner().device().inspected)
            assertEquals(track.id, db.page(LocalQuery()).songs.single().track.id)
            shadowOf(context).denyPermissions(permission)
            assertTrue(runCatching { scanner().device() }.exceptionOrNull() is SecurityException)
            assertEquals(3, media.queries)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
