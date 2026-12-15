// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/** Run the unchanged published archive with the JNI runtime. Only Browser input and wire replies are fixtures. */
class SpotifyPackageTest {
    @get:Rule val tmp = TemporaryFolder()
    private val item = "0123456789abcdefghijkl"
    private val createdId = "1234567890abcdefghijkl"
    @Volatile private var hasSong = true
    @Volatile private var liked = true
    @Volatile private var reject = false
    private val track = """{"uri":"spotify:track:$item","name":"Song","duration":{"totalMilliseconds":123000},
        "artists":{"items":[{"profile":{"name":"Artist"}}]}}"""
    private val playlist = """{"uri":"spotify:playlist:$item","name":"List","currentUserCapabilities":{"canEditItems":true},
        "content":{"items":[{"uid":"row1","itemV2":{"data":$track}}],"totalCount":1}}"""
    private val sections = """{"items":[{"uri":"row","sectionItems":{"items":[{"content":{"data":$playlist}}]}}]}"""
    private val pagedId = "0123456789abcdefghijkm"
    private val pageRequests = ConcurrentLinkedQueue<Pair<Int, Int>>()
    @Volatile private var omitLastSong = false

    private fun trackId(index: Int) = (index + 1).toString().padStart(22, '0')

    // Simulate a server cap below both initial request limits. Only the archive
    // decides how many subsequent pages to fetch and how to combine them.
    private fun catalogPage(operation: String, variables: JSONObject): String {
        val album = operation == "getAlbum"
        val kind = if (album) "album" else "playlist"
        assertEquals("spotify:$kind:$pagedId", variables.getString("uri"))
        val total = if (album) 113 else 267
        val offset = variables.getInt("offset")
        val limit = variables.getInt("limit")
        pageRequests.add(offset to limit)
        val available = if (omitLastSong) total - 1 else total
        val rows = JSONArray()
        for (i in offset until minOf(available, offset + minOf(limit, 50))) {
            val song = JSONObject(track).put("uri", "spotify:track:${trackId(i)}")
            rows.put(if (album) JSONObject().put("track", song)
                else JSONObject().put("uid", "row$i").put("itemV2", JSONObject().put("data", song)))
        }
        val page = JSONObject().put("items", rows).put("totalCount", total)
        val card = JSONObject().put("uri", variables.getString("uri")).put("name", "Large collection")
            .put(if (album) "tracksV2" else "content", page)
        return JSONObject().put(if (album) "albumUnion" else "playlistV2", card).toString()
    }

    private fun checkCatalogPagination(fixture: CodaRuntimeTest.Fixture) {
        val card = JSONObject().put("id", pagedId).put("trackCount", 50)
        fun checkDetail(member: String, kind: String, total: Int, initialLimit: Int) {
            pageRequests.clear()
            val detail = fixture.invoke(member, card, capability = "catalog@1") as JSONObject
            assertEquals(total, detail.getJSONObject(kind).getInt("trackCount"))
            val songs = detail.getJSONArray("songs")
            assertEquals(total, songs.length())
            for (i in 0 until total) assertEquals(trackId(i), songs.getJSONObject(i).getString("id"))
            // The archive can issue subsequent requests concurrently.
            val expected = listOf(0 to initialLimit) + (50 until total step 50).map { it to 50 }
            assertEquals(expected, pageRequests.sortedBy { it.first })
        }
        checkDetail("getPlaylistDetail", "playlist", 267, 500)
        checkDetail("getAlbumDetail", "album", 113, 100)
        omitLastSong = true
        assertEquals("incomplete", assertThrows(PluginFailure::class.java) {
            fixture.invoke("getPlaylistDetail", card, capability = "catalog@1")
        }.code)
    }

