// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

internal fun audioPermission(api: Int) = if (api >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

internal fun Context.canScanAudio() =
    checkSelfPermission(audioPermission(Build.VERSION.SDK_INT)) == PackageManager.PERMISSION_GRANTED

/** A tree child and OpenDocument can name the same provider object with different URIs. */
internal fun documentLocator(uri: Uri): String {
    val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return uri.toString()
    return "doc:${uri.authority}:$id"
}

private const val EXTERNAL_DOCUMENTS = "com.android.externalstorage.documents"

internal fun mediaLocator(volume: String?, folder: String?, name: String, uri: Uri): String {
    if (volume.isNullOrBlank() || folder == null) return uri.toString()
    val storage = if (volume == "external_primary") "primary" else volume.uppercase(Locale.ROOT)
    return "doc:$EXTERNAL_DOCUMENTS:$storage:${folder.trimStart('/')}$name"
}

internal data class ScanReport(
    val seen: Int, val inspected: Int, val failed: Int, val delta: ScanDelta, val segments: Int = 0,
) {
    fun message(): String = buildList {
        add("扫描 $seen 首")
        add("新增 ${delta.added}")
        if (delta.changed > 0) add("更新 ${delta.changed}")
        if (delta.moved > 0) add("恢复 ${delta.moved}")
        if (delta.missing > 0) add("失效 ${delta.missing}")
        if (failed > 0) add("无法读取 $failed")
        if (segments > 0) add("分轨 $segments")
    }.joinToString(" · ")
}

/** One scan at a time, bounded batches. Do not hold the index write lock while calling providers. */
internal class LocalMusicScanner(
    private val context: Context, private val db: LocalMusicIndex,
    private val progress: (Int) -> Unit,
    private val inspect: (LocalFile) -> LocalProbe = LocalMetadata(context)::inspect,
) {
    private val resolver get() = context.contentResolver
    private val batch = ArrayList<LocalProbe>(128)
    private var seen = 0
    private var failed = 0
    private var inspected = 0

    private suspend fun visit(file: LocalFile, source: String, force: Boolean = false) {
        currentCoroutineContext().ensureActive()
        val probe = if (!force && db.current(file, source)) LocalProbe(file) else {
            inspected++
            try { inspect(file) } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                failed++
                LocalProbe(file, readable = false)
            }
        }
        batch.add(probe)
        if (++seen % 32 == 0) progress(seen)
        if (batch.size >= 128) flush()
    }

    private fun flush() {
        if (batch.isNotEmpty()) db.stage(batch)
        batch.clear()
    }

    private suspend fun finish(source: String, replace: Boolean, repair: String? = null): ScanReport {
        flush()
        currentCoroutineContext().ensureActive()
        return ScanReport(seen, inspected, failed, db.finishScan(source, replace, repair))
    }

    fun grant(uri: Uri) {
        require(uri.scheme == "content" && uri.authority != context.packageName + ".localart")
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun document(uri: Uri): LocalFile {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, Document.COLUMN_LAST_MODIFIED)
        val rows = try { resolver.query(uri, columns, null, null, null) }
        catch (_: IllegalArgumentException) { resolver.query(uri, columns.copyOfRange(0, 2), null, null, null) }
        return rows?.use {
            if (!it.moveToFirst()) throw FileNotFoundException()
            fun long(key: String) = it.getColumnIndex(key).takeIf { index -> index >= 0 && !it.isNull(index) }
                ?.let(it::getLong) ?: -1L
            val name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: "本地音频"
            LocalFile(documentLocator(uri), uri.toString(), name, "手动导入", long(OpenableColumns.SIZE),
                long(Document.COLUMN_LAST_MODIFIED))
        } ?: throw IOException()
    }

    suspend fun manual(uris: List<Uri>?, repair: String? = null): ScanReport {
        db.beginScan()
        val input = uris?.distinct() ?: db.manualDocuments().map(Uri::parse)
        if (repair != null) require(input.size == 1)
        for (uri in input) {
            currentCoroutineContext().ensureActive()
            val file = try {
                if (uris != null) grant(uri)
                document(uri)
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (uris == null && error !is FileNotFoundException && error !is SecurityException)
                    throw IOException("文件提供程序暂时不可用", error)
                failed++
                continue
            }
            visit(file, MANUAL_AUDIO, force = repair != null)
        }
        return finish(MANUAL_AUDIO, uris == null, repair)
    }

    suspend fun tree(tree: Uri): ScanReport {
        val source = tree.toString()
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission }) throw SecurityException()
        db.beginScan()
        val root = DocumentsContract.getTreeDocumentId(tree)
        val folders = ArrayDeque<Pair<String, String>>()
        val visited = hashSetOf<String>()
        val cues = mutableListOf<Pair<Uri, String>>()
        folders.addLast(root to root.substringAfter(':').substringAfterLast('/').ifBlank { "音乐" })
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        while (folders.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val (parent, folder) = folders.removeLast()
            if (!visited.add(parent)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            val cursor = resolver.query(children, columns, null, null, null) ?: throw IOException()
            cursor.use {
                if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                    it.extras.containsKey(DocumentsContract.EXTRA_ERROR)) throw IOException()
                while (it.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val id = it.getString(0) ?: throw IOException()
                    val name = it.getString(1) ?: continue
                    val mime = it.getString(2).orEmpty()
                    if (mime == Document.MIME_TYPE_DIR) {
                        if (folder.length + name.length > 4096 || visited.size + folders.size > 100_000) throw IOException()
                        folders.addLast(id to "$folder/$name")
                        continue
                    }
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    if (ext == "cue") {
                        if (cues.size < 4096) cues += uri to folder else failed++
                    } else if (ext in audioTypes || mime.startsWith("audio/") && ext !in ignoredTypes) {
                        visit(LocalFile(documentLocator(uri), uri.toString(), name, folder,
                            if (it.isNull(3)) -1 else it.getLong(3), if (it.isNull(4)) -1 else it.getLong(4)), source)
                    }
                }
            }
        }
        val scan = finish(source, true)
        var segments = 0
        for ((uri, folder) in cues) {
            currentCoroutineContext().ensureActive()
            try {
                val text = resolver.openInputStream(uri)?.use(LocalPlaylists::read) ?: throw IOException()
                val result = LocalPlaylists.importCue(db, text, folder)
                segments += result.imported
                failed += result.skipped
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                failed++
            }
        }
        return scan.copy(segments = segments, failed = failed)
    }

    suspend fun device(): ScanReport {
        if (!context.canScanAudio()) throw SecurityException()
        db.beginScan()
        val audio = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val columns = mutableListOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED)
        if (Build.VERSION.SDK_INT >= 29) {
            columns.add(MediaStore.Audio.Media.RELATIVE_PATH)
            columns.add(MediaStore.Audio.Media.VOLUME_NAME)
        }
        if (Build.VERSION.SDK_INT >= 30) columns.add(MediaStore.Audio.Media.GENERATION_MODIFIED)
        val selection = buildString {
            append("is_music!=0")
            if (Build.VERSION.SDK_INT >= 29) append(" AND is_pending=0")
            if (Build.VERSION.SDK_INT >= 30) append(" AND is_trashed=0")
        }
        val cursor = resolver.query(audio, columns.toTypedArray(), selection, null, null) ?: throw IOException()
        cursor.use {
            while (it.moveToNext()) {
                currentCoroutineContext().ensureActive()
                val name = it.getString(1) ?: continue
                val relative = if (it.columnCount > 4) it.getString(4) else null
                val volume = if (it.columnCount > 5) it.getString(5) else null
                val collection = if (Build.VERSION.SDK_INT >= 29 && volume != null)
                    MediaStore.Audio.Media.getContentUri(volume) else audio
                val uri = ContentUris.withAppendedId(collection, it.getLong(0))
                val stamp = if (it.columnCount > 6 && it.getLong(6) > 0) it.getLong(6) else it.getLong(3) * 1000L
                visit(LocalFile(mediaLocator(volume, relative, name, uri), uri.toString(), name,
                    relative?.trimEnd('/') ?: "设备音乐", it.getLong(2), stamp), DEVICE_AUDIO)
            }
        }
        if (!context.canScanAudio()) throw SecurityException()
        return finish(DEVICE_AUDIO, true)
    }

    companion object {
        private val audioTypes = setOf("flac", "mp3", "alac", "aac", "wav", "ogg", "oga", "opus", "m4a",
            "m4b", "aif", "aiff", "wma", "ape", "wv", "ac3", "eac3", "amr", "mka")
        private val ignoredTypes = setOf("m3u", "m3u8", "pls", "lrc", "xspf")
    }
}
