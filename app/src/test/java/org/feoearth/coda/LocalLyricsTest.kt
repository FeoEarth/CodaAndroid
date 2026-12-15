package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LocalLyricsTest {
    @Test
    fun recognizesArtistTitleAndReadsGb18030Sidecar() {
        assertEquals("还记得" to "歌手", LocalLyrics.filenameIdentity("02. 歌手 - 还记得.flac"))
        val lyrics = "[00:01.50]繁體歌詞".toByteArray(java.nio.charset.Charset.forName("GB18030"))
        val row = LocalLyrics.decodeFile(lyrics, "还记得.lrc", 120_000).lines.single()
        assertEquals("繁體歌詞", row.text)
        assertEquals(1500L, row.time)
    }

    @Test
    fun readsId3UsltAndIsrcWithoutReplacingProperMetadata() {
        fun frame(name: String, text: ByteArray): ByteArray =
            name.toByteArray() + ByteBuffer.allocate(6).putInt(text.size).putShort(0).array() + text
        val first = frame("USLT", byteArrayOf(3) + "eng\u0000[00:01]Words".toByteArray())
        val code = frame("TSRC", byteArrayOf(3) + "JPA991234567".toByteArray())
        val size = first.size + code.size
        val bytes = "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, size.toByte()) + first + code
        val tags = EmbeddedLyricTags.readPrefix(bytes)
        assertEquals("[00:01]Words", tags.text)
        assertEquals("JPA991234567", tags.isrc)
        assertNull(EmbeddedLyricTags.readPrefix(bytes.copyOf(14)).text)
    }

    @Test
    fun readsSynchronizedId3MillisecondsWithoutMistakingMpegFrameNumbersForTime() {
        fun tagged(timestampType: Byte): ByteArray {
            val body = byteArrayOf(3) + "eng".toByteArray() + byteArrayOf(timestampType, 1, 0) +
                "Line one\u0000".toByteArray() + ByteBuffer.allocate(4).putInt(1500).array() +
                "Line two\u0000".toByteArray() + ByteBuffer.allocate(4).putInt(3200).array()
            val frame = "SYLT".toByteArray() + ByteBuffer.allocate(6).putInt(body.size).putShort(0).array() + body
            return "ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, frame.size.toByte()) + frame
        }
        val tags = EmbeddedLyricTags.readPrefix(tagged(2))
        assertEquals(listOf(1500L, 3200L), Lyrics.parse(requireNotNull(tags.text)).map(LyricLine::time))
        assertNull(EmbeddedLyricTags.readPrefix(tagged(1)).text)
    }

    @Test
    fun flacCommentCanBeUsedWithoutPretendingTextIsSynchronized() {
        val vendor = "test".toByteArray()
        val entry = "LYRICS=One line without a timestamp".toByteArray()
        val payload = ByteBuffer.allocate(12 + vendor.size + entry.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(vendor.size).put(vendor).putInt(1).putInt(entry.size).put(entry).array()
        val data = "fLaC".toByteArray() + byteArrayOf(0x84.toByte(), 0, 0, payload.size.toByte()) + payload
        val tags = EmbeddedLyricTags.readPrefix(data)
        val document = LocalLyrics.decodeFile(requireNotNull(tags.text).toByteArray(), "lyrics.txt", 100_000)
        assertTrue(document.lines.isEmpty())
        assertEquals("One line without a timestamp", document.plain)
    }
}