    private fun data(name: String, variables: JSONObject?) = when (name) {
        "profileAttributes" -> """{"me":{"profile":{"username":"tester","name":"Test"}}}"""
        "searchTracks" -> {
            // A page can overlap the previous one, and the advertised count can be wrong.
            val rows = when (requireNotNull(variables).getInt("offset")) {
                0 -> listOf(item, trackId(0))
                2 -> listOf(trackId(0), trackId(1))
                4 -> listOf(trackId(1))
                else -> error("Search should stop after a page with no new songs")
            }.joinToString(",") { id -> """{"item":{"data":${track.replace(item, id)}}}""" }
            """{"searchV2":{"tracksV2":{"totalCount":100,"items":[$rows]}}}"""
        }
        "getTrack" -> """{"trackUnion":$track}"""
        "getAlbum" -> """{"albumUnion":{"uri":"spotify:album:$item","name":"Album","tracksV2":{"totalCount":1,"items":[{"track":$track}]}}}"""
        "fetchPlaylist" -> {
            val value = JSONObject(playlist)
            if (variables?.toString()?.contains(createdId) == true) value.put("uri", "spotify:playlist:$createdId")
            if (!hasSong) value.put("content", JSONObject().put("items", JSONArray()).put("totalCount", 0))
            JSONObject().put("playlistV2", value).toString()
        }
        "fetchLibraryTracks" -> if (!liked) """{"me":{"library":{"tracks":{"totalCount":0,"items":[]}}}}""" else """{"me":{"library":{"tracks":{"totalCount":1,"items":[{"track":{"data":$track}}]}}}}"""
        "libraryV3" -> """{"me":{"libraryV3":{"items":[],"totalCount":0}}}"""
        "home" -> """{"home":{"sectionContainer":{"sections":$sections}}}"""
        "browsePage" -> """{"browse":{"sections":$sections}}"""
        "addToLibrary", "removeFromLibrary" -> if (reject) """{"done":null}""" else {
            assertTrue(variables.toString().contains("spotify:track:$item"))
            liked = name == "addToLibrary"
            """{"done":true}"""
        }
        "addToPlaylist", "removeFromPlaylist" -> {
            val adding = name == "addToPlaylist"
            assertEquals("spotify:playlist:" + if (adding) createdId else item, variables?.getString("playlistUri"))
            assertTrue(variables.toString().contains(if (adding) "spotify:track:$item" else "row1"))
            hasSong = adding
            """{"done":true}"""
        }
        "addItemsToRootlist" -> """{"done":true}"""
        else -> "null"
    }

