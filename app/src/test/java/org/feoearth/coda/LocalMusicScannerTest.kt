// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalMusicScannerTest {
    class Documents : ContentProvider() {
        var incomplete = false
        var modified = 123L
        var published = true
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            val result = MatrixCursor(projection!!)
            when (DocumentsContract.getDocumentId(uri)) {
                "root" -> {
                    result.addRow(arrayOf<Any>("music", "Albums", Document.MIME_TYPE_DIR, 0, 0))
                    result.addRow(arrayOf<Any>("ignore", "readme.txt", "text/plain", 16, 12))
                }
                "music" -> {
                    if (incomplete) return null
                    result.addRow(arrayOf<Any>("root", "Loop", Document.MIME_TYPE_DIR, 0, 0))
                    if (published) result.addRow(arrayOf<Any>("song", "one.flac", "audio/flac", 55, modified))
                }
                "song" -> result.addRow(arrayOf<Any>("one.flac", 55, modified))
            }
            return result
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("write attempted")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) =
            error("write attempted")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("delete attempted")
    }

    @Test fun recursiveReadOnlyTreeIsIncrementalAndPartialWalkDoesNotPrune() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val authority = "coda.test.saf"
        val provider = Robolectric.setupContentProvider(Documents::class.java, authority)
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
        val name = UUID.randomUUID().toString()
        val db = LocalMusicIndex(context, name).open()
        var probes = 0
        fun scanner() = LocalMusicScanner(context, db, {}) { file ->
            probes++
            LocalProbe(file, LocalTags(mapOf(LocalField.Title to "song$probes"), 1000), "fingerprint")
        }
        try {
            assertTrue(runCatching { scanner().tree(tree) }.exceptionOrNull() is SecurityException)
            assertTrue(runCatching { scanner().device() }.exceptionOrNull() is SecurityException)
            scanner().grant(tree)
            val grant = context.contentResolver.persistedUriPermissions.first { it.uri == tree }
            assertTrue(grant.isReadPermission)
            assertFalse(grant.isWritePermission)
            assertEquals(1, scanner().tree(tree).delta.added)
            val first = db.page(LocalQuery()).songs.single().track
            assertEquals("root/Albums", db.details(first.id)!!.folder)
            assertEquals(0, scanner().tree(tree).inspected)
            assertEquals(1, probes)
            provider.modified++
            assertEquals(1, scanner().tree(tree).delta.changed)
            assertEquals("song2", db.find(first.id)!!.track.title)
            provider.incomplete = true
            assertTrue(runCatching { scanner().tree(tree) }.exceptionOrNull() is IOException)
            assertTrue(db.find(first.id)!!.available)
            provider.incomplete = false
            val manual = DocumentsContract.buildDocumentUri(authority, "song")
            scanner().manual(listOf(manual, manual))
            assertEquals(1, db.page(LocalQuery()).songs.size)
            provider.published = false
            scanner().tree(tree)
            assertTrue(db.find(first.id)!!.available)
            assertEquals(manual.toString(), db.find(first.id)!!.track.localUri)
            context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertTrue(runCatching { scanner().tree(tree) }.exceptionOrNull() is SecurityException)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
