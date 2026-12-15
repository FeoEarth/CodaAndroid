package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class QQMusicQrcTest {
    @Test
    fun decryptsWordTimingDespiteCryptFlagAndAlignsTranslationsOnTheLrcTimeline() {
        // Coda's encrypted synthetic fixture. It contains no catalog music.
        val encrypted = "0C8D67DD3E549974B64ED2680459F13881AA15D10DB4CC8324B86311D0D741BD6AF5D8724F2B7571B2B2BF976BE395E454A23CCB367E464B21D3E3D96109C4A83E6466F98A1F73E1B6B981815534BDDC730599B49A3FACF542101A9E03D39F52BC5BC91DE2D9553D76B29D2964581A063A6C4249DCE21EBC0C13186BFEF3E82B5B64C3F85E586BD054CD1A15F71393630958584CB8CA0617A11B8B6B99215619"
        val result = QQMusicQrc.parse(JSONObject().put("crypt", 0).put("lyric", encrypted)
            .put("trans", Base64.getEncoder().encodeToString("[00:11.20]你好世界\n[00:13.20]再次见面".toByteArray())),
            encoded = true, originalLrc = "[00:11.20]Hello world\n[00:13.20]Again")
        val parsed = Lyrics.parse(result.original, result.translation, result.timed)
        assertEquals(listOf("Hello world", "Again"), parsed.map(LyricLine::text))
        assertEquals(listOf(10000L, 10500L), parsed.first().syllables.map(LyricSyllable::time))
        assertEquals(listOf(500L, 1500L), parsed.first().syllables.map(LyricSyllable::duration))
        assertEquals(listOf("你好世界", "再次见面"), parsed.map(LyricLine::translation))
    }

    @Test
    fun keepsLegacyLyricsAndSkipsTranslationPlaceholders() {
        val result = QQMusicQrc.parse(JSONObject().put("lyric", "[00:00.00]You &amp; I\n[00:01.54]Hello")
            .put("trans", "[00:00.00]//\n[00:01.54]你好"), encoded = false)
        assertTrue(result.timed.isEmpty())
        val parsed = Lyrics.parse(result.original, result.translation)
        assertEquals(listOf("You & I", "Hello"), parsed.map(LyricLine::text))
        assertEquals(listOf(null, "你好"), parsed.map(LyricLine::translation))
    }
}
