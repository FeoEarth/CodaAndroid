// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset

class LocalMusicFormatTest {
    @Test fun replayGainAndDiscFieldsReadFromId3VorbisAndMp4() {
        fun size(n: Int) = ByteBuffer.allocate(4).putInt(n).array()
        fun frame(name: String, value: String): ByteArray {
            val body = byteArrayOf(3) + value.toByteArray()
            return name.toByteArray() + size(body.size) + byteArrayOf(0, 0) + body
        }
        val frames = frame("TXXX", "replaygain_track_gain\u0000-4.50 dB") + frame("TPE2", "Various") +
            frame("TPOS", "2/3") + frame("TRCK", "11/14") + frame("TDRC", "2024-05-01")
        val id3 = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, (frames.size / 128).toByte(), (frames.size % 128).toByte()) + frames
        val fields = EmbeddedLyricTags.readPrefix(id3).fields
        assertEquals("-4.50 dB", fields[LocalField.Gain])
        assertEquals("Various", fields[LocalField.AlbumArtist])
        assertEquals("2024", fields[LocalField.Year])
        assertEquals("2/3", fields[LocalField.Disc])
        assertEquals("11/14", fields[LocalField.Number])
        val comments = listOf("REPLAYGAIN_ALBUM_PEAK=0.99", "ALBUM ARTIST=群星", "ISRC=ABCD12345678")
        val data = ByteBuffer.allocate(500).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(comments.size)
        for (comment in comments) {
            val bytes = comment.toByteArray()
            data.putInt(bytes.size).put(bytes)
        }
        val flac = "fLaC".toByteArray() + byteArrayOf(4, 0, 0, data.position().toByte()) +
            data.array().copyOf(data.position())
        val extra = EmbeddedLyricTags.readPrefix(flac)
        assertEquals("群星", extra.fields[LocalField.AlbumArtist])
        assertEquals("0.99", extra.fields[LocalField.AlbumPeak])
        assertEquals("ABCD12345678", extra.isrc)
        fun atom(type: String, body: ByteArray) = size(body.size + 8) + type.toByteArray(Charsets.ISO_8859_1) + body
        val custom = atom("----", atom("name", size(0) + "replaygain_track_peak".toByteArray()) +
            atom("data", ByteArray(8) + "0.97".toByteArray()))
        val lyric = atom("©lyr", atom("data", ByteArray(8) + "line".toByteArray()))
        val file = File.createTempFile("coda-meta", ".mp4")
        try {
            file.writeBytes(atom("moov", atom("udta", atom("meta", size(0) + atom("ilst", custom + lyric)))))
            val result = file.inputStream().channel.use(EmbeddedLyricTags::readMp4)
            assertEquals("line", result.text)
            assertEquals("0.97", result.fields[LocalField.Peak])
        } finally { file.delete() }
    }

    @Test fun rejectInvalidNumbersAndUnsafeText() {
        assertFalse(LocalField.Title.valid(" "))
        assertFalse(LocalField.Album.valid("one\ntwo"))
        assertFalse(LocalField.Disc.valid("3/2"))
        assertTrue(LocalField.Number.valid("001/022"))
        assertFalse(LocalField.Gain.valid("Infinity"))
        assertFalse(LocalField.Peak.valid("NaN"))
        assertTrue(LocalField.Isrc.valid("US-AA1-22-12345"))
        assertFalse(LocalField.Isrc.valid("garbage"))
        assertFalse(LocalField.Comment.valid("a".repeat(513)))
    }

    @Test fun cueUsesSeventyFiveFramesAndRelativeSyllableClock() {
        val cue = "FILE \"全碟.flac\" WAVE\nTRACK 01 AUDIO\nINDEX 01 00:01:15\nTRACK 02 AUDIO\nINDEX 01 00:03:00"
        val decoded = LocalPlaylists.read(cue.toByteArray(Charset.forName("GB18030")).inputStream())
        val parts = LocalPlaylists.parseCue(decoded).getValue("全碟.flac")
        assertEquals(1200L, parts.first().start)
        assertEquals(3000L, parts.first().end)
        assertNull(parts.last().end)
        assertThrows(IllegalArgumentException::class.java) {
            LocalPlaylists.parseCue(cue.replace("00:03:00", "00:00:75"))
        }
        val info = LocalPlaybackInfo("f", "r", "v", 1200, 3000)
        val line = LyricLine(1300, "字", "word", syllables = listOf(LyricSyllable(1310, 2000, "字")))
        val doc = LyricDocument(listOf(line.copy(time = 0), line, line.copy(time = 3000)))
        val clipped = doc.clipLocalLyrics(info).lines.single()
        assertEquals(100L, clipped.time)
        assertEquals("word", clipped.translation)
        assertEquals(110L, clipped.syllables.single().time)
        assertEquals(1690L, clipped.syllables.single().duration)
        assertTrue(clipped.hasPlayableWordTiming)
    }

    @Test fun sampledRelocationSignatureIncludesTheMiddleAndEndWithoutReadingWholeLargeFile() {
        val file = File.createTempFile("coda-sample", ".flac")
        try {
            fun fingerprint() = file.inputStream().channel.use { LocalMetadata.sample(it, file.length()) }
            file.writeBytes(ByteArray(80_000))
            val first = fingerprint()
            assertNotNull(first)
            file.writeBytes(ByteArray(80_000).apply { this[40_000] = 1 })
            assertNotEquals(first, fingerprint())
            file.writeBytes(ByteArray(80_000).apply { this[lastIndex] = 1 })
            assertNotEquals(first, fingerprint())
        } finally { file.delete() }
    }
}
