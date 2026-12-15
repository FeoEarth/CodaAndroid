// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/** Exercise branches of the external packages themselves. Every host response is local and synthetic. */
class CodaPackageRuntimeTest {
    private fun plugin(name: String, block: CodaRuntimeTest.Fixture.() -> Unit) {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        CodaRuntimeTest().Fixture(File(root!!, name)).use {
            it.activate()
            it.block()
        }
    }

    private fun CodaRuntimeTest.Fixture.restore() {
        val credentials = JSONObject().put("userid", "42").put("token", "fixture").put("MUSIC_U", "fixture")
        invoke("restoreSession", credentials, capability = "auth@1")
    }

    private fun reply(body: String, vararg cookies: String) = JSONObject().put("status", 200)
        .put("setCookies", JSONArray(cookies.toList()))
        .put("body", Base64.getEncoder().encodeToString(body.toByteArray()))

    private val JSONArray.url get() = getJSONObject(0).getString("url")

    @Test fun smsKeepsChallengeCookiesAndConsumesTheConfirmedIdentityJustOnce() = plugin("netease") {
        assumeTrue(calls.registration(id)?.optJSONObject("auth@1")?.optBoolean("smsLogin") == true)
        val record = PluginRecord(manifest, "fixture", null, "local", null, true, true,
            mapOf(id to SourceMode.Enabled), PluginHub.defaults(manifest))
        val access = PluginAccess(record, id, null, emptyMap(), PluginData(JSONObject()) {}) { true }
        val paths = mutableListOf<String>()
        var risk = -460
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val reply = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            val json = when (path) {
                "/api/sms/captcha/sent" -> {
                    reply.addHeader("Set-Cookie", "challenge=x=y; Path=/; HttpOnly")
                    """{"code":200}"""
                }
                "/api/w/login/cellphone" -> {
                    check(request.header("Cookie").orEmpty().contains("challenge=x=y"))
                    val form = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                    check("captcha=012345" in form && "countrycode=86" in form)
                    if (risk != 0) """{"code":$risk,"message":"private reply"}"""
                    else {
                        reply.addHeader("Set-Cookie", "other=x; Expires=Wed, 21 Oct 2037 07:28:00 GMT")
                        reply.addHeader("Set-Cookie", "MUSIC_U=fixture=value; Secure; Path=/")
                        """{"code":200}"""
                    }
                }
                "/eapi/nuser/account/get" -> {
                    check(request.header("Cookie").orEmpty().contains("MUSIC_U=fixture=value"))
                    """{"code":200,"profile":{"userId":42,"nickname":"Example","avatarUrl":"https://example.org/me.png"}}"""
                }
                else -> throw java.io.IOException("Unexpected network operation in fixture")
            }
            reply.body(json.toResponseBody()).build()
        }.build()
        val network = PluginNetwork(access) { _, _, _ -> client }
        route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
        val input = JSONObject().put("phone", "123456789").put("countryCode", "86")
        invoke("sendSmsCode", input, capability = "auth@1")
        input.put("code", "012345")
        for (code in listOf(-460, -462)) {
            risk = code
            val error = assertThrows(PluginFailure::class.java) { invoke("smsLogin", input, capability = "auth@1") }
            assertEquals(code, error.businessCode())
            assertEquals(LoginReason.Challenge, loginIssue(error).reason)
        }
        risk = 0
        val result = invoke("smsLogin", input, capability = "auth@1") as JSONObject
        val login = runBlocking {
            confirmedPluginLogin(result, "fixture", "Music") {
                invoke("getProfile", it, capability = "auth@1") as JSONObject
            }
        }
        assertEquals("https://example.org/me.png", login.profile.getString("avatarUrl"))
        assertEquals("42", login.profile.getString("userId"))
        assertEquals("Example", login.profile.getString("nickname"))
        assertTrue(login.credentials.getString("MUSIC_U") == "fixture=value")
        assertEquals(2, paths.count { it.endsWith("/account/get") })
        assertEquals(0, access.readCookies().length()) // cookies:false still exposes each response pair
    }

    @Test fun neteaseBuildsTwoBinaryPlaybackReportsAndDropsDuplicateEnd() = plugin("netease") {
        val packets = mutableListOf<ByteArray>()
        storage["lastRefresh"] = 99991231
        route = { _, args ->
            require("/api/clientlog/encrypt/upload" in args.url)
            val body = Base64.getDecoder().decode(args.getString(1))
            val text = body.toString(Charsets.ISO_8859_1)
            val filename = text.substringAfter("filename=\"").substringBefore('"')
            val start = text.indexOf("\r\n\r\n") + 4
            val end = text.lastIndexOf("\r\n--")
            packets.add(body.copyOfRange(start, end))
            reply("""{"data":{"successfiles":["$filename"]}}""")
        }
        restore()
        val entry = JSONObject("""{"type":"start","song":{"id":"702","durationMs":70000},"quality":"standard"}""")
        invoke("reportPlayback", entry, capability = "reports@1")
        entry.put("type", "end").put("progress", 27).put("duration", 70)
        invoke("reportPlayback", entry, capability = "reports@1")
        invoke("reportPlayback", entry, capability = "reports@1")
        assertEquals(2, packets.size)
        for (packet in packets) {
            val bytes = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("NCBL", String(packet, 0, 4, Charsets.US_ASCII))
            assertEquals(3, bytes.getInt(4))
            assertEquals(74 + bytes.getShort(72), bytes.getShort(8).toInt())
            assertEquals(packet.size, bytes.getShort(8) + bytes.getInt(66))
            assertEquals(0x4343, bytes.getShort(70).toInt())
            assertFalse(packet.copyOfRange(26, 58).all { it == 0.toByte() })
        }
        assertFalse(packets[0].contentEquals(packets[1]))
    }

    @Test fun kugouSplitsFileAndCommitsCloudEntry() = plugin("kugou") {
        val chunks = mutableListOf<Pair<Long, Long>>()
        val stages = mutableListOf<String>()
        val mib = 1048576L
        description = JSONObject().put("name", "song.mp3").put("size", 2 * mib + 31)
            .put("extension", "mp3").put("md5", "a".repeat(32)).put("isAudio", true)
        route = { method, args ->
            val path = args.url.substringBefore('?').substringAfter("://").substringAfter('/')
            stages.add(path)
            val data = when (path) {
                "bsstrackercdngz/v1/upload/auth" -> """{"authorization":"fixture"}"""
                "v2/multipart/initiate/music" -> """{"upload_id":"42","external_host":"https://unit.invalid"}"""
                "v3/multipart/upload" -> {
                    val options = args.getJSONObject(0)
                    require(method == "net.upload" && options.getString("file") == "opaque")
                    chunks.add(options.getLong("offset") to options.getLong("length"))
                    "{}"
                }
                "v1/add_files" -> {
                    require(Base64.getDecoder().decode(args.getString(1)).size % 16 == 0)
                    "{}"
                }
                else -> "{}"
            }
            reply("""{"status":1,"data":$data}""")
        }
        restore()
        invoke("uploadCloudFile", "opaque", capability = "coda.cloud@1")
        assertEquals(listOf(0L to mib, mib to mib, 2 * mib to 31L), chunks)
        assertEquals(listOf("v3/multipart/complete", "v1/add_files"), stages.takeLast(2))
    }

    @Test fun qqUsesResponseCookiePairsAcrossQrPollAndCancel() = plugin("qq") {
        var header = ""
        route = { _, args ->
            when {
                "xlogin?" in args.url -> reply("", "pt_login_sig=login")
                "ptqrshow?" in args.url -> reply("test-image", "qrsig=signature")
                "ptqrlogin?" in args.url -> {
                    header = args.getJSONObject(0).getJSONObject("headers").getString("Cookie")
                    reply("ptuiCB('67','','','','scanned','')")
                }
                else -> error("Unexpected QR request")
            }
        }
        val qr = invoke("createQr", "qq", capability = "auth@1") as JSONObject
        val key = qr.getString("key")
        assertTrue(key.startsWith("qq:"))
        assertEquals("test-image", Base64.getDecoder().decode(qr.getString("imageBase64")).decodeToString())
        fun poll() = (invoke("checkLogin", key, capability = "auth@1") as JSONObject).getString("status")
        assertEquals("scanned", poll())
        assertEquals("qrsig=signature; pt_login_sig=login", header)
        invoke("cancelQr", key, capability = "auth@1")
        assertEquals("expired", poll())
        assertEquals(3, requests.get())
    }

    @Test fun bodianRetainsSongMetadataAndMapsServedTierAndQmcKey() = plugin("bodian") {
        var forwarded = false
        route = { _, args ->
            val data = when {
                "search/music/list" in args.url -> """{"resultList":[{"id":42,"songName":"曲","duration":30,"freeSign":"tag"}]}"""
                "checkRight" in args.url -> """{"status":1}"""
                "audioUrl" in args.url -> {
                    forwarded = "freeSign=tag" in args.url && "br=20900kmflac" in args.url
                    """{"format":"mflac","audioHttpsUrl":"https://unit.invalid/song.mflac","bitrate":20501,"eKey":"fixture"}"""
                }
                else -> error("Unexpected playback request")
            }
            reply("""{"code":200,"data":$data}""")
        }
        restore()
        val page = invoke("searchSongs", "曲", 5, 0) as JSONObject
        val song = page.getJSONArray("items").getJSONObject(0)
        assertEquals("tag", song.getJSONObject("data").getString("freeSign"))
        val stream = invoke("getAudioSource", song, "jymaster", capability = "playback.audio@1") as JSONObject
        assertTrue(forwarded)
        assertEquals("sky", stream.getString("quality"))
        assertEquals(30_000, stream.getInt("durationMs"))
        assertEquals("flac", stream.getString("format"))
        assertEquals("qmc", stream.getJSONObject("encryption").getString("scheme"))
        assertEquals("fixture", stream.getJSONObject("encryption").getString("key"))
    }

    @Test fun qishuiRetainsCursorDeduplicatesAndReadsTimedTranslation() = plugin("qishui") {
        fun track(id: String) = """{"entity":{"track_wrapper":{"track":{"id":"$id","name":"曲","duration":45000}}}}"""
        route = { _, args ->
            when {
                args.url.endsWith("/sign") -> reply("""{"x-helios":"one","x-medusa":"two"}""")
                "cursor=0" in args.url -> reply("""{"result_groups":[{"data":[${track("a")}],"next_cursor":"next","has_more":true}]}""")
                "cursor=next" in args.url -> reply("""{"result_groups":[{"data":[${track("a")},${track("b")}],"has_more":false}]}""")
                "track_id=b" in args.url -> reply("""{"lyric":{"content":"[100,400]<0,400,0>hi","translations":{"cn":"[00:00.10]你好"}}}""")
                else -> error("Unexpected track request")
            }
        }
        val first = invoke("searchSongs", "曲", 1, 0) as JSONObject
        val second = invoke("searchSongs", "曲", 1, 1) as JSONObject
        assertEquals("a", first.getJSONArray("items").getJSONObject(0).getString("id"))
        val song = second.getJSONArray("items").getJSONObject(0)
        assertEquals("b", song.getString("id"))
        assertEquals(2, second.getInt("total"))
        val lyrics = invoke("getLyrics", song, capability = "lyrics@1") as JSONObject
        assertEquals("krc", lyrics.getJSONObject("main").getString("format"))
        assertEquals("[00:00.10]你好", lyrics.getString("translation"))
        assertEquals(5, requests.get())
    }
}
