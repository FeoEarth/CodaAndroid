// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale

internal data class ExportOptions(
    val title: Boolean = true,
    val artist: Boolean = true,
    val album: Boolean = false,
    val artwork: Boolean = false,
    val lyrics: Boolean = false,
) {
    fun baseName(track: Track): String {
        val parts = listOfNotNull(
            track.title.takeIf { title },
            track.artist.takeIf { artist },
            track.album.takeIf { album },
        ).map { it.replace(unsafe, "_").trim { c -> c.isWhitespace() || c == '.' } }
            .filter(String::isNotBlank)
        if (parts.isEmpty()) return "Coda-${Hashing.sha256Hex(track.id).take(12)}"
        // Reserve space for extensions and provider-added collision suffixes on FAT and ext4.
        val allowance = 180 / parts.size
        return parts.joinToString(" - ") { part ->
            val bytes = part.take(allowance).toByteArray()
            var end = minOf(bytes.size, allowance)
            while (end < bytes.size && bytes[end].toInt() and 0xc0 == 0x80) end--
            String(bytes, 0, end, Charsets.UTF_8).trimEnd(' ', '.').replace('?', '_')
        }
    }

    private companion object {
        val unsafe = Regex("""[\p{Cc}\p{Cf}\\/:*?"<>|]+""")
    }
}

internal data class ExportFormat(val extension: String, val mime: String) {
    companion object {
        // Never derive extensions from an untrusted file name, URL or arbitrary MIME subtype.
        fun audio(header: ByteArray): ExportFormat? {
            val magic = String(header, Charsets.ISO_8859_1)
            return when {
                magic.startsWith("fLaC") -> ExportFormat("flac", "audio/flac")
                magic.startsWith("OggS") -> ExportFormat("ogg", "audio/ogg")
                magic.startsWith("RIFF") && magic.startsWith("WAVE", 8) -> ExportFormat("wav", "audio/wav")
                magic.startsWith("ftyp", 4) && magic.length >= 12 -> ExportFormat("m4a", "audio/mp4")
                header.size >= 7 && header[0].toInt() == -1 -> when {
                    header[1].toInt() and 0xf6 == 0xf0 -> ExportFormat("aac", "audio/aac")
                    header[1].toInt() and 0xe6 == 0xe2 -> ExportFormat("mp3", "audio/mpeg")
                    else -> null
                }
                else -> null
            }
        }

        fun artwork(header: ByteArray): ExportFormat? {
            val magic = String(header, Charsets.ISO_8859_1)
            return when {
                magic.startsWith("\u00ff\u00d8\u00ff") -> ExportFormat("jpg", "image/jpeg")
                magic.startsWith("\u0089PNG") -> ExportFormat("png", "image/png")
                magic.startsWith("GIF8") -> ExportFormat("gif", "image/gif")
                magic.startsWith("RIFF") && magic.startsWith("WEBP", 8) -> ExportFormat("webp", "image/webp")
                magic.startsWith("ftypavif", 4) -> ExportFormat("avif", "image/avif")
                magic.startsWith("ftyphei", 4) -> ExportFormat("heic", "image/heic")
                magic.startsWith("BM") -> ExportFormat("bmp", "image/bmp")
                else -> null
            }
        }
    }
}

internal data class ExportContent(val format: ExportFormat, val size: Long, val open: () -> InputStream) {
    companion object {
        fun fromFile(file: File, audio: Boolean): ExportContent? {
            val header = RandomAccessFile(file, "r").use { input ->
                val bytes = ByteArray(16)
                var length = input.read(bytes)
                // ID3 also occurs before ADTS, so identify the payload after the tag.
                if (audio && length >= 10 && String(bytes, 0, 3, Charsets.US_ASCII) == "ID3") {
                    if ((6..9).any { bytes[it] < 0 }) return null
                    val size = (6..9).fold(0L) { total, i -> (total shl 7) + bytes[i] }
                    val footer = bytes[3].toInt() == 4 && bytes[5].toInt() and 0x10 != 0
                    input.seek(size + if (footer) 20L else 10L)
                    length = input.read(bytes)
                }
                bytes.copyOf(length.coerceAtLeast(0))
            }
            val format = if (audio) ExportFormat.audio(header) else ExportFormat.artwork(header)
            return format?.let { ExportContent(it, file.length(), file::inputStream) }
        }

        fun lyrics(document: LyricDocument): ExportContent? {
            val timed = document.lines.any { !it.isInterlude }
            val text = if (timed) buildString {
                for (line in document.lines) {
                    if (line.isInterlude) continue
                    val ms = line.time.coerceAtLeast(0)
                    val tag = String.format(Locale.ROOT, "[%02d:%02d.%03d]", ms / 60000, ms / 1000 % 60, ms % 1000)
                    appendLine(tag + line.text)
                    line.translation?.takeIf { it.isNotBlank() }?.let { appendLine(tag + it) }
                }
            } else document.plain?.takeIf { it.isNotBlank() } ?: return null
            val data = text.toByteArray()
            val format = if (timed) ExportFormat("lrc", "application/octet-stream") else ExportFormat("txt", "text/plain")
            return ExportContent(format, data.size.toLong()) { data.inputStream() }
        }
    }
}

// References are advisory only. Never open a saved URI for writing or remove previously exported files.
internal interface ExportFolder {
    fun existingName(reference: String, bytes: Long): String?
    fun create(name: String, content: ExportContent): String
}

internal class AudioExport(private val folder: ExportFolder, private val references: ExportReferences) {
    private fun safeStem(displayName: String, fallback: String): String {
        val stem = displayName.substringBeforeLast('.')
        return if (stem.isBlank() || stem.startsWith('.') || stem.any { it in "/\\:*?<>\"|" || it.isISOControl() }) {
            fallback
        } else stem
    }

    var added = false
        private set

    fun save(key: String, baseName: String, content: ExportContent): String {
        references[key]?.let { ref ->
            folder.existingName(ref, content.size)?.let { return safeStem(it, baseName) }
        }
        val reference = folder.create("$baseName.${content.format.extension}", content)
        references[key] = reference
        added = true
        // Follow provider disambiguation ("Song (1).mp3") for matching sidecar names.
        return folder.existingName(reference, content.size)?.let { safeStem(it, baseName) } ?: baseName
    }
}

/** One small receipt per output. A failed sidecar must not force the entire album to be copied again. */
internal class ExportReferences(private val directory: File, destination: String, assetId: String) {
    private val prefix = Hashing.sha256Hex("$destination\n$assetId")
    private fun file(key: String) = File(directory, "$prefix-$key")

    operator fun get(key: String): String? = file(key).takeIf { it.isFile }?.readText()

    operator fun set(key: String, value: String) {
        directory.mkdirs()
        val temp = File.createTempFile("ref", ".tmp", directory)
        try {
            temp.writeText(value)
            OfflineStore.moveAtomically(temp, file(key))
        } finally {
            temp.delete()
        }
    }
}
