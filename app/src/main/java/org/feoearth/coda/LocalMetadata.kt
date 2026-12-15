// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.MediaMetadataRetriever as Retriever
import androidx.core.net.toUri
import android.os.Build
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest

/** Bounded, read-only inspection. Pictures and full lyrics are deferred until display/playback. */
internal class LocalMetadata(private val context: Context) {
    private val buffer = ByteArray(128 * 1024)

    fun inspect(file: LocalFile): LocalProbe {
        val uri = file.uri.toUri()
        require(uri.scheme == "content" || uri.scheme == "file")
        val asset = context.contentResolver.openAssetFileDescriptor(uri, "r") ?: throw IOException()
        var signature: String? = null
        val (embedded, header) = asset.use {
            val length = asset.length
            asset.createInputStream().use { input ->
                var size = 0
                while (size < buffer.size) {
                    val read = input.read(buffer, size, buffer.size - size)
                    if (read <= 0) break
                    size += read
                    if (size >= 16_384 && buffer[0] != 'I'.code.toByte() &&
                        buffer[0] != 'f'.code.toByte() && buffer[0] != 'O'.code.toByte()) break
                }
                if (size == 0) throw IOException()
                val bytes = if (size == buffer.size) buffer else buffer.copyOf(size)
                if (asset.startOffset == 0L && length > 0) signature = sample(input.channel, length)
                val extra = runCatching {
                    if (asset.startOffset == 0L && size >= 8 && String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp")
                        EmbeddedLyricTags.readMp4(input.channel)
                    else EmbeddedLyricTags.readPrefix(bytes)
                }.getOrDefault(EmbeddedLyricTags())
                extra to runCatching { AudioHeader.specification(bytes) }.getOrNull()
            }
        }
        val retriever = Retriever()
        val tags = try {
            val valid = runCatching { retriever.setDataSource(context, uri) }.isSuccess
            fun text(key: Int) = if (!valid) "" else runCatching {
                retriever.extractMetadata(key)?.trim()?.take(512)
            }.getOrNull().orEmpty()
            val rate = if (Build.VERSION.SDK_INT >= 31) text(Retriever.METADATA_KEY_SAMPLERATE).toIntOrNull() else null
            val bits = if (Build.VERSION.SDK_INT >= 31) text(Retriever.METADATA_KEY_BITS_PER_SAMPLE).toIntOrNull() else null
            val audio = if (header == null || header.channels <= 0 || header.sampleRate <= 0)
                OfficialAudioProbe.document(context, uri) else null
            val spec = audio?.specification ?: header
            if (spec == null && text(Retriever.METADATA_KEY_HAS_AUDIO) != "yes") throw IOException("无法识别音频")
            val fallback = LocalLyrics.filenameIdentity(file.name)
            val fields = buildMap {
                put(LocalField.Title, text(Retriever.METADATA_KEY_TITLE).ifBlank { fallback.first.ifEmpty { file.name } })
                put(LocalField.Artist, text(Retriever.METADATA_KEY_ARTIST).ifBlank { fallback.second })
                put(LocalField.Album, text(Retriever.METADATA_KEY_ALBUM))
                put(LocalField.AlbumArtist, text(Retriever.METADATA_KEY_ALBUMARTIST))
                put(LocalField.Genre, text(Retriever.METADATA_KEY_GENRE))
                put(LocalField.Disc, text(Retriever.METADATA_KEY_DISC_NUMBER))
                put(LocalField.Number, text(Retriever.METADATA_KEY_CD_TRACK_NUMBER))
                put(LocalField.Year, text(Retriever.METADATA_KEY_YEAR))
                put(LocalField.Composer, text(Retriever.METADATA_KEY_COMPOSER))
                put(LocalField.Author, text(Retriever.METADATA_KEY_WRITER))
                putAll(embedded.fields)
            }.filterValues { it.isNotBlank() }
            LocalTags(fields, text(Retriever.METADATA_KEY_DURATION).toLongOrNull() ?: audio?.duration ?: 0L,
                spec?.mime ?: text(Retriever.METADATA_KEY_MIMETYPE),
                rate ?: spec?.sampleRate ?: 0, bits ?: spec?.bitsPerSample ?: 0, spec?.channels ?: 0,
                text(Retriever.METADATA_KEY_BITRATE).toIntOrNull() ?: spec?.bitrate ?: 0)
        } finally { runCatching { retriever.release() } }
        return LocalProbe(file, tags, signature)
    }

    companion object {
        /** A relocation hint, never proof that two live files should be collapsed. */
        fun sample(channel: SeekableByteChannel, size: Long): String? = runCatching {
            if (size <= 0 || size != channel.size()) return null
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(ByteBuffer.allocate(8).putLong(size).array())
            val bytes = ByteBuffer.allocate(minOf(8192L, size).toInt())
            val last = size - bytes.capacity()
            for (offset in listOf(0L, last / 2, last).distinct()) {
                channel.position(offset)
                bytes.clear()
                while (bytes.hasRemaining()) if (channel.read(bytes) <= 0) return null
                digest.update(bytes.array())
            }
            Hex.lower(digest.digest())
        }.getOrNull()
    }
}
