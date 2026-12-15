// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import java.io.FileNotFoundException
import java.io.IOException

internal abstract class AndroidExportFolder(protected val resolver: ContentResolver) : ExportFolder {
    override fun existingName(reference: String, bytes: Long): String? {
        val uri = Uri.parse(reference)
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return try {
            val rows = resolver.query(uri, columns, null, null, null) ?: throw IOException()
            rows.use {
                if (!it.moveToFirst() || (!it.isNull(1) && it.getLong(1) != bytes)) null else it.getString(0)
            }
        } catch (_: FileNotFoundException) {
            null
        }
    }

    protected abstract fun allocate(name: String, content: ExportContent): Uri
    protected abstract fun discard(uri: Uri)
    protected open fun finish(uri: Uri) = Unit

    final override fun create(name: String, content: ExportContent): String {
        // Both APIs allocate a new item and resolve collisions at the provider. Never look up
        // a child by name and truncate it. SAF providers may not support rename or seek.
        val uri = allocate(name, content)
        var complete = false
        try {
            val output = resolver.openOutputStream(uri, "w") ?: throw IOException()
            output.use { stream ->
                val copied = content.open().use { it.copyTo(stream, 128 * 1024) }
                if (copied <= 0 || copied != content.size) throw IOException()
            }
            finish(uri)
            complete = true
            return uri.toString()
        } finally {
            if (!complete) runCatching { discard(uri) }
        }
    }
}

internal class TreeExportFolder(resolver: ContentResolver, private val tree: Uri) : AndroidExportFolder(resolver) {
    private val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    fun validate(): String {
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission }) {
            throw SecurityException()
        }
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_FLAGS)
        val rows = resolver.query(root, columns, null, null, null) ?: throw IOException()
        return rows.use {
            if (!it.moveToFirst()) throw FileNotFoundException()
            if (it.getInt(1) and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE == 0) throw SecurityException()
            it.getString(0)?.take(80).orEmpty()
        }
    }

    override fun existingName(reference: String, bytes: Long): String? = try {
        super.existingName(reference, bytes)
    } catch (_: SecurityException) {
        // Some SAF providers deny access to children after they are moved out of the tree.
        validate()
        null
    }

    override fun allocate(name: String, content: ExportContent): Uri {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(content.format.extension) ?: content.format.mime
        return DocumentsContract.createDocument(resolver, root, mime, name) ?: throw IOException()
    }

    override fun discard(uri: Uri) {
        DocumentsContract.deleteDocument(resolver, uri)
    }
}

@RequiresApi(29)
internal class MusicExportFolder(resolver: ContentResolver) : AndroidExportFolder(resolver) {
    override fun allocate(name: String, content: ExportContent): Uri {
        val audio = content.format.mime.startsWith("audio/")
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = if (audio) MediaStore.Audio.Media.getContentUri(volume) else MediaStore.Downloads.getContentUri(volume)
        // Music accepts only audio. Downloads accepts lyrics and image sidecars without storage permissions.
        val directory = if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_DOWNLOADS
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(content.format.extension)
            put(MediaStore.MediaColumns.MIME_TYPE, if (audio) content.format.mime else mime ?: content.format.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/Coda/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return resolver.insert(collection, values) ?: throw IOException()
    }

    override fun finish(uri: Uri) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (resolver.update(uri, values, null, null) != 1) throw IOException()
    }

    override fun discard(uri: Uri) {
        resolver.delete(uri, null, null)
    }
}
