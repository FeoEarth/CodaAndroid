// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.security.*
import java.security.spec.InvalidKeySpecException
import java.security.spec.KeySpec
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real published archive, QuickJS, bridge, JCA and HTTP request construction. All HTTP replies are local. */
class QqPackageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val exchanges = mutableListOf<String>()
    private var failSearch = false
    private val client = OkHttpClient.Builder().addInterceptor { reply(it.request()) }.build()

    @Test fun coldDeviceAfterQrLoginUsesAuthenticatedLibraryAndPrimarySearch() {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        assumeTrue(path != null)
        val archive = File(File(path!!).parentFile, "plugins/qq.codaplugin")
        assertEquals("a54ead24e9904ba8a87d4334378933d1267a825b1c59e8d048a0db72359503fb", Hashing.sha256Hex(archive.readBytes()))
        val packages = PluginPackages(tmp.root)
        val staged = archive.inputStream().use { (packages.inspect(it, archive.name) as PluginImport.Bundle).staged }
        val directory = packages.promote(staged, null)
        val manifest = packages.verify("qq", staged.digest, null)
        assertEquals("1.1.0", manifest.version)
        val record = PluginRecord(manifest, staged.digest, null, "local", null, true, true,
            mapOf("qq" to SourceMode.Enabled), PluginGrants(manifest.permissions, manifest.hosts))
        val last = object : Provider("CodaTestKeystore", 1.0, "Cannot import public keys") {
            init { put("KeyFactory.RSA", KeystoreFactory::class.java.name) }
        }
        check(Security.addProvider(last) > 0)
        try {
            val saved = runtime(directory, record) {
                val qr = invoke("createQr", "qq", capability = "auth@1") as JSONObject
                val state = invoke("checkLogin", qr.getString("key"), capability = "auth@1") as JSONObject
                assertEquals("confirmed", state.getString("status"))
                val result = runBlocking {
                    confirmedPluginLogin(state, "revision", "QQ 音乐") {
                        invoke("getProfile", it, capability = "auth@1") as JSONObject
                    }
                }
                assertEquals("123456", result.profile.getString("userId"))
                assertEquals("Tester", result.profile.getString("nickname"))
                val login = PluginLogin("qq", result.profile.getString("userId"), result.profile.getString("nickname"),
                    result.profile.optString("avatarUrl"), PluginSecret(result.credentials.toString()))
                record.copy(logins = listOf(login), selected = mapOf("qq" to login.account)).encodeRecord().toString()
            }
            assertTrue("getProfile must reach the primary endpoint", "GetHomepageHeader" in exchanges)
            exchanges.clear()
            // Separate worker and storage, like a restart with no cached device identifiers.
            runtime(directory, decodePluginRecord(JSONObject(saved))) {
                fun library(name: String) = invoke(name, capability = "library@1").checkedScriptRows()
                val qq = MusicProvider.QQ
                assertTrue(library("getUserPlaylists").scriptEntries(qq).any { it.title == "Playlist" })
                assertEquals("One", library("getLikedSongs").scriptTracks(qq).single().title)
                assertEquals("Singer", library("getFollowedArtists").scriptEntries(qq, CatalogKind.Artists).single().title)
                assertEquals("Album", library("getUserAlbums").scriptEntries(qq, CatalogKind.Albums).single().title)
                assertEquals("One", invoke("getDailySongs", capability = "recommendations@1").scriptTracks(qq).single().title)
                assertEquals("One", invoke("searchSongs", "One", 10, 0).scriptTracks(qq).single().title)
                assertEquals(listOf("Qimei", "GetSession", "GetPlaylistByUin", "CgiGetPlaylistFavInfo",
                    "CgiGetDiss", "GetFollowSingerList", "albums", "uniform_get_Dissinfo", "DoSearchForQQMusicLite"), exchanges)
                val credentials = JSONObject(sessionCredentials(production!!.access.credentials, "123456"))
                assertEquals("valid", invoke("validate", credentials, capability = "auth@1"))
                val status = invoke("getMembership", credentials, capability = "auth@1") as JSONObject
                assertFalse(status.getBoolean("isMember"))
                assertEquals(1, exchanges.count { it == "Qimei" })
                assertEquals(1, exchanges.count { it == "GetSession" })
                failSearch = true
                val failure = assertThrows(PluginFailure::class.java) { invoke("searchSongs", "One", 10, 0) }
                assertEquals(listOf("DoSearchForQQMusicLite", "legacy"), exchanges.takeLast(2))
                assertEquals("network", failure.code)
                assertNull(failure.cryptoStep)
                assertNull("Two endpoints responded", failure.responseStatus)
                failSearch = false
                invoke("logout", capability = "auth@1")
                assertEquals("One", invoke("searchSongs", "One", 10, 0).scriptTracks(qq).single().title)
                assertEquals("guest-search", exchanges.last())
            }
        } finally {
            Security.removeProvider(last.name)
        }
    }

    private fun <T> runtime(directory: File, record: PluginRecord, block: CodaRuntimeTest.Fixture.() -> T): T {
        val login = record.logins.singleOrNull()
        val fields = login?.let { JSONObject(it.credentials.value).pluginStringMap() }.orEmpty()
        val access = PluginAccess(record, "qq", login?.account, fields, PluginData(JSONObject()) {}) { true }
        try {
            val network = PluginNetwork(access, authenticating = login == null) { _, _, _ -> client }
            return CodaRuntimeTest().Fixture(directory).use { worker ->
                worker.production = network
                worker.route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
                worker.activate()
                if (login != null) {
                    worker.invoke("restoreSession", JSONObject(sessionCredentials(fields, login.account)), capability = "auth@1")
                }
                worker.block()
            }
        } finally {
            access.close()
        }
    }

    private fun reply(req: Request): Response {
        val res = Response.Builder().code(200).message("fixture").protocol(Protocol.HTTP_1_1).request(req)
        fun cookie(value: String, body: String = ""): String {
            res.header("Set-Cookie", "$value; Path=/; Secure")
            return body
        }
        fun payload() = JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
        val path = req.url.encodedPath
        val result = when (req.url.host) {
            "xui.ptlogin2.qq.com" -> cookie("pt_login_sig=login")
            "ssl.ptlogin2.qq.com" -> when (path) {
                "/ptqrshow" -> cookie("qrsig=signature", "test-image")
                "/ptqrlogin" -> "ptuiCB('0','0','https://graph.qq.com/handshake','0','ok','Tester')"
                else -> error("unexpected QR request")
            }
            "graph.qq.com" -> if (path == "/handshake") cookie("p_skey=fixture") else {
                check(path == "/oauth2.0/authorize" && req.method == "POST")
                res.code(302).header("Location", "https://y.qq.com/portal/wx_redirect.html?code=fixture")
                ""
            }
            "api.tencentmusic.com" -> {
                exchanges += "Qimei"
                val params = payload().getJSONObject("qimeiParams")
                assertEquals(128, Base64.getDecoder().decode(params.getString("key")).size)
                val ciphertext = Base64.getDecoder().decode(params.getString("params"))
                assertTrue(ciphertext.isNotEmpty() && ciphertext.size % 16 == 0)
                """{"data":{"data":{"q16":"local","q36":"fixture"}}}"""
            }
            "u.y.qq.com" -> rpc(req, payload())
            "c.y.qq.com" -> if (path.startsWith("/fav/")) {
                exchanges += "albums"
                """{"code":0,"data":{"albumlist":[{"albummid":"album","albumname":"Album"}]}}"""
            } else {
                check(req.method == "GET" && path.endsWith("/search_for_qq_cp"))
                exchanges += "legacy"
                res.code(500)
                ""
            }
            else -> error("unexpected endpoint")
        }
        return res.body(result.toResponseBody()).build()
    }

    private fun rpc(req: Request, body: JSONObject): String {
        val key = if (body.has("req")) "req" else "req_0"
        val rpc = body.getJSONObject(key)
        val method = rpc.getString("method")
        exchanges += method
        val params = rpc.getJSONObject("param")
        val comm = body.getJSONObject("comm")
        if (method == "DoSearchForQQMusicLite" && !comm.has("authst")) {
            check(params.getInt("search_type") == 7 && "fixture-key" !in req.header("Cookie").orEmpty())
            exchanges += "guest-search"
        } else if (method !in setOf("QQLogin", "GetSession", "vip_login_base")) {
            check(comm.getString("qq") == "123456" && comm.getString("authst") == "fixture-key")
            check(comm.getInt("tmeLoginType") == 2 && "qqmusic_uin=123456" in req.header("Cookie").orEmpty())
        }
        val songs = """[{"id":42,"mid":"track","name":"One","singer":[{"name":"Singer"}]}]"""
        val data = when (method) {
            "QQLogin" -> {
                check(params.getString("code") == "fixture")
                """{"str_musicid":"123456","musickey":"fixture-key","encryptUin":"opaque","loginType":2}"""
            }
            "GetSession" -> """{"session":{"uid":"device","sid":"session"}}"""
            "GetRank" -> "{}"
            "vip_login_base" -> {
                check(comm.getInt("uin") == 123456)
                """{"identity":{"vip":0}}"""
            }
            "GetHomepageHeader" -> """{"Info":{"BaseInfo":{"Name":"Tester","Avatar":"https://y.qq.com/avatar.png"}}}"""
            "GetPlaylistByUin" -> """{"v_playlist":[{"tid":123,"dissname":"Playlist","dirid":1}]}"""
            "CgiGetPlaylistFavInfo" -> """{"v_list":[],"hasmore":0}"""
            "CgiGetDiss", "uniform_get_Dissinfo" -> """{"songlist":$songs,"hasmore":0}"""
            "GetFollowSingerList" -> {
                check(params.getString("HostUin") == "opaque")
                """{"List":[{"MID":"artist","Name":"Singer"}],"HasMore":false}"""
            }
            "DoSearchForQQMusicLite" -> {
                check(params.getString("query") == "One" && params.getInt("page_num") == 1)
                if (failSearch) return """{"code":0,"req_0":{"code":0,"data":{}}}"""
                """{"body":{"item_song":$songs},"meta":{"sum":1}}"""
            }
            else -> error("unexpected RPC")
        }
        return """{"code":0,"$key":{"code":0,"data":$data}}"""
    }

    /** Mimic AndroidKeyStore at the end of the JCA provider list. A failed SPKI probe on
     * the same factory previously left it stuck on this provider for valid PKCS#1. */
    class KeystoreFactory : KeyFactorySpi() {
        override fun engineGeneratePublic(spec: KeySpec): PublicKey = throw InvalidKeySpecException()
        override fun engineGeneratePrivate(spec: KeySpec): PrivateKey = throw InvalidKeySpecException()
        override fun <T : KeySpec> engineGetKeySpec(key: Key, spec: Class<T>): T = throw InvalidKeySpecException()
        override fun engineTranslateKey(key: Key): Key = throw InvalidKeyException()
    }
}
