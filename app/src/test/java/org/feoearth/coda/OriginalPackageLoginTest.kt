// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Execute published scripts in QuickJS. Page results and HTTP replies are local fixtures. */
class OriginalPackageLoginTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun publishedArchivesExposeOnlyImplementedLoginMethods() {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        assumeTrue(path != null)
        val catalog = File(path!!)
        val entries = JSONObject(catalog.readText()).getJSONArray("plugins").objects().associateBy { it.getString("id") }
        val packages = PluginPackages(tmp.root)
        val expected = mapOf(
            "spotify" to setOf(PluginLoginMethod.Web),
            "qq" to setOf(PluginLoginMethod.QR, PluginLoginMethod.SMS, PluginLoginMethod.Web),
            "netease" to setOf(PluginLoginMethod.QR, PluginLoginMethod.SMS, PluginLoginMethod.Web),
            "kugou" to setOf(PluginLoginMethod.QR, PluginLoginMethod.SMS),
            "qishui" to setOf(PluginLoginMethod.QR, PluginLoginMethod.SMS),
            "bodian" to setOf(PluginLoginMethod.QR),
        )
        for ((id, methods) in expected) {
            val entry = entries.getValue(id)
            val archive = File(catalog.parentFile, "plugins/$id.codaplugin")
            assertEquals(id, entry.getString("sha256"), Hashing.sha256Hex(archive.readBytes()))
            val staged = archive.inputStream().use { (packages.inspect(it, archive.name) as PluginImport.Bundle).staged }
            val directory = packages.promote(staged, null)
            val manifest = packages.verify(id, staged.digest, null)
            assertEquals(id, entry.getString("version"), manifest.version)
            CodaRuntimeTest().Fixture(directory).use { fixture ->
                val caps = fixture.activate().getJSONObject(id)
                for (capability in manifest.sources.single().requires) {
                    assertTrue("$id $capability", caps.has(capability))
                }
                val auth = caps.getJSONObject("auth@1")
                assertEquals(id, methods, pluginLoginMethods { auth.optBoolean(it) }.toSet())
                if (id == "qq") {
                    assertEquals(listOf("qq", "wechat"), auth.getJSONArray("qrChannels").objects().map { it.getString("id") })
                }
                assertEquals(id, id != "spotify", caps.optJSONObject("playback.audio@1")?.optBoolean("getAudioSource") == true)
                assertTrue(id, caps.getJSONObject("search@1").getBoolean("searchSongs"))
                assertTrue(id, caps.getJSONObject("catalog@1").getBoolean("getPlaylistDetail"))
                assertEquals(id, 0, fixture.requests.get())
            }
        }
    }

    private fun login(source: String, page: (PluginWebPolicy) -> JSONObject, reply: (Request) -> String): JSONObject {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        CodaRuntimeTest().Fixture(File(root!!, source)).use { fixture ->
            val manifest = fixture.manifest
            val grants = PluginGrants(manifest.permissions, manifest.hosts)
            val record = PluginRecord(manifest, "fixture", null, "local", null, true, true,
                mapOf(source to SourceMode.Enabled), grants)
            val access = PluginAccess(record, source, null, emptyMap(), PluginData(JSONObject()) {}) { true }
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(200).message("fixture")
                    .body(reply(request).toResponseBody()).build()
            }.build()
            val network = PluginNetwork(access, authenticating = true) { _, _, _ -> client }
            try {
                fixture.production = network
                fixture.route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
                fixture.page = { page(PluginWebPolicy(manifest.hosts, it.getJSONObject(0), grants = grants)) }
                // Older published versions only support PluginLoginMethod.QR.
                assumeTrue(fixture.activate().getJSONObject(source).getJSONObject("auth@1").optBoolean("webLogin"))
                return (fixture.invoke("webLogin", capability = "auth@1") as JSONObject).getJSONObject("credentials")
            } finally {
                access.close()
            }
        }
    }

    @Test fun qqHttpsRedirectExchangesAuthorizationCode() {
        val credentials = login("qq", { policy ->
            assertEquals("graph.qq.com", policy.initial.host)
            val state = requireNotNull(policy.initial.queryParameter("state"))
            val url = policy.url("https://y.qq.com/portal/wx_redirect.html?code=fixture&state=$state")
            assertNull(policy.login?.browserTarget) // a requested user agent needs an isolated WebView
            assertTrue(policy.callback.complete(url.toString()))
            JSONObject().put("url", url.toString()).put("cookies", JSONArray())
        }) { request ->
            assertEquals("https://u.y.qq.com/cgi-bin/musicu.fcg", request.url.toString())
            val body = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
            assertEquals("fixture", JSONObject(body).getJSONObject("req").getJSONObject("param").getString("code"))
            """{"code":0,"req":{"code":0,"data":{"str_musicid":"123456","musickey":"fixture-key"}}}"""
        }
        assertEquals("123456", credentials.getString("uin"))
        assertEquals("fixture-key", credentials.getString("musickey"))
    }

    @Test fun neteaseCookieCompletionConfirmsProfile() {
        val credentials = login("netease", { policy ->
            assertEquals(setOf("MUSIC_U"), policy.finishCookies)
            val cookies = JSONArray().put(JSONObject().put("domain", policy.initial.host)
                .put("name", "MUSIC_U").put("value", "fixture-login"))
            JSONObject().put("url", policy.initial.toString()).put("cookies", cookies)
        }) { request ->
            assertEquals("https://interface.music.163.com/eapi/nuser/account/get", request.url.toString())
            assertTrue(request.header("Cookie").orEmpty().contains("MUSIC_U=fixture-login"))
            """{"code":200,"profile":{"userId":42,"nickname":"Test"}}"""
        }
        assertEquals("42", credentials.getString("userid"))
        assertEquals("fixture-login", credentials.getString("MUSIC_U"))
    }
}
