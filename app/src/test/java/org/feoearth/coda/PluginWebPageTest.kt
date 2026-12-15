// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PluginWebPageTest {
    private val hosts = setOf("auth.example.org", "*.verify.example.org")
    private val options = JSONObject().put("url", "https://auth.example.org/start?q=private")
        .put("userAgent", "Provider/1")
        .put("fetchHosts", JSONArray().put("One.Verify.Example.org"))

    @Test fun codaFetchNeedsAnExactDeclaredHostEvenForPageOrigin() {
        val page = PluginPagePolicy(hosts, emptyList(), options)
        assertEquals("Provider/1", page.userAgent)
        val data = JSONObject().put("url", "https://auth.example.org/path")
        assertThrows(PluginFailure::class.java) { page.request(data, "browser") }
        assertEquals("GET", page.request(data, "browser", bridge = false).method)
        for (url in listOf("https://two.verify.example.org/", "https://one.verify.example.org:8443/",
                "https://u:p@one.verify.example.org/", "https://one.verify.example.org.evil.com/")) {
            assertThrows(PluginFailure::class.java) { page.request(data.put("url", url), "browser") }
        }
        data.put("url", "https://one.verify.example.org/path")
            .put("headers", JSONObject().put("Sec-Fetch-Mode", "bad").put("User-Agent", "bad")
                .put("Referer", "bad").put("Cookie", "bad").put("X-Test", "ok"))
        assertEquals("GET", page.request(data, "browser").method)
        val post = page.request(data.put("method", "post").put("userAgent", "Agent/2").put("body", "a=1"), "browser")
        assertEquals("POST", post.method)
        assertEquals(3L, post.body!!.contentLength())
        assertEquals("Agent/2", post.header("User-Agent"))
        assertEquals("https://auth.example.org/", post.header("Referer"))
        assertEquals("ok", post.header("X-Test"))
        assertNull(post.header("Cookie"))
        assertNull(post.header("Sec-Fetch-Mode"))
        assertThrows(IllegalArgumentException::class.java) { page.request(data.put("method", "HEAD"), "browser") }
        assertThrows(PluginFailure::class.java) {
            PluginPagePolicy(hosts, emptyList(), options.put("userAgent", "bad\r\nCookie: test"))
        }
    }

    @Test fun redirectsExposeLocationAndStatusButNoSetCookie() {
        val url = "https://one.verify.example.org/path"
        val response = Response.Builder().request(Request.Builder().url(url).build())
            .protocol(Protocol.HTTP_1_1).code(302).message("Found")
            .addHeader("Location", "https://other.example.org/")
            .addHeader("X-Trace", "one").addHeader("X-Trace", "two")
            .addHeader("SeT-CooKie", "token=secret").addHeader("Set-Cookie2", "token=secret")
            .body("响应".toResponseBody()).build()
        val result = response.use { it.pageResult() }
        assertEquals(302, result.getInt("status"))
        assertEquals(url, result.getString("url"))
        assertEquals("响应", result.getString("body"))
        assertEquals("https://other.example.org/", result.getJSONObject("headers").getString("location"))
        assertEquals("one, two", result.getJSONObject("headers").getString("x-trace"))
        assertFalse(result.toString().contains("secret"))
    }

    @Test fun pendingPageOperationsDistinguishRendererLossFromClosure() {
        val first = PluginPageDocument()
        val pending = first.begin("id")
        val lost = PluginFailure("page-lost", "lost")
        assertTrue(first.stop(lost))
        assertFalse(first.stop(pageClosed()))
        assertSame(lost, assertThrows(PluginFailure::class.java) { pending.awaitPage(1) })
        assertSame(lost, assertThrows(PluginFailure::class.java) { first.ready.awaitPage(1) })
        assertSame(lost, assertThrows(PluginFailure::class.java) { first.begin("next") })

        val reloaded = PluginPageDocument()
        val second = reloaded.begin("id")
        first.resolve("id", "late")
        assertFalse(second.isDone)
        reloaded.resolve("id", 42)
        assertEquals(42, second.awaitPage(1))
        val error = reloaded.begin("script")
        reloaded.reject("script")
        assertEquals("page-script", assertThrows(PluginFailure::class.java) { error.awaitPage(1) }.code)
        val last = reloaded.begin("last")
        reloaded.stop(pageClosed())
        assertEquals("cancelled", assertThrows(PluginFailure::class.java) { last.awaitPage(1) }.code)
    }

    @Test fun webPageMethodsReturnPromisesAndPropagateCloseFailure() {
        val dir = Files.createTempDirectory("coda-web-page").toFile()
        try {
            dir.resolve("plugin.json").writeText("""{"coda":1,"id":"demo","name":"demo","main":"index.js","version":"1.0",
                "sources":[{"id":"demo","name":"Demo","requires":["search@1"]}]}""")
            dir.resolve("index.js").writeText("""
                module.exports.activate = coda => {
                  coda.sources.register({id:'demo',capabilities:{'search@1':{
                    async run() {
                      const page = await coda.ui.openPage({url:'https://auth.example.org/', userAgent:'Provider'});
                      try { await page.evaluate('return 1'); } catch(e) {
                        if (e.code !== 'page-lost') throw e;
                        await page.load();
                      }
                      await page.runScript('provider.js');
                      const value = await page.evaluate('return x', {x:42});
                      await page.show({title:'验证'});
                      await page.hide();
                      const cookies = await page.cookies();
                      return page.close().then(() => 'unexpected', e => [value, cookies[0].name, e.code]);
                    }
                  }}});
                };
            """.trimIndent())
            CodaRuntimeTest().Fixture(dir).use { fixture ->
                val actions = mutableListOf<String>()
                fixture.page = { args ->
                    val action = args.getString(0)
                    actions.add(action)
                    if (action != "open") check(args.getString(1) == "private")
                    when (action) {
                        "open" -> { check(args.getJSONObject(2).getString("userAgent") == "Provider"); "private" }
                        "evaluate" -> if (args.getString(2) == "return 1") throw PluginFailure("page-lost", "lost")
                            else args.getJSONObject(3).getInt("x")
                        "script" -> { check(args.getString(2) == "provider.js"); null }
                        "show" -> { check(args.getString(2) == "验证"); null }
                        "cookies" -> JSONArray().put(JSONObject().put("name", "token"))
                        "close" -> throw PluginFailure("unavailable", "cleanup failed")
                        else -> null
                    }
                }
                fixture.activate()
                assertEquals("""[42,"token","unavailable"]""", fixture.invoke("run").toString())
                assertEquals(listOf("open", "evaluate", "load", "script", "evaluate", "show", "hide", "cookies", "close"), actions)
            }
        } finally { dir.deleteRecursively() }
    }
}
