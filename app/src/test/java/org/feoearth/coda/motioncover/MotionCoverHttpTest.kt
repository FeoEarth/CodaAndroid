// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class MotionCoverHttpTest {
    @get:Rule val root = TemporaryFolder()
    private val requests = mutableListOf<HttpUrl>()
    private val song = Track("s", "Anti-Hero", "Taylor Swift", "Midnights", duration = 200690)
    private val empty = """<script id="serialized-server-data">[{"data":{"sections":[]}}]</script>"""
    private fun service(route: (HttpUrl) -> Pair<String?, ByteArray>): MotionCoverHttp {
        val client = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val request = chain.request()
            assertNull(request.header("Cookie"))
            assertNull(request.header("Authorization"))
            requests += request.url
            val (redirect, payload) = route(request.url)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("")
                .code(if (redirect == null) 200 else 302).body(payload.toResponseBody())
                .apply { redirect?.let { header("Location", it) } }.build()
        }.build()
        return MotionCoverHttp(client, { master, base ->
            MotionCoverPlaylist.select(master, base, true) {
                if (it.width == 664 && !it.hevc) MotionCoverPlaylist.Decoder.HARDWARE else MotionCoverPlaylist.Decoder.NONE
            }
        }, { it.readBytes().take(8).takeLast(4) == "ftyp".toByteArray().toList() })
    }

    @Test fun restoresTheOriginalSearchOnceAndLearnsTheStorefront() = runBlocking<Unit> {
        val source = service { url ->
            if (url.pathSegments.first() == "cn") "/us/new" to byteArrayOf()
            else null to empty.toByteArray()
        }
        assertEquals(MotionMatch.Unmatched, source.find(song))
        assertEquals(listOf("/cn/search", "/us/new", "/us/search", "/us/search"), requests.map { it.encodedPath })
        assertEquals(requests[0].query, requests[2].query)
        assertEquals("Anti-Hero Taylor Swift", requests.last().queryParameter("term"))
        assertNull(MotionCoverHttp.storefront("https://music.apple.com/search".toHttpUrl()))
    }

    @Test fun cannotRedirectSearchOrVideoToAnArbitraryAddress() {
        for (bad in listOf("https://music.apple.com.evil.test", "https://127.0.0.1/private",
            "http://music.apple.com/", "https://music.apple.com:9443/", "https://guest@music.apple.com/")) {
            requests.clear()
            val source = service { bad to byteArrayOf() }
            assertThrows(IOException::class.java) { runBlocking { source.find(song) } }
            assertEquals(1, requests.size)
        }
        assertFalse(MotionCoverHttp.allowed("https://itunes.apple.com.example.org/video".toHttpUrl(), false))
    }

    @Test fun storefrontThroughBothPlaylistsToTheExactLocalFile() = runBlocking<Unit> {
        val directory = System.getenv("CODA_APPLE_FIXTURES")
        assumeNotNull(directory)
        val source = service {
            null to File(directory, when {
                it.encodedPath.endsWith("/search") -> "search.html"
                it.host == "music.apple.com" -> "album.html"
                it.encodedPath.endsWith("_default.m3u8") -> "master.m3u8"
                it.encodedPath.endsWith(".m3u8") -> "variant.m3u8"
                else -> "video.mp4"
            }).readBytes()
        }
        val store = MotionCoverStore(MotionCoverCache(root.root), source)
        val file = requireNotNull(store.video(song, 0))
        assertEquals(File(directory, "video.mp4").length(), file.length())
        assertEquals(file, store.video(song, 0))
        assertEquals(5, requests.size)
    }
}
