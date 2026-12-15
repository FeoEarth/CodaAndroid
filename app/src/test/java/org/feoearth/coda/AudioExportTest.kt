// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AudioExportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fileNamesAreSafeAndBoundedEvenWithUntrustedTitles() {
        val track = Track("source/unsafe-id", "../song\u0000:*?<>", "歌手", "专辑")
        assertEquals("歌手 - 专辑", ExportOptions(title = false, album = true).baseName(track))
        assertTrue(ExportOptions(title = false, artist = false).baseName(track).matches(Regex("Coda-[a-f0-9]{12}")))
        val name = ExportOptions(album = true).baseName(track.copy(album = "🎶曲".repeat(500)))
        assertFalse(name.startsWith("."))
        assertFalse(name.any { it in "/\\:*?<>\u0000" })
        assertTrue(name.toByteArray().size < 200)
        assertEquals(name, String(name.toByteArray()))
        assertTrue(name.contains("歌手"))
    }

    @Test fun formatsFollowBytesAndRejectUnknownTypes() {
        assertEquals("flac", ExportFormat.audio("fLaC".toByteArray())?.extension)
        assertEquals("ogg", ExportFormat.audio("OggS".toByteArray())?.extension)
        assertEquals("m4a", ExportFormat.audio("....ftypM4A ".toByteArray())?.extension)
        assertEquals("wav", ExportFormat.audio("RIFF....WAVE".toByteArray())?.extension)
        assertEquals("mp3", ExportFormat.audio(byteArrayOf(-1, -5, 0, 0, 0, 0, 0))?.extension)
        assertEquals("aac", ExportFormat.audio(byteArrayOf(-1, -15, 0, 0, 0, 0, 0))?.extension)
        assertNull(ExportFormat.audio("error.mp3".toByteArray()))
        assertNull(ExportFormat.audio("RIFF....WEBP".toByteArray()))
        assertEquals("webp", ExportFormat.artwork("RIFF....WEBP".toByteArray())?.extension)
        assertNull(ExportFormat.artwork("RIFF....WAVE".toByteArray()))
    }

    @Test fun id3IsNotProofOfAnMp3File() {
        val file = temp.newFile()
        val tag = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, 2, 0, 0)
        file.writeBytes(tag)
        assertNull(ExportContent.fromFile(file, audio = true))
        file.appendBytes(byteArrayOf(-1, -15, 0, 0, 0, 0, 0))
        assertEquals("aac", ExportContent.fromFile(file, audio = true)?.format?.extension)
    }

    @Test fun lyricSidecarsUseUtf8AndKeepTranslationTiming() {
        val timed = requireNotNull(ExportContent.lyrics(LyricDocument(listOf(
            LyricLine(0, "…"), LyricLine(66789, "Song", translation = "歌曲"),
        ))))
        assertEquals("lrc", timed.format.extension)
        assertEquals("[01:06.789]Song\n[01:06.789]歌曲\n", timed.open().reader().readText())
        assertEquals("txt", ExportContent.lyrics(LyricDocument(plain = "词"))?.format?.extension)
        assertNull(ExportContent.lyrics(LyricDocument(instrumental = true)))
    }

    private class Folder : ExportFolder {
        val files = mutableMapOf("Song.flac" to "unrelated")
        var full = false
        override fun existingName(reference: String, bytes: Long) =
            reference.takeIf { files[it]?.toByteArray()?.size?.toLong() == bytes }

        override fun create(name: String, content: ExportContent): String {
            if (full) throw IOException("ENOSPC")
            val actual = if (name in files) name.replace(".", " (1).") else name
            check(actual !in files)
            files[actual] = content.open().reader().readText()
            return actual
        }
    }

    @Test fun copyingResumesPerFileAndNeverOverwritesAfterDeletionOrChangingFolders() {
        val folder = Folder()
        fun export(target: String = "first", into: Folder = folder) =
            AudioExport(into, ExportReferences(temp.root, target, "asset"))
        val song = ExportContent(ExportFormat("flac", "audio/flac"), 4) { "fLaC".byteInputStream() }
        val lyrics = requireNotNull(ExportContent.lyrics(LyricDocument(plain = "歌词")))
        val first = export()
        val name = first.save("audio", "Song", song)
        assertEquals("Song (1)", name)
        folder.full = true
        assertThrows(IOException::class.java) { first.save("lyrics", name, lyrics) }
        folder.full = false
        val retry = export()
        assertEquals(name, retry.save("audio", "Song", song))
        assertFalse(retry.added)
        retry.save("lyrics", name, lyrics)
        assertTrue(retry.added)
        assertEquals("歌词", folder.files["Song (1).txt"])
        val other = Folder()
        export("second", other).save("audio", "Song", song)
        assertEquals("fLaC", other.files["Song (1).flac"])
        assertEquals("fLaC", folder.files.remove("Song (1).flac"))
        export().save("audio", "Song", song)
        assertEquals("fLaC", folder.files["Song (1).flac"])
        assertEquals("unrelated", folder.files["Song.flac"])
    }
}
