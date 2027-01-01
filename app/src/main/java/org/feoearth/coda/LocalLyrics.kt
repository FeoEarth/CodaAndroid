// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale

internal data class LocalLyricInputs(
    val track: Track, val documents: Map<LyricSource, LyricDocument>,
    val checked: Set<LyricSource> = documents.keys,
)

internal class LocalLyrics(private val context: Context) {
    private val resolver = context.contentResolver

    fun grantRead(uri: Uri) = resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    fun available(track: Track, treeUri: String?): LocalLyricInputs {
        val uri = track.localUri?.let(Uri::parse) ?: return LocalLyricInputs(track, emptyMap())
        val current = if (track.localInfo == null && (track.localFilename == null || track.artist.isBlank() || track.artist == "本地文件")) {
            runCatching { readTrackMetadata(track, uri) }.getOrDefault(track)
        } else track
        val checked = mutableSetOf<LyricSource>()
        val tags = runCatching { readEmbedded(uri) }.onSuccess { checked += LyricSource.Embedded }
            .getOrDefault(EmbeddedLyricTags())
        val enriched = if (current.localInfo == null) current.copy(isrc = current.isrc ?: tags.isrc) else current
        val clip = enriched.localInfo?.takeIf { it.endMs != null || it.startMs > 0 }
        val duration = if (clip == null) enriched.duration else 0L
        val content = buildMap {
            tags.text?.let { lyrics ->
                decodeText(lyrics, "", duration).clipLocalLyrics(clip).takeIf(LyricDocument::hasContent)?.let { put(LyricSource.Embedded, it) }
            }
            val filename = enriched.localFilename ?: displayName(uri)
            val tree = if (androidx.core.provider.DocumentsContractCompat.isTreeUri(uri)) uri else null
            var searched = false
            fun lookup(folder: Uri?) = runCatching {
                sidecar(uri, filename, folder) { searched = true }
            }.getOrNull()
            val sidecar = lookup(treeUri?.let(Uri::parse) ?: tree)
                ?: tree?.takeIf { treeUri != null }?.let { lookup(it) }
            if (searched && sidecar == null) checked += LyricSource.Sidecar
            if (sidecar != null) runCatching { readFile(sidecar, duration).clipLocalLyrics(clip) }
                .onSuccess { checked += LyricSource.Sidecar }.getOrNull()
                ?.takeIf(LyricDocument::hasContent)?.let { put(LyricSource.Sidecar, it) }
        }
        return LocalLyricInputs(enriched, content, checked)
    }

    fun readFile(uri: Uri, duration: Long): LyricDocument {
        val bytes = resolver.openInputStream(uri)?.use(::readLyricBytes) ?: throw IOException("无法读取歌词文件")
        return decodeFile(bytes, displayName(uri), duration)
    }

    private fun readEmbedded(uri: Uri): EmbeddedLyricTags {
        val bytes = resolver.openInputStream(uri)?.use { firstBytes(it, 1_048_576) } ?: return EmbeddedLyricTags()
        if (String(bytes, 0, minOf(bytes.size, 8), Charsets.ISO_8859_1).endsWith("ftyp")) {
            return resolver.openFileDescriptor(uri, "r")?.use { file ->
                java.io.FileInputStream(file.fileDescriptor).channel.use(EmbeddedLyricTags::readMp4)
            } ?: EmbeddedLyricTags()
        }
        return EmbeddedLyricTags.readPrefix(bytes)
    }

    private fun displayName(uri: Uri): String = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull().orEmpty().ifBlank { uri.lastPathSegment?.substringAfterLast('/') ?: "" }

