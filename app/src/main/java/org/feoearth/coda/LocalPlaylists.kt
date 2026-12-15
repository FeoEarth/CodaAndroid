// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.io.InputStream
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.charset.Charset

internal data class CuePart(
    val number: Int, val start: Long, val end: Long?, val fields: Map<LocalField, String>,
) {
    fun json() = LocalTags.fieldsJson(fields).put("start", start).put("end", end)
}

internal data class LocalImportResult(val imported: Int, val skipped: Int) {
    fun message() = "已导入 $imported 首" + if (skipped > 0) "，$skipped 项未匹配或无法读取" else ""
}

internal object LocalPlaylists {
    fun read(stream: InputStream): String {
        val bytes = readLyricBytes(stream)
        val bom = bytes.take(2)
        return when {
            bom == listOf((-1).toByte(), (-2).toByte()) || bom == listOf((-2).toByte(), (-1).toByte()) ->
                bytes.toString(Charsets.UTF_16)
            else -> runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
                .getOrElse { bytes.toString(Charset.forName("GB18030")) }
        }.trimStart('\uFEFF')
    }

    private val file = Regex("""(?i)FILE\s+(?:"([^"]+)"|(.+))\s+\S+""")
    private val track = Regex("""(?i)TRACK\s+(\d{1,3})\s+(\w+)""")
    private val index = Regex("""(?i)INDEX\s+01\s+(\d{1,4}):(\d{2}):(\d{2})""")

    fun parseCue(text: String): Map<String, List<CuePart>> {
        val files = linkedMapOf<String, MutableList<CuePart>>()
        val album = mutableMapOf<LocalField, String>()
        var current: MutableList<CuePart>? = null
        var number: Int? = null
        var fields = mutableMapOf<LocalField, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim().replace('\t', ' ')
            require(line.length <= 4096)
            val key = line.substringBefore(' ').uppercase()
            val value = line.substringAfter(' ', "").trim().removeSurrounding("\"").take(512)
            when (key) {
                "FILE" -> {
                    val m = file.matchEntire(line) ?: error("CUE 文件名无效")
                    val name = m.groupValues[1].ifBlank { m.groupValues[2] }
                    require(files.size < 512)
                    current = files.getOrPut(name) { mutableListOf() }
                    number = null
                }
                "TRACK" -> {
                    val m = track.matchEntire(line) ?: error("CUE 轨道无效")
                    number = m.groupValues[1].toInt().takeIf { it > 0 && m.groupValues[2].equals("AUDIO", true) }
                    fields = album.toMutableMap()
                    fields[LocalField.Isrc] = "" // an image's ISRC cannot identify every segment
                    number?.let { fields[LocalField.Number] = it.toString() }
                }
                "TITLE" -> if (number != null) fields[LocalField.Title] = value else album[LocalField.Album] = value
                "PERFORMER" -> if (number != null) fields[LocalField.Artist] = value else {
                    album[LocalField.AlbumArtist] = value
                    album[LocalField.Artist] = value
                }
                "ISRC" -> fields[LocalField.Isrc] = value
                "REM" -> {
                    val item = when (value.substringBefore(' ').uppercase()) {
                        "GENRE" -> LocalField.Genre
                        "DATE" -> LocalField.Year
                        "DISCNUMBER" -> LocalField.Disc
                        else -> continue
                    }
                    (if (number == null) album else fields)[item] = value.substringAfter(' ').removeSurrounding("\"")
                }
                "INDEX" -> {
                    val parts = current ?: continue
                    val part = number ?: continue
                    val m = index.matchEntire(line) ?: continue
                    val (min, sec, frames) = m.destructured
                    require(sec.toInt() < 60 && frames.toInt() < 75)
                    val start = min.toLong() * 60_000 + sec.toLong() * 1000 + frames.toLong() * 1000 / 75
                    val previous = parts.lastOrNull()
                    if (previous != null) {
                        require(previous.start < start && previous.number < part)
                        parts[parts.lastIndex] = previous.copy(end = start)
                    }
                    parts += CuePart(part, start, null, fields.toMap())
                }
            }
        }
        return files.filterValues { it.isNotEmpty() }.also { require(it.isNotEmpty()) }
    }

    fun importCue(db: LocalMusicIndex, text: String, folder: String? = null): LocalImportResult {
        var skipped = 0
        var imported = 0
        val entries = parseCue(text)
        db.writableDatabase.atomic {
            val seen = mutableSetOf<String>()
            for ((path, parts) in entries) {
                val fid = db.matchExisting(path, folder)?.track?.localInfo?.fileId
                if (fid == null || !seen.add(fid)) { skipped += parts.size; continue }
                db.applyCue(fid, parts)
                imported += parts.size
            }
        }
        return LocalImportResult(imported, skipped)
    }

    fun importM3u(db: LocalMusicIndex, text: String, title: String): LocalImportResult {
        val ids = mutableListOf<String>()
        var skipped = 0
        var fileId: String? = null
        var part = 0
        for (line in text.lineSequence().map(String::trim)) {
            if (line.isBlank()) continue
            if (line.startsWith("#CODA:")) {
                fileId = line.substringAfter(':').substringBefore(':').take(64)
                part = line.substringAfterLast(':').toIntOrNull()?.takeIf { it in 0..999 } ?: 0
                continue
            }
            if (line.startsWith('#')) continue
            require(ids.size + skipped < 50_000)
            val id = fileId?.let {
                db.readableDatabase.value("SELECT id FROM songs WHERE fid=? AND part=? AND hidden=0 AND retired=0",
                    it, part.toString())
            } ?: line.takeIf { it.length <= 4096 }?.let { db.matchExisting(it, part = part)?.track?.id }
            if (id == null) skipped++ else ids += id
            fileId = null
            part = 0
        }
        if (ids.isNotEmpty()) db.createPlaylist(title.take(120).ifBlank { "导入的歌单" }, ids)
        return LocalImportResult(ids.size, skipped)
    }

    /** Extended M3U, UTF-8. Keep document grants and absolute storage paths private. */
    fun export(db: LocalMusicIndex, pid: String, writer: Writer) {
        fun String.line() = replace('\r', ' ').replace('\n', ' ').replace('\u0000', ' ')
        writer.write("#EXTM3U\n")
        db.readableDatabase.rawQuery("""SELECT s.payload,f.name,s.part,s.fid,f.folder FROM members m
            JOIN songs s ON s.id=m.song JOIN files f USING(fid)
            WHERE m.pid=? AND s.hidden=0 AND s.retired=0 ORDER BY m.pos""", arrayOf(pid)).use { rows ->
            while (rows.moveToNext()) {
                val song = Track.fromJson(JSONObject(rows.getString(0)))
                val label = listOf(song.artist, song.title).filter(String::isNotBlank).joinToString(" - ").line()
                writer.write("#EXTINF:${song.duration / 1000},$label\n")
                writer.write("#CODA:${rows.getString(3)}:${rows.getInt(2)}\n")
                val name = rows.getString(1).line().substringAfterLast('/').substringAfterLast('\\')
                val folder = rows.getString(4).line().takeUnless { it == "手动导入" || it.startsWith('/') ||
                    it.contains(':') || it.contains("..") }.orEmpty()
                writer.write("./" + (if (folder.isBlank()) "" else "$folder/") + name + "\n")
            }
        }
    }
}
