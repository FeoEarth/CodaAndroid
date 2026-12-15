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
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** Original 1.1.0 and 1.1.1 archives and JNI worker. All page and HTTP responses are local fixtures. */
class QishuiPackageTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun archive(run: (CodaRuntimeTest.Fixture, PluginManifest, String) -> Unit) {
        val path = System.getenv("CODA_QISHUI_PACKAGE")
        assumeNotNull(path)
        val file = File(path!!)
        val hash = MessageDigest.getInstance("SHA-256").digest(file.readBytes())
        val version = when (Hex.lower(hash)) {
            "f8507d7a37c5aa7e1465cde1140beda655f549b8ed0b7b4045d3f4542ef7c1d3" -> "1.1.0"
            "bf823f6fc06f43e58b5e6408528c1e400ecabd1535e1be303a559735804e7364" -> "1.1.1"
            else -> error("Unrecognized Qishui fixture")
        }
        val store = PluginPackages(tmp.root)
        val staged = (store.inspect(file.inputStream(), file.name) as PluginImport.Bundle).staged
        val dir = store.promote(staged, null)
        val manifest = store.verify("qishui", staged.digest, null)
        assertEquals(version, manifest.version)
        CodaRuntimeTest().Fixture(dir).use { run(it, manifest, staged.digest) }
    }

    private val endpoint = "https://gate.example.org/sign"
    private val track = """{"id":"17","name":"Song","duration":120000}"""
    private val resource = """{"entity":{"track":$track}}"""
    private val likedList = """{"id":"21","type":1,"title":"Liked"}"""
    private val collection = """{"id":"22","title":"Collection"}"""
    private val audioUrl = "https://vod-luna.douyin.com/song.mp3"
    @Volatile private var liked = false
    @Volatile private var signerDown = false

    private fun reply(request: Request): String {
        val path = request.url.encodedPath
        if (request.url.toString() == endpoint) {
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            if (signerDown) return """{"ok":false}"""
            return """{"headers":{"X-Helios":"first","X-Medusa":"second"}}"""
        }
        assertNull(request.header("Authorization"))
        val signed = request.header("x-helios") == "first" && request.header("x-medusa") == "second"
        return when (path) {
            "/luna/pc/search/track" -> {
                assertTrue(signed)
                assertEquals("音乐 🎧", request.url.queryParameter("q"))
                """{"result_groups":[{"data":[$resource]}]}"""
            }
            "/luna/discover/mix" -> """{"inner_block":[{"resources":[{"entity":{"playlist":$collection}}]}]}"""
            "/luna/pc/feed/mode" -> {
                assertTrue(signed)
                """{"feed_mode_block":[{"feed_mode":[{"text":"Night","entity":{
                    "feed_scene_mode":{"sub_queue_type":"night","scene_mode_id":"42"}}}]}]}"""
            }
            "/luna/pc/feed/song-tab" -> {
                assertTrue(signed)
                """{"items":[$resource]}"""
            }
            "/luna/pc/track_v2" -> if (request.method == "GET") {
                """{"track":$track,"lyric":{"content":"[00:01.00]Song","translations":{"cn":"[00:01.00]歌"}}}"""
            } else {
                assertTrue(signed)
                """{"track":$track,"track_player":{"video_model":[
                    {"main_url":"$audioUrl","duration":120,"bitrate":320,"format":"mp3","size":4800000}]}}"""
            }
            "/luna/pc/me/collection/media", "/luna/pc/me/collection/media/delete" -> {
                assertTrue(signed)
                val payload = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
                assertEquals("17", JSONObject(payload).getJSONArray("media").getJSONObject(0).getString("id"))
                liked = !path.endsWith("/delete")
                """{"status_code":0}"""
            }
            "/luna/pc/me/playlist" -> """{"playlists":[$likedList]}"""
            "/luna/me/collection/mixed" -> """{"mixed_collections":[{"playlist":$collection}]}"""
            "/luna/pc/playlist/detail" -> {
                assertEquals("21", request.url.queryParameter("playlist_id"))
                """{"playlist":$likedList,"media_resources":[${if (liked) resource else ""}]}"""
            }
            else -> error("Unexpected fixture route")
        }
    }

    @Test fun scriptWrappingDoesNotHideTheServiceChallengeOrAccountBoundary() = archive { script, manifest, digest ->
        val spec = manifest.services.single()
        val credentials = mapOf("userid" to "123", "sessionid" to "fixture", "cookie" to "sessionid=fixture")
        val login = PluginLogin(spec.source, "123", "Test", null, PluginSecret(JSONObject(credentials).toString()))
        val config = ServiceBinding(spec, digest, endpoint, null, anonymous = true)
        val record = PluginRecord(manifest, digest, null, "local", null, true, true,
            mapOf(spec.source to SourceMode.Enabled), PluginHub.defaults(manifest), mapOf(spec.id to config),
            selected = mapOf(spec.source to "123"), logins = listOf(login))
        val access = PluginAccess(record, spec.source, "123", credentials, PluginData(JSONObject()) {}) { true }
        val count = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            count.incrementAndGet()
            val request = chain.request()
            assertEquals(endpoint, request.url.toString())
            assertNull(request.header("Authorization"))
            assertFalse(JSONObject(Buffer().also(request.body!!::writeTo).readUtf8()).getJSONObject("headers").has("Cookie"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("unauthorized")
                .body("".toResponseBody()).build()
        }.build()
        val network = PluginNetwork(access) { _, _, check -> check(); client }
        try {
            script.production = network
            script.route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
            script.activate()
            assertEquals("signer-token-required", assertThrows(PluginFailure::class.java) {
                script.invoke("searchSongs", "demo", 1, 0)
            }.code)
            assertEquals(setOf<String?>(null), config.challenges.state.value.keys)
            assertTrue(config.copy(token = PluginSecret("replacement")).challenges.state.value.isEmpty())
            assertTrue(config.copy(endpoint = "https://new.example.org/sign").challenges.state.value.isEmpty())
            assertEquals("signer-token-required", assertThrows(PluginFailure::class.java) {
                script.invoke("searchSongs", "demo", 1, 0)
            }.code)
            script.invoke("restoreSession", JSONObject(credentials), capability = "auth@1")
            assertEquals("signer-account", assertThrows(PluginFailure::class.java) {
                script.invoke("getListeningScenes", capability = "coda.home@1")
            }.code)
            assertEquals(1, count.get())
        } finally { access.close() }
    }

    @Test fun approvedSuccessorAuthenticatesSceneListAndSelectedFeedWithoutManualToken() = archive { script, manifest, digest ->
        val spec = manifest.services.single()
        val catalog = SigningRecommendations(JSONArray(File("src/main/res/raw/signing_recommendations.json").readText()))
        val address = requireNotNull(catalog[spec])
        val credentials = mapOf("userid" to "123", "sessionid" to "fixture", "cookie" to "sessionid=fixture")
        val login = PluginLogin(spec.source, "123", "Test", null, PluginSecret(JSONObject(credentials).toString()))
        val binding = ServiceBinding(spec, digest, address, null, accounts = setOf("123"))
        val record = PluginRecord(manifest, digest, null, "local", null, true, true,
            mapOf(spec.source to SourceMode.Enabled), PluginHub.defaults(manifest), mapOf(spec.id to binding),
            selected = mapOf(spec.source to "123"), logins = listOf(login))
        val access = PluginAccess(record, spec.source, "123", credentials, PluginData(JSONObject()) {}, catalog) { true }
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths += request.url.encodedPath
            val result = if (request.url.toString() == address) {
                val auth = request.header("Authorization")
                assertNull(request.header("Cookie"))
                assertTrue(catalog.bundledCredential(spec, address, auth) != null)
                assertNull(catalog.bundledCredential(spec, address, "Bearer unrelated"))
                assertNull(catalog.bundledCredential(spec, endpoint, auth))
                assertNull(catalog.bundledCredential(spec, address + "/other", auth))
                assertNull(catalog.bundledCredential(spec.copy(route = spec.target), address, auth))
                assertFalse(record.encodeRecord().toString().contains(requireNotNull(auth).removePrefix("Bearer ")))
                """{"headers":{"X-Helios":"first","X-Medusa":"second"}}"""
            } else {
                assertEquals(spec.target.host, request.url.host)
                if (request.url.encodedPath.endsWith("song-tab")) {
                    val payload = Buffer().also { requireNotNull(request.body).writeTo(it) }.readUtf8()
                    assertEquals(42, JSONObject(payload).getJSONObject("feed_preference").getInt("scene_mode_id"))
                }
                reply(request)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(result.toResponseBody()).build()
        }.build()
        val network = PluginNetwork(access) { _, _, check -> check(); client }
        try {
            script.production = network
            script.route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
            script.activate()
            script.invoke("restoreSession", JSONObject(credentials), capability = "auth@1")
            val modes = parseListeningScenes(script.invoke("getListeningScenes", capability = "coda.home@1"))
            assertEquals(42, modes.single { it.mode == "night" }.id)
            val input = JSONObject().put("kind", "scene").put("scene", modes.last().toSceneJson())
            val feed = script.invoke("getSceneFeed", input, capability = "coda.home@1") as JSONObject
            assertEquals("17", feed.getJSONArray("songs").getJSONObject(0).getString("id"))
            assertEquals(listOf("/sign", "/luna/pc/feed/mode", "/sign", "/luna/pc/feed/song-tab"), paths)
        } finally { access.close() }
    }

    @Test fun signedCatalogPlaybackAndLibrary() = archive { script, manifest, digest ->
        val spec = manifest.services.single()
        val credentials = mapOf("userid" to "123", "sessionid" to "fixture", "cookie" to "sessionid=fixture")
        val binding = ServiceBinding(spec, digest, endpoint, null, anonymous = true, accounts = setOf("123"))
        val login = PluginLogin(spec.source, "123", "Test", null, PluginSecret(JSONObject(credentials).toString()))
        val record = PluginRecord(manifest, digest, null, "local", null, true, true,
            mapOf(spec.source to SourceMode.Enabled), PluginHub.defaults(manifest), mapOf(spec.id to binding),
            selected = mapOf(spec.source to "123"), logins = listOf(login))
        val access = PluginAccess(record, spec.source, "123", credentials, PluginData(JSONObject()) {}) { true }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(reply(request).toResponseBody()).build()
        }.build()
        val network = PluginNetwork(access) { _, _, check -> check(); client }
        try {
            script.production = network
            script.route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
            script.activate()
            fun scenes() = script.invoke("getListeningScenes", capability = "coda.home@1") as JSONArray
            assertEquals("auth-required", assertThrows(PluginFailure::class.java) { scenes() }.code)
            script.invoke("restoreSession", JSONObject(credentials), capability = "auth@1")
            val result = script.invoke("searchSongs", "音乐 🎧", 1, 0) as JSONObject
            val song = result.getJSONArray("items").getJSONObject(0)
            assertEquals("17", song.getString("id"))
            val lists = script.invoke("getRecommendedCollections", 5, capability = "recommendations@1") as JSONArray
            assertEquals("22", lists.getJSONObject(0).getString("id"))
            val fm = script.invoke("getPersonalFm", capability = "recommendations@1") as JSONArray
            assertEquals("17", fm.getJSONObject(0).getString("id"))
            assertEquals(42, scenes().getJSONObject(3).getInt("sceneId"))
            val audio = script.invoke("getAudioSource", song, "exhigh", capability = "playback.audio@1") as JSONObject
            assertEquals(audioUrl, audio.getString("url"))
            assertEquals(320000, audio.getInt("bitrate"))
            val lyrics = script.invoke("getLyrics", song, capability = "lyrics@1") as JSONObject
            assertEquals("[00:01.00]Song", lyrics.getString("lrc"))
            assertEquals("[00:01.00]歌", lyrics.getString("translation"))
            val library = script.invoke("getUserPlaylists", capability = "library@1") as JSONArray
            assertTrue(library.getJSONObject(0).getBoolean("isLiked"))
            assertTrue(library.getJSONObject(1).getBoolean("isSubscribed"))
            fun like(value: Boolean) = script.invoke("likeSong", song, value, capability = "mutations@1")
            fun favorites() = script.invoke("getLikedSongs", capability = "library@1") as JSONArray
            like(true)
            assertEquals("17", favorites().getJSONObject(0).getString("id"))
            like(false)
            assertEquals(0, favorites().length())
            signerDown = true
            assertThrows(PluginFailure::class.java) { scenes() }
            assertThrows(PluginFailure::class.java) { like(true) }
            assertFalse(liked)
        } finally {
            access.close()
        }
    }

    @Test fun qrConfirmationWaitsForCookieAndSmsReusesItsOwnPage() = archive { script, _, _ ->
        val pages = AtomicInteger()
        val polls = AtomicInteger()
        val cookie = JSONArray("""[{"name":"sessionid","value":"fixture","domain":".qishui.com"}]""")
        val smsSubmitted = java.util.concurrent.atomic.AtomicBoolean()
        script.response = """{"my_info":{"id":"123","nickname":"Test"}}"""
        script.page = { args ->
            when (args.getString(0)) {
                "open" -> "page${pages.incrementAndGet()}"
                "close" -> null
                "cookies" -> when (args.getString(1)) {
                    "page1" -> if (polls.get() >= 5) cookie else JSONArray()
                    "page2" -> if (smsSubmitted.get()) cookie else JSONArray()
                    else -> error("Unexpected page")
                }
                "evaluate" -> {
                    val values = args.getJSONObject(3)
                    if (values.has("securitySeed")) true else {
                        val path = values.getString("address").substringBefore('?')
                        val data = when {
                            path.endsWith("/get_qrcode/") ->
                                """{"token":"poll","qrcode_index_url":"https://bff-pc.qishui.com/?token=scan"}"""
                            path.endsWith("/check_qrconnect/") -> {
                                assertTrue(values.getString("body").contains("token=poll"))
                                val status = when (polls.incrementAndGet()) {
                                    1, 2 -> "new"
                                    3 -> "scanned"
                                    else -> "confirmed"
                                }
                                """{"status":"$status"}"""
                            }
                            path.endsWith("/send_code/") -> """{"retry_time":45}"""
                            path.endsWith("/sms_login/") -> {
                                smsSubmitted.set(true)
                                "{}"
                            }
                            else -> error("Unexpected page request")
                        }
                        JSONObject().put("signatureLength", 1).put("sessionTokenMatches", true)
                            .put("status", 200).put("text", """{"data":$data}""")
                    }
                }
                else -> error("Unexpected page action")
            }
        }
        script.activate()
        fun auth(name: String, vararg args: Any) = script.invoke(name, *args, capability = "auth@1") as JSONObject
        val qr = auth("createQr")
        assertTrue(qr.getString("url").contains("token=scan"))
        val key = qr.getString("key")
        for (expected in listOf("waiting", "waiting", "scanned", "scanned")) {
            assertEquals(expected, auth("checkLogin", key).getString("status"))
            assertEquals(0, script.requests.get())
        }
        val result = auth("checkLogin", key)
        assertEquals("confirmed", result.getString("status"))
        assertEquals("123", result.getJSONObject("credentials").getString("userid"))
        assertEquals("expired", auth("checkLogin", key).getString("status"))
        assertEquals(1, pages.get())
        val phone = JSONObject().put("countryCode", "86").put("phone", "00000000000")
        assertEquals(45, auth("sendSmsCode", phone).getInt("resendSeconds"))
        val sms = auth("smsLogin", phone.put("code", "000000"))
        assertEquals("123", sms.getJSONObject("credentials").getString("userid"))
        assertEquals(2, pages.get())
        assertEquals(2, script.requests.get())
    }
}