    private fun readTrackMetadata(original: Track, uri: Uri): Track {
        val filename = original.localFilename ?: displayName(uri)
        val fallback = filenameIdentity(filename)
        val metadata = MediaMetadataRetriever()
        try {
            runCatching { metadata.setDataSource(context, uri) }
            fun value(key: Int) = runCatching { metadata.extractMetadata(key) }.getOrNull()?.trim().orEmpty()
            val artist = value(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                .ifBlank { original.artist.takeUnless { it == "本地文件" }.orEmpty() }.ifBlank { fallback.second }
            val title = value(MediaMetadataRetriever.METADATA_KEY_TITLE)
                .ifBlank { original.title.takeIf { it != filename && it.isNotBlank() }.orEmpty() }
                .ifBlank { fallback.first }.ifBlank { "本地音频" }
            return original.copy(title = title, artist = artist, localFilename = filename,
                album = value(MediaMetadataRetriever.METADATA_KEY_ALBUM).ifBlank { original.album },
                duration = value(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: original.duration)
        } finally {
            runCatching { metadata.release() }
        }
    }

    private fun sidecar(audio: Uri, filename: String, tree: Uri?, searched: () -> Unit): Uri? {
        val base = filename.substringBeforeLast('.')
        if (base.isBlank()) return null
        if (audio.scheme == "file") {
            val folder = audio.path?.let(::File)?.parentFile
            if (folder?.canRead() == true) searched()
            return sidecarFormats.firstNotNullOfOrNull { ext ->
                folder?.let { File(it, "$base.$ext") }?.takeIf { it.isFile && it.canRead() }?.let(Uri::fromFile)
            }
        }
        if (tree == null || tree.authority != audio.authority) return null
        val root = DocumentsContract.getTreeDocumentId(tree)
        val id = DocumentsContract.getDocumentId(audio)
        val parent = if (id.contains('/')) id.substringBeforeLast('/') else id.substringBefore(':', "") + ":"
        val folder = when {
            id.startsWith("${root.trimEnd('/')}/") || id.startsWith(root) && root.endsWith(':') -> parent
            // Other document providers use opaque IDs. The user-selected
            // directory is the only place to look for the exact audio stem.
            root.none { it == '/' || it == ':' } -> root
            else -> return null
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder)
        val matches = resolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { rows ->
            buildMap {
                var read = 0
                while (rows.moveToNext() && read++ < 5_000) {
                    val name = rows.getString(1) ?: continue
                    val extension = name.substringAfterLast('.').lowercase(Locale.ROOT)
                    if (extension in sidecarFormats && name.substringBeforeLast('.').equals(base, true)) {
                        putIfAbsent(extension, rows.getString(0))
                    }
                }
                if (read <= 5_000) searched()
            }
        }.orEmpty()
        return sidecarFormats.firstNotNullOfOrNull(matches::get)?.let {
            DocumentsContract.buildDocumentUriUsingTree(tree, it)
        }
    }

    companion object {
        private val sidecarFormats = listOf("ttml", "yrc", "krc", "qrc", "lrcx", "lrc", "txt")
        private val trackNumber = Regex("""^\d{1,3}[. _-]+""")
        private val separator = Regex("""\s+[-–—]\s+""")

        internal fun filenameIdentity(filename: String): Pair<String, String> {
            val stem = filename.substringBeforeLast('.').replace(trackNumber, "").trim()
            val parts = stem.split(separator, limit = 2)
            return if (parts.size == 2) parts[1].trim() to parts[0].trim() else stem to ""
        }

        internal fun decodeFile(bytes: ByteArray, filename: String, duration: Long): LyricDocument {
            val extension = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (bytes.size >= 4 && String(bytes, 0, 4, Charsets.US_ASCII) == "krc1") {
                return Lyrics.document(KugouLyrics.decode(Base64.getEncoder().encodeToString(bytes)), duration)
            }
            val text = when {
                bytes.size >= 2 && bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte() -> bytes.toString(Charsets.UTF_16)
                bytes.size >= 2 && bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte() -> bytes.toString(Charsets.UTF_16)
                else -> runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
                    .getOrElse { bytes.toString(Charset.forName("GB18030")) }
            }.trimStart('\uFEFF')
            return decodeText(text, extension, duration)
        }

        private fun decodeText(text: String, extension: String, duration: Long): LyricDocument {
            val payload = when {
                extension == "ttml" || TtmlLyrics.matches(text) -> TrackLyrics("", "", text, "")
                extension == "lrcx" || text.contains("[kuwo:") -> TimedLyricFormats.decodeLyrics(text)
                extension == "qrc" || text.contains("<Lyric_1") -> QQMusicQrc.parse(
                    org.json.JSONObject().put("lyric", text), encoded = true)
                extension == "krc" || text.contains("[language:") -> TimedLyricFormats.adaptLyrics(text, "")
                else -> TrackLyrics(text, "", text, "")
            }
            return Lyrics.document(payload, duration, allowPlain = true)
        }

        private fun firstBytes(input: InputStream, limit: Int): ByteArray {
            val bytes = ByteArray(limit)
            var count = 0
            while (count < limit) {
                val read = input.read(bytes, count, limit - count)
                if (read <= 0) break
                count += read
            }
            return bytes.copyOf(count)
        }
    }
}

/** Media3's clock is relative to a CUE segment. Imported per-track lyrics already use that
 * clock, whereas a shared embedded/sidecar document addresses the complete image. */
internal fun LyricDocument.clipLocalLyrics(clip: LocalPlaybackInfo?): LyricDocument {
    if (clip == null || lines.isEmpty()) return this
    val start = clip.startMs
    val end = clip.endMs ?: Long.MAX_VALUE
    return copy(lines = lines.mapNotNull { row ->
        if (row.time !in start until end) return@mapNotNull null
        fun clipped(words: List<LyricSyllable>) = words.filter { it.time in start until end }.map { word ->
            word.copy(time = word.time - start, duration = word.duration.coerceAtMost(end - word.time))
        }
        row.copy(time = row.time - start, syllables = clipped(row.syllables),
            romanizationSyllables = clipped(row.romanizationSyllables),
            duration = row.duration?.coerceAtMost(end - row.time))
    }, plain = null)
}