    @Test fun releasedArchiveRegistrationAuthAndCatalog() {
        val path = System.getenv("CODA_SPOTIFY_PACKAGE")
        assumeNotNull(path)
        val file = File(path!!)
        val sha = MessageDigest.getInstance("SHA-256")
        assertEquals("c7b4cab534f2d3c71d28f1f6c9790ec29ee7c7f598734531b26f977338143a2f",
            Hex.lower(sha.digest(file.readBytes())))
        val store = PluginPackages(tmp.root)
        val staged = (store.inspect(file.inputStream(), file.name) as PluginImport.Bundle).staged
        val directory = store.promote(staged, null)
        val manifest = store.verify("spotify", staged.digest, null)
        assertEquals(">=0.1.7", manifest.host)
        assertEquals("1.0.0", manifest.version)
        assertEquals("S", manifest.sources.single().mark?.glyph)
        assertEquals("#1DB954", manifest.sources.single().mark?.palette?.first())
        assertFalse(isNewerPluginVersion("1.0.0", manifest.version))
        assertFalse(manifest.sources.single().enableNotice.isNullOrBlank())
        val grants = PluginGrants(manifest.permissions, manifest.hosts)
        val record = PluginRecord(manifest, staged.digest, null, "local", null, true, true,
            mapOf("spotify" to SourceMode.Enabled), grants)
        val redirect = "http://127.0.0.1:5588/login"
        var clientId = ""
        val exchanges = mutableListOf<String>()
        val profileAttempts = java.util.concurrent.atomic.AtomicInteger()
        val browserStarts = java.util.concurrent.atomic.AtomicInteger()
        var challenge = ""
        val seen = ConcurrentHashMap.newKeySet<String>()
        val embed = System.getenv("CODA_SPOTIFY_EMBED")?.let { File(it).readText() }
        val publicId = "37i9dQZF1DXcBWIGoYBM5M"
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val form = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            var status = 200
            val body = when {
                req.url.encodedPath == "/api/token" -> {
                    assertEquals("https://accounts.spotify.com/api/token", req.url.toString())
                    assertEquals("POST", req.method)
                    assertNull(req.header("Cookie"))
                    val fields = req.url.newBuilder().encodedQuery(form).build()
                    assertEquals(clientId, fields.queryParameter("client_id"))
                    val refresh = when (fields.queryParameter("grant_type")) {
                        "authorization_code" -> {
                            assertEquals(redirect, fields.queryParameter("redirect_uri"))
                            val verifier = requireNotNull(fields.queryParameter("code_verifier"))
                            assertTrue(verifier.length in 43..128)
                            assertEquals(challenge, Base64.getUrlEncoder().withoutPadding().encodeToString(sha.digest(verifier.toByteArray())))
                            val code = requireNotNull(fields.queryParameter("code"))
                            exchanges.add(code)
                            if (code == "rejected") status = 400
                            "first"
                        }
                        "refresh_token" -> {
                            val token = requireNotNull(fields.queryParameter("refresh_token"))
                            exchanges.add(token)
                            if (token == "first") "restored" else "renewed"
                        }
                        else -> error("Unexpected OAuth grant")
                    }
                    if (status == 400) """{"error":"invalid_grant"}"""
                    else """{"access_token":"access-$refresh","refresh_token":"$refresh","expires_in":3600}"""
                }
                req.url.encodedPath == "/embed/playlist/$publicId" -> requireNotNull(embed)
                req.url.encodedPath.startsWith("/embed/") ->
                    """<script id="__NEXT_DATA__">{"props":{"pageProps":{"state":{"data":{"entity":{"name":"List","trackList":[
                      {"uri":"spotify:track:$item","title":"Song","duration":123000,"subtitle":"Artist"}]}}}}}}</script>"""
                req.url.encodedPath == "/playlist/v2/playlist" -> {
                    assertEquals("POST", req.method)
                    assertTrue(form.contains("New list"))
                    """{"uri":"spotify:playlist:$createdId"}"""
                }
                req.url.encodedPath.startsWith("/color-lyrics/") ->
                    """{"lyrics":{"syncType":"LINE_SYNCED","lines":[{"startTimeMs":"1200","words":"line"}]}}"""
                else -> {
                    val operation = JSONObject(form).getString("operationName")
                    if (operation == "profileAttributes" && profileAttempts.incrementAndGet() == 1)
                        throw java.net.UnknownHostException("private.invalid")
                    if (seen.add(operation) && operation == "searchTracks") status = 401
                    val token = when (exchanges.last()) {
                        "fixture+code" -> "first"
                        "first" -> "restored"
                        "restored" -> "renewed"
                        else -> error("Unexpected token exchange")
                    }
                    assertEquals("Bearer access-$token", req.header("Authorization"))
                    val variables = JSONObject(form).optJSONObject("variables")
                    val result = if (variables != null && variables.optString("uri").endsWith(":$pagedId")) {
                        catalogPage(operation, variables)
                    } else data(operation, variables)
                    """{"data":$result}"""
                }
            }
            Response.Builder().protocol(Protocol.HTTP_1_1).request(req).code(status).message("test")
                .body(body.toResponseBody()).build()
        }.build()
        fun CodaRuntimeTest.Fixture.connect(access: PluginAccess, login: Boolean) {
            val network = PluginNetwork(access, login) { _, _, _ -> client }
            production = network
            route = { method, args -> network.call(method, args) { _, _ -> } as JSONObject }
            assertFalse(activate().getJSONObject("spotify").has("playback.audio@1"))
        }
        val temporary = PluginAccess(record, "spotify", null, emptyMap(), PluginData(JSONObject()) {}) { true }
        val saved = CodaRuntimeTest().Fixture(directory).use { fixture ->
            fixture.connect(temporary, true)
            var result = "error=access_denied"
            fixture.page = { args ->
                browserStarts.incrementAndGet()
                val policy = LoginDestination(args.getJSONObject(0))
                assertEquals(LoginRoute.CustomTab, loginRoute(policy.browserTarget, true, true, false))
                val initial = policy.initial
                assertEquals("https://accounts.spotify.com/authorize", initial.newBuilder().query(null).build().toString())
                assertEquals("code", initial.queryParameter("response_type"))
                assertEquals("S256", initial.queryParameter("code_challenge_method"))
                assertEquals(redirect, initial.queryParameter("redirect_uri"))
                clientId = requireNotNull(initial.queryParameter("client_id"))
                challenge = requireNotNull(initial.queryParameter("code_challenge"))
                val raw = "$redirect?$result&state=" + requireNotNull(initial.queryParameter("state"))
                assertTrue(policy.callback.complete(raw))
                JSONObject().put("url", raw).put("cookies", JSONArray())
            }
            fun login() = fixture.invoke("webLogin", capability = "auth@1") as JSONObject
            assertEquals("oauth-denied", assertThrows(PluginFailure::class.java) { login() }.code)
            assertTrue(exchanges.isEmpty())
            result = "code=rejected"
            val refused = assertThrows(PluginFailure::class.java) { login() }
            assertEquals("refused", refused.code)
            assertEquals(LoginReason.TokenExchange, loginIssue(refused).reason)
            result = "code=fixture%2Bcode"
            val confirmed = runBlocking {
                val verification = LoginVerification()
                val session = async {
                    verification.during { runInterruptible(Dispatchers.IO) { login() } }
                }
                withTimeout(8000) {
                    val pause = verification.pending.filterNotNull().first()
                    assertEquals(TransportFault.DnsLookup, pause.fault)
                    assertFalse(session.isCompleted)
                    assertTrue(record.logins.isEmpty())
                    assertTrue(pause.resume())
                    assertFalse(pause.resume())
                    confirmedPluginLogin(session.await(), "fixture", "Spotify") {
                        fixture.invoke("getProfile", it, capability = "auth@1") as JSONObject
                    }
                }
            }
            assertEquals(3, browserStarts.get()) // cancelled, rejected, accepted
            assertEquals(listOf("rejected", "fixture+code"), exchanges)
            assertEquals(3, profileAttempts.get()) // failed, resumed, completed missing avatar lookup
            val id = confirmed.profile.getString("userId")
            assertEquals("2c75f2e9df357a71d0abc2d7", id)
            assertEquals("Test", confirmed.profile.getString("nickname"))
            val entry = PluginLogin("spotify", id, "Test", null, PluginSecret(confirmed.credentials.toString()))
            decodePluginRecord(JSONObject(record.copy(logins = listOf(entry), selected = mapOf("spotify" to id)).encodeRecord().toString()))
        }
        // Login storage is disposable. A new account context must work from the saved credentials alone.
        temporary.close()
        val account = requireNotNull(saved.active("spotify"))
        val credentials = JSONObject(requireNotNull(saved.login("spotify", account)).credentials.value)
        val access = PluginAccess(saved, "spotify", account, credentials.pluginStringMap(), PluginData(JSONObject()) {}) { true }
        CodaRuntimeTest().Fixture(directory).use { fixture ->
            fixture.connect(access, false)
            val link = fixture.invoke("searchPlaylists", "https://open.spotify.com/playlist/$item", 1, 0) as JSONObject
            val card = link.getJSONArray("items").getJSONObject(0)
            fun songs(member: String) = (fixture.invoke(member, card, capability = "catalog@1") as JSONObject).getJSONArray("songs")
            assertEquals(1, songs("getPlaylistDetail").length())
            if (embed != null) {
                val live = fixture.invoke("searchPlaylists", "https://open.spotify.com/playlist/$publicId", 1, 0) as JSONObject
                val result = live.getJSONArray("items").getJSONObject(0)
                assertEquals(publicId, result.getString("id"))
                val detail = fixture.invoke("getPlaylistDetail", result, capability = "catalog@1") as JSONObject
                assertTrue(detail.getJSONArray("songs").length() > 0)
            }
            fun auth(member: String, vararg args: Any) = fixture.invoke(member, *args, capability = "auth@1")
            UUID.fromString(credentials.getString("grant"))
            auth("restoreSession", credentials)
            assertEquals("valid", auth("validate", credentials))
            fun search(offset: Int) = fixture.invoke("searchSongs", "song", 2, offset) as JSONObject
            val first = search(0)
            assertTrue(first.getBoolean("hasMore"))
            val last = search(2)
            assertFalse(last.getBoolean("hasMore"))
            val hits = listOf(first, last).flatMap { it.getJSONArray("items").objects() }
            assertEquals(listOf(item, trackId(0), trackId(1)), hits.map { it.getString("id") })
            val song = hits.first()
            val renewed = (auth("refreshSession", credentials) as JSONObject).getJSONObject("credentials")
            assertEquals(listOf("rejected", "fixture+code", "first", "restored"), exchanges)
            assertEquals(credentials.pluginStringMap() + ("refresh_token" to "renewed"), renewed.pluginStringMap())
            assertFalse((auth("refreshSession", renewed) as JSONObject).has("credentials"))
            val batch = JSONArray().put(song)
            assertEquals(1, (fixture.invoke("getSongs", batch, capability = "songs@1") as JSONArray).length())
            assertEquals(1, songs("getAlbumDetail").length())
            assertEquals(1, songs("getPlaylistDetail").length())
            assertEquals(1, (fixture.invoke("getLikedSongs", capability = "library@1") as JSONArray).length())
            assertTrue((fixture.invoke("getUserPlaylists", capability = "library@1") as JSONArray).length() > 0)
            assertTrue((fixture.invoke("getHomeFeed", true, capability = "coda.home@1") as JSONObject).has("playlists"))
            assertEquals(1, (fixture.invoke("getRecommendedCollections", 5, capability = "recommendations@1") as JSONArray).length())
            fun write(member: String, vararg args: Any) = fixture.invoke(member, *args, capability = "mutations@1")
            fun likes() = (fixture.invoke("getLikedSongs", capability = "library@1") as JSONArray).length()
            checkLibraryMutation(write("likeSong", song, false))
            assertEquals(0, likes())
            reject = true
            assertEquals("refused", assertThrows(PluginFailure::class.java) { write("likeSong", song, true) }.code)
            assertEquals(0, likes())
            reject = false
            checkLibraryMutation(write("likeSong", song, true))
            assertEquals(1, likes())
            checkLibraryMutation(write("updatePlaylistTracks", card, batch, false))
            assertEquals(0, songs("getPlaylistDetail").length())
            val created = write("createPlaylist", "New list", false) as JSONObject
            val entry = createdPlaylist(created, MusicProvider.of("spotify"), "tester")
            assertEquals(createdId, entry?.playlistHandle)
            assertTrue(entry?.editablePlaylist == true)
            checkLibraryMutation(write("updatePlaylistTracks", created, batch, true))
            val reread = fixture.invoke("getPlaylistDetail", created, capability = "catalog@1") as JSONObject
            assertEquals(item, reread.getJSONArray("songs").getJSONObject(0).getString("id"))
            assertTrue(seen.containsAll(listOf("addToLibrary", "removeFromPlaylist", "removeFromLibrary", "addToPlaylist")))
            assertTrue((fixture.invoke("getLyrics", song, capability = "lyrics@1") as JSONObject).getString("lrc").contains("line"))
            checkCatalogPagination(fixture)
            auth("logout")
            auth("revoke", renewed)
            assertEquals("auth-required", assertThrows(PluginFailure::class.java) { fixture.invoke("searchSongs", "test", 1, 0) }.code)
        }
        access.close()
        store.prune("spotify", emptySet())
        assertFalse(directory.exists())
    }
}
