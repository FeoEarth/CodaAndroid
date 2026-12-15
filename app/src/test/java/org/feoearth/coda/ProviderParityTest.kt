package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ProviderParityTest {
    @Test
    fun paginationPreservesFirstResultAndStopsAtARepeatedPage() {
        val first = Track("qq:first", "一", "歌手", mediaMid = "file", providerSongID = "21")
        val second = Track("qq:second", "二", "歌手", providerSongID = "22")
        val initial = CatalogResults(tracks = listOf(first), nextOffset = 2)
        val combined = initial.append(CatalogResults(tracks = listOf(first.copy(mediaMid = null), second), nextOffset = 3))
        assertEquals(listOf(first, second), combined.tracks)
        assertEquals(3, combined.nextOffset)
        assertNull(combined.append(CatalogResults(tracks = listOf(second), nextOffset = 4)).nextOffset)
    }

    @Test
    fun detectsRealFlacSpecificationsAndKeepsEstimatedBitrates() {
        fun streamInfo(rate: Int, depth: Int) = ByteArray(42).apply {
            "fLaC".toByteArray().copyInto(this)
            this[4] = 0x80.toByte()
            this[7] = 34
            this[18] = (rate ushr 12).toByte()
            this[19] = (rate ushr 4).toByte()
            this[20] = ((rate shl 4) or ((depth - 1) ushr 4)).toByte()
            this[21] = ((depth - 1) shl 4).toByte()
        }
        assertEquals(AudioQuality.Lossless, AudioHeader.tier(streamInfo(44_100, 16), "audio/flac"))
        assertEquals(AudioQuality.HiRes, AudioHeader.tier(streamInfo(48_000, 24), "audio/flac"))
        assertEquals(AudioQuality.HiRes, AudioHeader.tier(streamInfo(96_000, 16), null))
        assertNull(AudioHeader.tier("<html>not audio</html>".toByteArray(), "text/html"))
    }

}
