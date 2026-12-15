package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CatalogMetadataSafetyTest {
    @Test
    fun genericJsonStringAccessorKeepsScalarCompatibilityButRejectsContainers() {
        val json = JSONObject("""{
            "numericId": 713, "count": 28, "enabled": false,
            "object": {"nickname":"must not serialize"}, "array": ["must not serialize"],
            "nullValue": null, "empty": "  ", "fallback": "usable"
        }""")

        assertEquals("713", json.string("numericId"))
        assertEquals("28", json.string("count"))
        assertEquals("false", json.string("enabled"))
        assertEquals("usable", json.string("object", "array", "nullValue", "missing", "empty", "fallback"))
        assertNull(json.string("object", "array", "nullValue", "missing", "empty"))
        assertEquals("usable", json.displayText("object", "array", "fallback"))
        assertNull(json.displayText("object", "array", "numericId", "enabled"))
        assertNull(" {\"creator\":{\"nickname\":\"leak\"}} ".safeDisplayText())
        assertNull("[\"serialized\",\"array\"]".safeDisplayText())
        assertNull("unsafe\u0000text".safeDisplayText())
        assertEquals("valid title", " valid title ".safeDisplayText())
        assertEquals("第一行\n第二行", "第一行\n第二行".safeDisplayText())
    }

    @Test
    fun searchSuggestionsCommentsAndAccountNamesNeverPromoteContainersToDisplayText() {
        val selected = SearchKeywords.select(listOf(
            SearchKeyword(" {\"creator\":{\"id\":123}} "), SearchKeyword("安全文字"), SearchKeyword("bad\u0000text"),
        ), "")
        assertEquals(listOf("安全文字"), selected.map(SearchKeyword::text))

        val author = commentAuthor("9911", "{\"nickname\":\"不显示\"}")
        assertEquals("9911", author?.userId)
        assertEquals("", author?.nickname)
        assertNull(commentRow("comment-1", author, "{\"token\":\"secret\"}", 0, fallbackName = "评论用户"))
        val replies = JSONObject("""{"replies":[
            {"nickname":{"raw":"bad"},"content":{"raw":"secret"}},
            {"nickname":"安全作者","content":"安全回复"}
        ]}""").commentReplies("replies") { row ->
            commentAuthor(row.string("id"), row.displayText("nickname"))
        }
        assertEquals(2, replies.size)
        assertNull(replies[0].content)
        assertNull(replies[0].user)
        assertEquals("安全回复", replies[1].content)
        assertEquals("安全作者", replies[1].user?.nickname)

        assertNull(JSONObject("""{"nickname":{"private":"secret"}}""").displayText("nickname"))
    }

    @Test
    fun featuredAccessibilityTextAndCatalogIdentityDoNotExposeRejectedMetadata() {
        val jsonLeak = "{\"creator\":{\"id\":12345}}"
        val description = featuredCardDescription(MusicProvider.QQ, "  安全標題  ", " $jsonLeak ")
        assertEquals("QQ 音乐，安全標題", description)
        assertFalse(description.contains("12345"))
        assertFalse(description.contains("creator"))

        val first = CatalogEntry(7001, "身份稳定", "建立者甲", null, CatalogKind.Playlists, MusicProvider.QQ)
        val refreshed = first.copy(subtitle = "建立者乙")
        assertEquals(first.searchKey(), refreshed.searchKey())
        assertEquals(first.id, refreshed.id)
    }

    @Test
    fun lyricParsersNeverSerializeContainerFieldsIntoVisibleLines() {

        val qqError = runCatching {
            QQMusicQrc.parse(JSONObject("""{"lyric":{"raw":"secret"}}"""), encoded = false)
        }.exceptionOrNull()
        assertTrue(qqError is java.io.IOException)

        val unsafeLine = JSONArray().put(JSONObject().put("private", "must not display"))
        val annotation = JSONObject().put("content", JSONArray()
            .put(JSONObject().put("type", 1).put("lyricContent", JSONArray().put(unsafeLine)))
            .put(JSONObject().put("type", 0).put("lyricContent", JSONArray().put(unsafeLine))))
        val encoded = java.util.Base64.getEncoder().encodeToString(annotation.toString().toByteArray(Charsets.UTF_8))
        val kugou = KugouLyrics.parse("[language:$encoded]\n[0,1000]<0,1000,0>安全歌詞")
        assertEquals("", kugou.translation)
        assertEquals("", kugou.romanization)
    }
}
