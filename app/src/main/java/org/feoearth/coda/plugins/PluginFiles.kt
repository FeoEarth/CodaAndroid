// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

internal class PluginFile(val name: String, val size: Long, val mimeType: String, val open: () -> InputStream)

internal class PluginHandles {
    private val handles = ConcurrentHashMap<String, Pair<Uri, PluginFile>>()
    private val descriptors = ConcurrentHashMap<String, JSONObject>()

    fun register(context: Context, uri: Uri): String {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank())
        val resolver = context.contentResolver
        val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val (name, length) = resolver.query(uri, fields, null, null, null)?.use { rows ->
            require(rows.moveToFirst())
            val size = rows.getColumnIndex(OpenableColumns.SIZE)
            (rows.getString(rows.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) ?: "audio")
                .substringAfterLast('/').substringAfterLast('\\').take(256) to
                if (size < 0 || rows.isNull(size)) -1L else rows.getLong(size)
        } ?: throw PluginFailure("file", "文件不可访问")
        val actual = if (length >= 0) length else resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        if (actual < 0) throw PluginFailure("unsupported", "此文件提供方没有返回文件大小")
        val file = PluginFile(name, actual, resolver.getType(uri) ?: "application/octet-stream") {
            resolver.openInputStream(uri) ?: throw PluginFailure("file", "文件已不可访问")
        }
        if (handles.size >= 32) throw PluginFailure("busy", "同时打开的文件过多")
        return pluginNonce().also { handles[it] = uri to file }
    }

    operator fun get(handle: String) = handles[handle]?.second ?: denyPlugin("文件授权已失效")
    fun release(handle: String) { handles.remove(handle); descriptors.remove(handle) }
    fun clear() { handles.clear(); descriptors.clear() }

    fun describe(context: Context, handle: String, check: () -> Unit): JSONObject {
        val file = get(handle)
        descriptors[handle]?.let { return it }
        val hash = MessageDigest.getInstance("MD5")
        file.open().use { stream ->
            val block = ByteArray(128 * 1024)
            var total = 0L
            while (true) {
                check()
                val count = stream.read(block)
                if (count < 0) break
                total += count
                if (total > file.size) throw EOFException()
                hash.update(block, 0, count)
            }
            if (total != file.size) throw EOFException()
        }
        val info = JSONObject().put("name", file.name).put("size", file.size)
            .put("md5", Hex.lower(hash.digest())).put("extension", file.name.substringAfterLast('.', "").lowercase())
            .put("isAudio", file.mimeType.startsWith("audio/"))
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(context, handles.getValue(handle).first)
            info.put("isAudio", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
                .put("title", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.take(2048))
                .put("artist", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.take(2048))
                .put("album", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.take(2048))
                .put("durationMs", reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
        } catch (_: IllegalArgumentException) {
            // An opaque document can have a valid size and hash without ID3 metadata.
        } finally { reader.release() }
        check()
        descriptors[handle] = info
        return info
    }
}

internal fun PluginFile.readSlice(offset: Long, length: Long, check: () -> Unit): String {
    if (offset !in 0..size || length !in -1..(size - offset))
        throw PluginFailure("invalid-argument", "文件读取范围无效")
    val count = if (length == -1L) size - offset else length
    if (count > 8L * 1024 * 1024) throw PluginFailure("too-large", "请分段读取或使用流式上传")
    val bytes = ByteArray(count.toInt())
    open().use { stream ->
        var remaining = offset
        while (remaining > 0) {
            check()
            val skipped = stream.skip(remaining)
            if (skipped == 0L && stream.read() < 0) throw EOFException()
            remaining -= maxOf(1L, skipped)
        }
        var position = 0
        while (position < bytes.size) {
            check()
            val read = stream.read(bytes, position, bytes.size - position)
            if (read <= 0) throw EOFException()
            position += read
        }
    }
    return Base64.getEncoder().encodeToString(bytes)
}
