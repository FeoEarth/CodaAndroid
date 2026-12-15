// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

internal data class SyncEntry(
    val name: String, val directory: Boolean, val key: String, val stamp: String = "",
    val size: Long = 0, val modified: Long = 0,
)

/** Paths never originate from a remote record. Only exact names in the selected tree are used. */
internal interface SyncStorage {
    val root: SyncEntry
    fun list(parent: SyncEntry): List<SyncEntry>
    fun mkdir(parent: SyncEntry, name: String): SyncEntry
    fun read(entry: SyncEntry, limit: Int): ByteArray
    fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray)
    fun delete(entry: SyncEntry)
}

internal fun String.syncComponent() = isNotBlank() && this != "." && this != ".." &&
    length <= 255 && none { it == '/' || it == '\\' || it.isISOControl() }

internal class FolderStorage(context: Context, private val tree: Uri) : SyncStorage {
    private val resolver = context.contentResolver
    private val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
    private fun doc(key: String) = DocumentsContract.buildDocumentUriUsingTree(tree, key)
    private fun rows(uri: Uri): List<SyncEntry> = resolver.query(uri, columns, null, null, null)?.use { c ->
        if (c.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) throw IOException("文件仍在下载")
        buildList {
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                if (!name.syncComponent()) continue
                add(SyncEntry(name, c.getString(1) == Document.MIME_TYPE_DIR, c.getString(2),
                    size = c.getLong(3), modified = c.getLong(4)))
            }
        }
    } ?: throw IOException("无法访问同步目录")
    override val root = rows(doc(DocumentsContract.getTreeDocumentId(tree))).single { it.directory }

    override fun list(parent: SyncEntry) =
        rows(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.key))

    private fun create(parent: SyncEntry, type: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, doc(parent.key), type, name)
            ?: throw IOException("无法创建同步文件")

    override fun mkdir(parent: SyncEntry, name: String): SyncEntry {
        val directory = rows(create(parent, Document.MIME_TYPE_DIR, name)).single()
        if (directory.name != name || !directory.directory) throw IOException("目录已发生变化")
        return directory
    }

    override fun read(entry: SyncEntry, limit: Int): ByteArray {
        if (entry.directory || entry.size > limit) throw IOException("同步文件大小无效")
        val stream = resolver.openInputStream(doc(entry.key)) ?: throw IOException("同步文件不可用")
        return stream.use {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count > limit - output.size()) throw IOException("同步文件过大")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun rename(from: Uri, name: String): Uri {
        val moved = DocumentsContract.renameDocument(resolver, from, name)
            ?: throw IOException("文件提供方无法原子更新")
        if (rows(moved).single().name != name) throw IOException("文件提供方修改了同步文件名")
        return moved
    }

    // Commit the pointer last. Retain a recoverable previous version only during the swap.
    override fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray) {
        val temp = create(parent, "application/octet-stream", "coda-${UUID.randomUUID()}.part")
        var backup: Uri? = null
        try {
            val stream = resolver.openOutputStream(temp, "wt") ?: throw IOException("无法写入同步目录")
            stream.use { it.write(data) }
            val entries = list(parent)
            if (entries.firstOrNull { it.name == name } != expected) throw IOException("同步文件已被更新")
            if (expected != null) {
                val previous = name.removeSuffix(".json") + ".previous.json"
                entries.firstOrNull { it.name == previous }?.let(::delete)
                backup = rename(doc(expected.key), previous)
            }
            rename(temp, name)
        } catch (error: Exception) {
            backup?.let { runCatching { rename(it, name) } }
            runCatching { DocumentsContract.deleteDocument(resolver, temp) }
            throw error
        }
        backup?.let { DocumentsContract.deleteDocument(resolver, it) }
    }

    override fun delete(entry: SyncEntry) {
        if (entry.directory || !DocumentsContract.deleteDocument(resolver, doc(entry.key)))
            throw IOException("无法移除旧同步记录")
    }
}

internal class ICloudStorage(private val context: Context, folder: String) : SyncStorage {
    private val generation = ICloudSession.generation
    override val root = SyncEntry(folder.substringAfterLast('/'), true, folder)
    private fun path(parent: SyncEntry, name: String): String {
        require(name.syncComponent())
        return parent.key.trimEnd('/') + "/" + name
    }
    private fun call(op: String, path: String, etag: String? = null, data: ByteArray? = null): JSONObject {
        val request = JSONObject().put("op", op).put("path", path).put("etag", etag)
        if (op == "list" && path == root.key) request.put("fresh", true)
        if (data != null) request.put("data", Base64.encodeToString(data, Base64.NO_WRAP))
        return ICloudSession.call(context, request, generation)
    }

    override fun list(parent: SyncEntry): List<SyncEntry> {
        val entries = call("list", parent.key).getJSONArray("items")
        return buildList {
            repeat(entries.length()) {
                val item = entries.getJSONObject(it)
                val name = item.getString("name")
                if (name.syncComponent()) add(SyncEntry(name, item.getBoolean("dir"), path(parent, name),
                    item.optString("etag"), item.optLong("size"), item.optLong("modified")))
            }
        }
    }
    override fun mkdir(parent: SyncEntry, name: String): SyncEntry {
        val target = path(parent, name)
        call("mkdir", target)
        return SyncEntry(name, true, target)
    }
    override fun read(entry: SyncEntry, limit: Int): ByteArray {
        if (entry.directory || entry.size > limit) throw IOException("同步文件大小无效")
        // A fresh directory listing supplies a server version. Never retain credentials
        // or packages here. A changed session cannot hit an old account's entry.
        val version = if (entry.stamp.isNotBlank() && entry.name !in setOf("accounts.json", "accounts.previous.json") &&
            !entry.key.contains("/Packages/")) "$generation\u0000${entry.key}\u0000${entry.stamp}" else null
        version?.let { cache.get(it) }?.takeIf { it.size <= limit }?.let { return it }
        val encoded = call("read", entry.key, entry.stamp).getString("data")
        if (encoded.length > (limit + 2) / 3 * 4) throw IOException("同步文件过大")
        return Base64.decode(encoded, Base64.DEFAULT).also {
            if (it.size > limit) throw IOException("同步文件过大")
            if (version != null && it.size <= 512 * 1024) cache.put(version, it)
        }
    }

    private companion object {
        val cache = object : android.util.LruCache<String, ByteArray>(2 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ByteArray) = value.size + key.length * 2 + 64
        }
    }
    override fun replace(parent: SyncEntry, name: String, expected: SyncEntry?, data: ByteArray) {
        if (expected != null && expected.stamp.isBlank()) throw IOException("无法核对远端文件版本")
        call("write", path(parent, name), expected?.stamp.orEmpty(), data)
    }
    override fun delete(entry: SyncEntry) {
        if (entry.directory || entry.stamp.isBlank()) throw IOException("无法核对远端文件版本")
        call("delete", entry.key, entry.stamp)
    }
}
