// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.app.Application
import androidx.compose.runtime.mutableLongStateOf
import androidx.media3.common.FlagSet
import androidx.media3.common.Player
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

/** Keep the real archive verifier, authorization, credential codec, file system,
 * rollback and generation gates. Inject failures at the isolated process boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 35, 36])
class PluginLifecycleTest {
    private class Engine : PluginEngine {
        val bridges = mutableMapOf<String, CodaBridge>()
        val stopped = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val restored = mutableListOf<JSONObject>()
        var fail = false
        var interrupted = false
        var onStart: (() -> Unit)? = null
        var login: ((String, String, JSONArray) -> Any?)? = null
        var lyricLookup: ((String, JSONArray) -> Any?)? = null
        var playlists: ((String, JSONArray) -> Any?)? = null
        var reports: LinkedBlockingQueue<Pair<String, JSONObject>>? = null
        var profile: ((JSONObject) -> JSONObject)? = null
        var refresh: (() -> JSONObject)? = null
        val checked = mutableListOf<JSONObject>()
        override fun running(key: String) = key in bridges
        override fun registration(key: String, source: String): JSONObject =
            JSONObject("""{"auth@1":{"restoreSession":true,"validate":true,"getMembership":true},"search@1":{"searchSongs":true}}""")
                .also { if (login != null) it.getJSONObject("auth@1")
                    .put("sendSmsCode", true).put("smsLogin", true).put("webLogin", true).put("cancelLogin", true)
                    .put("createQr", true).put("checkLogin", true).put("cancelQr", true) }
                .also { if (profile != null) it.getJSONObject("auth@1").put("getProfile", true) }
                .also { if (refresh != null) it.getJSONObject("auth@1").put("refreshSession", true) }
                .also { if (lyricLookup != null) it.put("lyrics@1", JSONObject().put("getLyrics", true)) }
                .also { if (reports != null) it.put("reports@1", JSONObject().put("reportPlayback", true).put("recentPlay", true)) }
                .also { if (playlists != null) it
                    .put("catalog@1", JSONObject().put("getPlaylistDetail", true))
                    .put("library@1", JSONObject().put("getLikedSongs", true).put("getUserPlaylists", true)) }
        override fun activate(key: String, manifest: JSONObject, directory: File, bridge: CodaBridge): JSONObject {
            onStart?.invoke()
            bridges[key] = bridge
            if (interrupted) throw InterruptedException()
            if (fail) {
                bridge.call("storage.set", JSONArray().put("schema").put("2")) { _, _ -> }
                bridge.call("secrets.set", JSONArray().put("session").put("bad")) { _, _ -> }
                throw PluginFailure("script", "拒绝启动")
            }
            val source = manifest.getJSONArray("sources").getJSONObject(0).getString("id")
            return JSONObject().put(source, registration(key, source))
        }
        override fun invoke(key: String, source: String, capability: String, member: String, args: JSONArray): Any? {
            if (capability == "reports@1") {
                requireNotNull(reports).add(member to args.getJSONObject(0))
                return null
            }
            if (capability == "search@1" || capability == "lyrics@1") return requireNotNull(lyricLookup)(member, args)
            if (capability == "catalog@1" || capability == "library@1") return requireNotNull(playlists)(member, args)
            if (member in setOf("sendSmsCode", "smsLogin", "webLogin", "cancelLogin", "createQr", "checkLogin", "cancelQr"))
                return requireNotNull(login)(key, member, args)
            val credentials = args.getJSONObject(0)
            return when (member) {
                "restoreSession" -> { restored.add(credentials); null }
                "refreshSession" -> refresh?.invoke()
                "getProfile" -> profile!!.invoke(credentials)
                "validate" -> { checked.add(credentials); "valid" }
                "getMembership" -> { checked.add(credentials); JSONObject().put("name", "会员") }
                else -> error("Unexpected member")
            }
        }
        override fun stop(key: String) {
            stopped.add(key)
            bridges.remove(key)?.cancel()
        }
    }

    private fun PluginLifecycle.stage(version: Int, id: String = "alpha", source: String = "qq", playlists: Boolean = false): StagedPlugin =
        (packages.inspect(archive(version, id, source, playlists).inputStream(), "local") as PluginImport.Bundle).staged

    private fun archive(version: Int, id: String, source: String, playlists: Boolean = false, lyrics: Boolean = false,
        reports: Boolean = false): ByteArray {
        val caps = JSONArray().put("auth@1").put("search@1")
        if (playlists) caps.put("catalog@1").put("library@1")
        if (lyrics) caps.put("lyrics@1")
        if (reports) caps.put("reports@1")
        val doc = """{"coda":1,"id":"$id","main":"index.js","name":"Unit","version":"1.0.$version",
         "permissions":["storage","secrets","net"],"hosts":["example.org"],"secrets":["session"],
         "android":{"services":[{"id":"sign","source":"$source","route":"http://example.org:8899/sign",
           "target":"https://example.org/search","protocol":"http-signature@1","endpoint":"https://plugin.example/offer"}]},
         "sources":[{"id":"$source","name":"Unit","requires":$caps}]}"""
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { stream ->
            for ((name, content) in mapOf("plugin.json" to doc, "index.js" to "exports.activate=()=>{}")) {
                stream.putNextEntry(ZipEntry(name))
                stream.write(content.toByteArray())
                stream.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun withStore(test: (PluginLifecycle, Engine, File) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val field = PluginCipher::class.java.getDeclaredField("cachedKey").apply { isAccessible = true }
        val prior = field.get(null)
        val engine = Engine()
        try {
            field.set(null, KeyGenerator.getInstance("AES").generateKey())
            val store = PluginLifecycle(MutableStateFlow(emptyList()), MutableStateFlow(emptyMap()), app, engine)
            store.load()
            test(store, engine, File(app.noBackupFilesDir, "coda-v1"))
        } finally {
            MusicProvider.publish(emptyMap())
            field.set(null, prior)
        }
    }

    private fun withRouter(store: PluginLifecycle, test: (PluginRouter) -> Unit) {
        val router = PluginRouter(store, RuntimeEnvironment.getApplication())
        val hub = PluginHub::class.java.getDeclaredField("app").apply { isAccessible = true }
        val gateway = PluginHub::class.java.getDeclaredField("router").apply { isAccessible = true }
        val oldHub = hub.get(null)
        val oldRouter = gateway.get(null)
        try {
            hub.set(null, store)
            gateway.set(null, router)
            test(router)
        } finally {
            hub.set(null, oldHub)
            gateway.set(null, oldRouter)
        }
    }

    private fun withReportingPlugin(
        test: (PluginLifecycle, ResolvedPlayback, LinkedBlockingQueue<Pair<String, JSONObject>>) -> Unit,
    ) = withStore { store, engine, _ ->
        val calls = LinkedBlockingQueue<Pair<String, JSONObject>>()
        engine.reports = calls
        val bytes = archive(1, "alpha", "netease", reports = true)
        val staged = (store.packages.inspect(bytes.inputStream(), "local") as PluginImport.Bundle).staged
        val grants = PluginHub.defaults(staged.manifest).withFeature("reports", true)
        store.install(staged, true, grants)
        val song = Track("702", "原曲", "歌手", duration = 90_000, sourceId = "netease", remoteId = "702")
        val stream = ResolvedPlayback(
            PlaybackOrigin(song, PlaybackAttempt.Custom, scriptId = "lx", customProvider = MusicProvider.QQ,
                matchedTrackId = "qq:other"),
            OfficialAudio(URI("https://cdn.example.org/full"), AudioQuality.Lossless,
                verification = AudioVerification.Verified, sourceId = "lx", sourceRevision = "lx-v1",
                sourcePlatform = "tx", matchedTrackId = "qq:other"),
        )
        withRouter(store) { test(store, stream, calls) }
    }

    @Test @Config(sdk = [35])
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun lxPlaybackReportsTheOriginalSongOnceThroughItsOwnPlugin() = withReportingPlugin { _, stream, calls ->
        val song = stream.origin.track
        val item = song.mediaItemFrom(0)
        var position = 0L
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "addListener", "removeListener" -> null
                "getCurrentMediaItem" -> item
                "getCurrentPosition" -> position
                "getDuration" -> song.duration
                "getPlaybackState" -> Player.STATE_READY
                "isPlaying" -> true
                else -> error(method.name)
            }
        } as Player
        val reporter = ScriptPlayReporter(player) { stream.playbackReport(player.duration) }
        val events = Player.Events(FlagSet.Builder().add(Player.EVENT_IS_PLAYING_CHANGED).build())
        try {
            reporter.onEvents(player, events)
            position = 27_000L
            reporter.onEvents(player, events)
        } finally {
            reporter.close()
        }
        fun next(member: String): JSONObject {
            val call = requireNotNull(calls.poll(5, TimeUnit.SECONDS))
            assertEquals(member, call.first)
            return call.second
        }
        val start = next("reportPlayback")
        assertEquals("start", start.getString("type"))
        assertEquals("lossless", start.getString("quality"))
        assertEquals("702", start.getJSONObject("song").getString("id"))
        assertEquals("702", next("recentPlay").getString("id"))
        val end = next("reportPlayback")
        assertEquals("end", end.getString("type"))
        assertEquals("702", end.getJSONObject("song").getString("id"))
        assertEquals(27.0, end.getDouble("progress"), 0.0)
    }

    @Test @Config(sdk = [35])
    fun lxPlaybackPreservesMediaChecksAndReportAuthorization() = withReportingPlugin { store, stream, _ ->
        val song = stream.origin.track
        val report = requireNotNull(stream.playbackReport(song.duration))
        assertEquals(MusicProvider.Netease, report.platform.provider)
        val sameSource = stream.copy(
            origin = stream.origin.copy(customProvider = MusicProvider.Netease, matchedTrackId = song.id),
            audio = stream.audio.copy(sourcePlatform = "wy", matchedTrackId = song.id),
        )
        assertTrue(report.matches(sameSource.playbackReport(song.duration)))
        assertNull(stream.playbackReport(30_000))
        assertNull(stream.copy(audio = stream.audio.copy(preview = true)).playbackReport(song.duration))
        assertNull(stream.copy(offline = true).playbackReport(song.duration))
        assertNull(stream.copy(origin = stream.origin.copy(local = true)).playbackReport(song.duration))
        assertNull(stream.copy(origin = PlaybackOrigin(song)).playbackReport(song.duration))
        assertNull(stream.copy(origin = stream.origin.copy(foreignTrack = song)).playbackReport(song.duration))

        fun media(provider: MusicProvider) = PluginMedia(provider, report.platform.revision, "https://cdn.example.org/full",
            { store.record("alpha").grants }, LxRequestCancellation())
        val official = ResolvedPlayback(PlaybackOrigin(song),
            OfficialAudio(URI("https://cdn.example.org/full"), AudioQuality.Standard, pluginMedia = media(MusicProvider.Netease)))
        assertTrue(report.matches(official.playbackReport(song.duration)))
        assertNull(official.copy(audio = official.audio.copy(pluginMedia = media(MusicProvider.QQ))).playbackReport(song.duration))

        store.change("alpha") { it.copy(grants = it.grants.withFeature("reports", false)) }
        assertNull(stream.playbackReport(song.duration))
        store.change("alpha") { it.copy(grants = it.grants.withFeature("reports", true)) }
        val renewed = requireNotNull(stream.playbackReport(song.duration))
        assertFalse(report.matches(renewed))
        assertNull(official.playbackReport(song.duration))
    }

    @Test @Config(sdk = [35])
    fun lyricLookupCanOnlySearchForTheTrackAndHonorsRevocation() = withStore { store, engine, _ ->
        val song = Track("100", "莫问归期", "蒋雪儿", "莫问归期", duration = 28_000)
        val calls = mutableListOf<String>()
        engine.lyricLookup = { member, args ->
            calls.add(member)
            when (member) {
                "searchSongs" -> {
                    assertEquals("莫问归期 蒋雪儿", args.getString(0))
                    assertEquals(20, args.getInt(1))
                    assertEquals(0, args.getInt(2))
                    JSONArray("""[{"id":"123","title":"莫问归期","artist":"蒋雪儿","durationMs":28000}]""")
                }
                "getLyrics" -> {
                    assertEquals("123", args.getJSONObject(0).getString("id"))
                    val lines = listOf("夜色", "歌声", "月亮", "天边", "歌声", "远方")
                    JSONObject().put("yrc", lines.mapIndexed { i, text ->
                        val at = 1000L + 5000 * i
                        "[$at,720]($at,250,0)${text.first()}(${at + 250},470,0)${text.last()}"
                    }.joinToString("\n"))
                }
                else -> error(member)
            }
        }
        val bytes = archive(1, "alpha", "qq", lyrics = true)
        val staged = (store.packages.inspect(bytes.inputStream(), "local") as PluginImport.Bundle).staged
        val grants = PluginHub.defaults(staged.manifest).withFeature("search", false)
        store.install(staged, true, grants)
        withRouter(store) { router ->
            val provider = MusicProvider.QQ
            val gateway = ProviderLyricGateway()
            val query = LyricMatchQuery.forTrack(song).first()
            val adapter = ScriptPlatformAdapter(provider)
            assertTrue(router.canMatchLyrics(provider))
            assertFalse(router.supports(provider, PlatformCapability.Search))
            assertFalse(PluginHub.allowed(provider, "automatic"))
            assertEquals("permission-denied", assertThrows(PluginFailure::class.java) {
                router.call(provider, "search@1", "searchSongs", JSONArray().put("任意搜索"), null)
            }.code)
            runBlocking {
                assertTrue(gateway.search(LyricSource.QQ, "任意搜索").isEmpty())
                val hit = LyricProviderSearch(gateway).find(song, LyricSource.QQ, native = false).single()
                assertEquals(song.title, hit.recording?.title)
                assertTrue(hit.fullyTimed)
            }
            assertEquals(listOf("searchSongs", "getLyrics"), calls)
            store.change("alpha") { it.copy(grants = grants.withFeature("lyrics", false).withFeature("search", true)) }
            assertTrue(router.supports(provider, PlatformCapability.Search))
            assertFalse(router.canMatchLyrics(provider))
            assertEquals("cancelled", assertThrows(PluginFailure::class.java) { adapter.lyricCandidates(query) }.code)
            assertEquals("permission-denied", assertThrows(PluginFailure::class.java) {
                ScriptPlatformAdapter(provider).lyricCandidates(query)
            }.code)
            assertEquals(2, calls.size)
        }
    }

    @Test @Config(sdk = [35])
    fun tvPlaylistReadCanRetryTheSamePluginHandleAfterFailure() = withStore { store, engine, _ ->
        var attempts = 0
        engine.playlists = { member, args ->
            when (member) {
                "getUserPlaylists" -> JSONArray("""[{"id":"0009","title":"测试歌单","data":{"slot":"my-list"}}]""")
                "getPlaylistDetail" -> {
                    val requested = args.getJSONObject(0)
                    assertEquals("0009", requested.getString("id"))
                    assertEquals("my-list", requested.getJSONObject("data").getString("slot"))
                    if (++attempts == 1) throw PluginFailure("timeout", "unavailable")
                    JSONObject("""{"songs":[{"id":"11","title":"测试曲目","artist":"测试歌手"}]}""")
                }
                else -> error(member)
            }
        }
        val staged = store.stage(1, source = "demo", playlists = true)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        val provider = MusicProvider.of("demo")
        PluginIdentities(store).save(provider, JSONObject().put("userid", "42"), JSONObject().put("userId", "42"), true, null)
        withRouter(store) {
            val entry = ScriptPlatformAdapter(provider).library(CatalogKind.Playlists).first { it.title == "测试歌单" }
            val req = JSONObject().put("type", "collection").put("entry", TvConnectCatalog.entryToWireJson(entry))
            fun read() = TvConnectCatalog.resolveCollection(RuntimeEnvironment.getApplication(), null, req)
            val failed = read()
            assertFalse(failed.getBoolean("ok"))
            assertTrue(failed.has("error"))
            val result = read()
            assertTrue(result.getBoolean("ok"))
            assertEquals("测试曲目", result.getJSONArray("tracks").getJSONObject(0).getString("title"))
        }
    }

    @Test @Config(sdk = [35])
    fun playlistDetailsUseTheSelectedHandleAndOnlySyntheticLikesUseTheAccountIndex() = withStore { store, engine, _ ->
        val card = JSONObject("""{"id":"09","title":"Favorites","isLiked":true,"ownerId":"42","trackCount":856,"data":{"key":"original"}}""")
        val order = listOf("37", "9", "37") + (1000 downTo 152).map(Int::toString)
        var shelves = JSONArray().put(card)
        var failDetails = false
        val calls = mutableListOf<String>()
        engine.playlists = { member, args ->
            calls.add(member)
            when (member) {
                "getUserPlaylists" -> shelves
                "getPlaylistDetail" -> {
                    assertEquals(1, args.length())
                    assertEquals("09", args.getJSONObject(0).getString("id"))
                    assertEquals("original", args.getJSONObject(0).getJSONObject("data").getString("key"))
                    if (failDetails) throw PluginFailure("timeout", "unavailable")
                    JSONObject("""{"playlist":{"id":"09","title":"歌单详情","trackCount":852}}""")
                        .put("songs", JSONArray(order.map { JSONObject().put("id", it) }))
                }
                "getLikedSongs" -> {
                    assertEquals(0, args.length())
                    JSONArray("""[{"id":"17"},{"id":"23"}]""")
                }
                else -> error(member)
            }
        }
        val staged = store.stage(1, source = "demo", playlists = true)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        val provider = MusicProvider.of("demo")
        PluginIdentities(store).save(provider, JSONObject().put("userid", "42"), JSONObject().put("userId", "42"), true, null)
        withRouter(store) {
            val adapter = ScriptPlatformAdapter(provider)
            fun shelf() = adapter.library(CatalogKind.Playlists).single()
            val real = shelf()
            assertTrue(real.likedList)
            val details = adapter.details(real)
            assertEquals("歌单详情", details.title)
            assertEquals(852, details.confirmedTrackCount)
            assertEquals(true, details.tracksComplete)
            assertEquals(order, details.tracks.map { it.remoteId })
            failDetails = true
            assertThrows(PluginFailure::class.java) { adapter.details(real) }
            shelves = JSONArray()
            val synthetic = shelf()
            assertTrue(synthetic.syntheticLikes)
            assertEquals(listOf("17", "23"), adapter.details(synthetic).tracks.map { it.remoteId })
            assertEquals(listOf("getUserPlaylists", "getPlaylistDetail", "getPlaylistDetail",
                "getUserPlaylists", "getLikedSongs"), calls)
        }
    }

    @Test @Config(sdk = [35])
    fun loginFormKeepsChallengeAcrossRetriesAndCancelsBeforeReleasingTheSession() = withStore { store, engine, _ ->
        val calls = mutableListOf<Pair<String, String>>()
        engine.login = { key, member, args ->
            calls.add(key to member)
            when (member) {
                "createQr" -> JSONObject().put("key", "challenge").put("url", "https://example.org/")
                "checkLogin" -> JSONObject().put("status", "expired")
                "cancelQr" -> { assertEquals("challenge", args.getString(0)); null }
                "webLogin" -> throw PluginFailure("cancelled", "dismissed")
                "smsLogin" -> {
                    if (args.getJSONObject(0).getString("code") != "4321") throw PluginFailure("invalid-code", "retry")
                    JSONObject("""{"credentials":{"userid":"42","token":"sample"},"nickname":"Alice"}""")
                }
                "cancelLogin" -> { assertTrue(engine.running(key)); null }
                else -> null // SDK permits void sendSmsCode
            }
        }
        val staged = store.stage(1, source = "demo")
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        withRouter(store) { router ->
            val provider = MusicProvider.of("demo")
            val adapter = ScriptPlatformAdapter(provider)
            runBlocking {
                suspend fun PluginLoginForm.await(stage: LoginStage) = withTimeout(5_000) {
                    while (this@await.stage != stage) delay(5)
                }
                val sms = PluginLoginForm(false, mutableLongStateOf(0))
                val runner = launch { sms.run(adapter) { error("unexpected save") } }
                sms.number(number = "12345678901")
                sms.submit(false)
                sms.await(LoginStage.Waiting)
                assertTrue(sms.seconds in 59..60)
                sms.enter("1234")
                sms.submit(true)
                sms.await(LoginStage.Failed)
                assertEquals(LoginReason.WrongCode, sms.problem?.reason)
                runner.cancelAndJoin()
                assertEquals(listOf("sendSmsCode", "smsLogin", "cancelLogin"), calls.map { it.second })
                val abandoned = calls.map { it.first }.distinct().single()
                assertFalse(engine.running(abandoned))
                val web = PluginLoginForm(true, mutableLongStateOf(0))
                val browser = launch { web.run(adapter) { error("unexpected save") } }
                web.submit(true)
                web.await(LoginStage.Input)
                browser.cancelAndJoin()
                assertNull(web.problem)
                assertEquals(listOf("webLogin", "cancelLogin"), calls.takeLast(2).map { it.second })
                val dismissed = calls.takeLast(2).map { it.first }.distinct().single()
                assertNotEquals(abandoned, dismissed)
                assertFalse(engine.running(dismissed))
                val expired = runCatching {
                    ScriptAccounts(adapter).scan(null, AccountLoginForeground(initiallyActive = true)) {}
                }
                assertTrue(expired.exceptionOrNull() is LoginQrExpired)
                assertEquals(listOf("createQr", "checkLogin", "cancelQr"), calls.takeLast(3).map { it.second })
                assertFalse(engine.running(calls.last().first))
                ScriptAccounts(adapter).withLogin {
                    sendCode("12345678901", "86")
                    val first = calls.last().first
                    sendCode("12345678901", "86")
                    assertEquals(first, calls.last().first)
                    val mismatched = runCatching { sms("51234567", "852", "4321") }.exceptionOrNull()
                    assertEquals(LoginReason.SessionLost, (mismatched as LoginIssue).reason)
                    sendCode("51234567", "852")
                    assertEquals(listOf("sendSmsCode", "sendSmsCode", "cancelLogin", "sendSmsCode"),
                        calls.takeLast(4).map { it.second })
                    assertNotEquals(first, calls.last().first)
                    assertFalse(engine.running(first))
                }
                val retry = PluginLoginForm(false, mutableLongStateOf(0))
                val success = launch {
                    retry.run(adapter) {
                        PluginIdentities(store).save(provider, it.credentials, it.profile, true, it.revision)
                    }
                }
                retry.number(number = "12345678901")
                retry.submit(false)
                retry.await(LoginStage.Waiting)
                retry.enter("4321")
                retry.submit(true)
                retry.await(LoginStage.Success)
                success.join()
                assertFalse(retry.canSend)
                assertFalse(retry.canSubmit)
                assertEquals("", retry.phone)
                assertEquals("", retry.code)
                retry.submit(false)
                assertEquals(LoginStage.Success, retry.stage)
                assertEquals(listOf("sendSmsCode", "smsLogin"), calls.takeLast(2).map { it.second })
                assertEquals(1, calls.takeLast(2).map { it.first }.distinct().size)
                assertEquals("42", router.session(provider).account)
                assertEquals("sample", engine.restored.single().getString("token"))
            }
        }
    }

    @Test @Config(sdk = [35])
    fun cleanupCannotRestartADeadRuntimeOrRunTwice() = withStore { store, engine, _ ->
        val calls = mutableListOf<String>()
        engine.login = { _, member, _ -> calls.add(member); null }
        val staged = store.stage(1, source = "demo")
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        val record = store.record("alpha")
        val router = PluginRouter(store, RuntimeEnvironment.getApplication())
        val provider = MusicProvider.of("demo")
        fun call(member: String) = router.call(provider, "auth@1", member, JSONArray(), null)
        val baseline = engine.bridges.keys.toSet()
        assertNull(call("cancelLogin"))
        assertEquals(baseline, engine.bridges.keys)
        val challenge = router.session(provider, login = true)
        call("cancelLogin")
        call("cancelLogin")
        assertEquals(listOf("cancelLogin"), calls)
        store.sessions.finishLogin(record, "demo")
        challenge.stop()
        assertEquals(1, engine.stopped.count { it == challenge.key })
        assertNull(call("cancelLogin"))
        assertEquals(baseline, engine.bridges.keys)
        val lost = router.session(provider, login = true)
        engine.stop(lost.key)
        assertNull(call("cancelLogin"))
        assertEquals("login-session-expired", assertThrows(PluginFailure::class.java) { call("smsLogin") }.code)
        assertEquals(baseline, engine.bridges.keys)
        assertEquals(listOf("cancelLogin"), calls)
        store.sessions.finishLogin(record, "demo")
    }

    @Test @Config(sdk = [35])
    fun syncedLoginVerifiesInIsolationAndDoesNotSelectAnotherProfile() = withStore { store, engine, _ ->
        val identities = PluginIdentities(store)
        val sync = SyncedAccounts(store, identities.transfer)
        val source = "demo"
        val provider = MusicProvider.of(source)
        val incoming = PluginLogin(source, "2", "New", null, PluginSecret("""{"userid":"2","session":"sample"}"""))
        assertEquals(SyncApply.Later, sync.apply(incoming))
        assertTrue(engine.checked.isEmpty())
        val staged = store.stage(1, source = source)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        identities.save(provider, JSONObject().put("session", "local"),
            JSONObject().put("userId", "1").put("nickname", "First"), true, null)
        val initial = store.record("alpha")
        val live = store.sessions.get(initial, source, false) { store.current(initial) }

        engine.profile = { JSONObject().put("userId", "wrong") }
        assertEquals(SyncApply.Rejected, sync.apply(incoming))
        assertNull(store.record("alpha").login(source, "2"))
        engine.profile = { JSONObject().put("userId", it.getString("userid")) }
        assertEquals(SyncApply.Applied, sync.apply(incoming))
        live.access.check()
        assertEquals("1", store.record("alpha").active(source))
        assertEquals(setOf("demo:1", "demo:2"), sync.items().keys)

        val renewal = incoming.copy(account = "1", credentials = PluginSecret("""{"userid":"1","session":"new"}"""))
        assertEquals(SyncApply.Applied, sync.apply(renewal))
        assertEquals("1", store.record("alpha").active(source))
        assertEquals("new", sync.items().getValue("demo:1").getJSONObject("credentials").getString("session"))
        assertEquals(SyncApply.Applied, sync.remove("demo:2"))
        assertEquals("1", store.record("alpha").active(source))
        assertEquals(SyncApply.Applied, sync.remove("demo:1"))
        assertNull(store.record("alpha").active(source))
        assertTrue(sync.items().isEmpty())
    }

    @Test fun originalLoginTransferKeepsLiveSessionAndSkipsUnownedSources() = withStore { store, engine, _ ->
        val source = "test.dynamic"
        val staged = store.stage(1, source = source)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        val provider = MusicProvider.of(source)
        PluginIdentities(store).save(provider, JSONObject().put("session", "live").put("count", 7)
            .put("device_binding_key", "private").put("signerToken", "private"),
            JSONObject().put("userId", "77"), true, null)
        val active = store.record("alpha")
        val live = store.sessions.get(active, source, false) { store.current(active) }
        val transfer = AccountTransfer(store) { listOf(store.record("alpha")) }
        val directory = System.getenv("CODA_LOGIN_FIXTURE")?.let(::File)
        val text = directory?.resolve("swift.json")?.readText() ?: LoginTransfer.encode(listOf(
            PluginLogin(source, "77", "A", null, PluginSecret("""{"session":"fixture"}""")),
            PluginLogin(source, "88", "B", null, PluginSecret("""{"session":"fixture"}""")),
            PluginLogin("other", "99", "C", null, PluginSecret("""{"session":"fixture"}"""))))
        val decoded = LoginTransfer.decode(text)
        if (directory != null) directory.resolve("android.json").writeText(LoginTransfer.encode(decoded))
        val result = transfer.import(text)
        assertTrue(result, result.contains("已导入 1") && result.contains("other"))
        assertEquals("88", engine.checked.last().getString("userid"))
        assertEquals("77", store.record("alpha").active(source))
        assertEquals(2, store.record("alpha").logins.size)
        live.access.check()
        assertEquals("live", live.access.credentials["session"])
        val exported = transfer.export().text
        assertFalse(exported.contains("private"))
        directory?.resolve("android-accounts.json")?.writeText(exported)
        val data = LoginTransfer.decode(exported)
        assertEquals("7", JSONObject(data.first().credentials.value).getString("count"))
        assertEquals("fixture", JSONObject(data.last().credentials.value).getString("session"))
        assertThrows(Exception::class.java) { transfer.import(text.replace("test.dynamic:88", "other:88")) }
        assertThrows(Exception::class.java) { transfer.import(text.replace("coda-login", "unknown")) }
        assertThrows(Exception::class.java) { transfer.import(LoginTransfer.encode(listOf(decoded[0], decoded[0]))) }
        live.access.check()
    }

    @Test @Config(sdk = [35])
    fun staleCdnUpdateKeepsTheEnabledInstallationUntilAnApprovedRetry() = withStore { store, _, base ->
        val address = "https://example.org/catalog.json"
        val url = "https://example.org/alpha.codaplugin"
        val old = archive(1, "alpha", "demo")
        val next = archive(2, "alpha", "demo")
        val entry = PluginIndexEntry("alpha", "Unit", "1.0.2", null, null, url, Hashing.sha256Hex(next), address)
        val catalog = PluginIndex(address, "Catalog", listOf(entry), 1L)
        var published = false
        val packages = PluginPackages(base) { request, fresh ->
            when {
                request == address -> catalog.json().toString().byteInputStream()
                published && fresh -> next.inputStream()
                else -> old.inputStream()
            }
        }
        packages.subscribe(catalog)
        val initial = packages.stage(entry.copy(version = "1.0.1", sha256 = Hashing.sha256Hex(old)))
        store.install(initial, true, PluginHub.defaults(initial.manifest))
        val installed = store.record("alpha")
        runBlocking {
            for (ready in listOf(false, true)) {
                published = ready
                val queue = PluginInstallQueue({}, {}, store::installReviewed, { packages }) { review ->
                    assertTrue(ready)
                    assertEquals(installed, review.items.single().previous)
                    assertEquals(installed, store.record("alpha"))
                    assertNull(review.issue)
                    review.confirm()
                    review.result.await()
                }
                try {
                    queue.fetch(listOf(entry))
                    queue.submit(store.snapshot())
                    assertEquals(if (ready) PluginOutcome.OK else PluginOutcome.Failed, queue.outcome)
                } finally { queue.release() }
                val current = store.record("alpha")
                assertTrue(current.enabled)
                assertEquals(if (ready) "1.0.2" else "1.0.1", current.manifest.version)
                assertEquals(address, current.indexUrl)
                assertTrue(File(base, "staging").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test @Config(sdk = [35])
    fun sixPublishedPackagesSurviveCatalogReviewAndCommitOnce() {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        org.junit.Assume.assumeNotNull(path)
        val catalog = File(path!!)
        withStore { store, _, base ->
            val address = "https://example.org/catalog.json"
            val packages = PluginPackages(base) { url, _ ->
                if (url == address) catalog.inputStream()
                else File(catalog.parentFile, "plugins/" + url.substringAfterLast('/')).inputStream()
            }
            kotlinx.coroutines.runBlocking {
                var reviews = 0
                val reports = mutableListOf<String>()
                val queue = PluginInstallQueue({}, { reports.add(it) }, store::installReviewed, { packages }) { batch ->
                    reviews++
                    assertEquals(6, batch.items.size)
                    assertTrue(batch.items.all { it.staged.directory.isDirectory })
                    assertTrue(store.snapshot().isEmpty())
                    assertNull(batch.issue)
                    batch.confirm()
                    batch.result.await()
                }
                try {
                    val catalogItem = queue.readImport { packages.inspectUrl(address) } as PluginImport.Subscription
                    packages.subscribe(catalogItem.index)
                    queue.fetch(catalogItem.index.entries)
                    queue.submit(store.snapshot())
                } finally { queue.release() }
                assertEquals(reports.toString(), 1, reviews)
                assertEquals(reports.toString(), 6, store.snapshot().size)
                assertTrue(store.snapshot().all { it.enabled && it.indexUrl == address && it.services.isEmpty() })
                assertEquals(6, PluginPersistence(base, PluginCipher()).load().size)
                val item = packages.indexes().single().entries.first()
                store.uninstall(item.id)
                for (fromFile in listOf(false, true)) {
                    val single = PluginInstallQueue({}, {}, store::installReviewed, { packages }) { batch ->
                        assertEquals(item.id, batch.items.single().manifest.id)
                        batch.confirm()
                        batch.result.await()
                    }
                    try {
                        single.readImport {
                            if (fromFile) {
                                val file = File(catalog.parentFile, "plugins/" + item.url.substringAfterLast('/'))
                                file.inputStream().use { packages.inspect(it, file.name) }
                            } else packages.inspectUrl(item.url)
                        }
                        single.submit(store.snapshot())
                        assertTrue(store.record(item.id).enabled)
                    } finally { single.release() }
                    store.uninstall(item.id)
                }
                assertTrue(File(base, "staging").listFiles().orEmpty().isEmpty())
            }
        }
    }

    @Test fun optionalSpotifyArchiveLifecycle() {
        val path = System.getenv("CODA_SPOTIFY_PACKAGE")
        org.junit.Assume.assumeNotNull(path)
        withStore { store, engine, base ->
            val file = File(path!!)
            val bundle = (store.packages.inspect(file.inputStream(), file.name) as PluginImport.Bundle).staged
            store.install(bundle, false, PluginHub.defaults(bundle.manifest))
            assertNull(store.owner("spotify"))
            store.enable("spotify", true)
            assertEquals("spotify", store.owner("spotify")?.id)
            // The engine is a fixture here. Exercise real encrypted persistence and session selection.
            val provider = MusicProvider.of("spotify")
            val credentials = mapOf("userid" to "tester", "grant" to "fixture", "refresh_token" to "first")
            PluginIdentities(store).save(provider, JSONObject(credentials), JSONObject().put("userId", "tester"), true, null)
            val saved = PluginPersistence(base, PluginCipher()).load().single()
            assertEquals("tester", saved.active("spotify"))
            val current = store.record("spotify")
            val session = store.sessions.get(current, "spotify", false) { store.current(current) }
            assertEquals(credentials, engine.restored.last().pluginStringMap())
            val rotated = credentials + ("refresh_token" to "renewed")
            engine.refresh = { JSONObject().put("credentials", JSONObject(rotated)) }
            assertNotNull(session.refresh())
            assertEquals(rotated, store.sessions.exportCredentials(saved, saved.logins.single()))
            store.enable("spotify", false)
            store.uninstall("spotify")
            assertNull(store.owner("spotify"))
        }
    }

    @Test fun disablingKeepsDataAndIndependentSources() = withStore { store, engine, base ->
        val qq = store.stage(1)
        store.install(qq, true, PluginHub.defaults(qq.manifest))
        PluginIdentities(store).save(MusicProvider.QQ, JSONObject().put("token", "fixture"),
            JSONObject().put("userId", "123"), true, null)
        val before = store.record("alpha")
        val live = store.sessions.get(before, "qq", false) { store.current(before) }.host
        live.call("storage.set", JSONArray().put("schema").put("1")) { _, _ -> }
        val extra = store.stage(1, "extra", "other")
        store.install(extra, true, PluginHub.defaults(extra.manifest))
        val health = store.sessions.health(before)
        // A host rejection handled by JS is diagnostic only and must not change ownership.
        assertThrows(PluginFailure::class.java) {
            live.callAsync("search@1", "searchSongs", "net.fetch", JSONArray().put(
                JSONObject().put("url", "https://other.invalid/?token=private").put("method", "GET"))) { _, _ -> }
        }
        assertEquals(1, health.state.value.events.size)
        assertTrue(health.state.value.problems.isEmpty())
        assertFalse(health.state.value.toString().contains("private"))
        assertEquals("alpha", store.owner("qq")?.id)
        store.enable("alpha", false)
        assertFalse(store.current(before))
        assertNull(store.owner("qq"))
        assertEquals("extra", store.owner("other")?.id)
        assertThrows(PluginFailure::class.java) { live.call("storage.get", JSONArray().put("schema")) { _, _ -> } }
        val retained = PluginPersistence(base, PluginCipher()).load().single { it.id == "alpha" }
        assertEquals(before.dataId, retained.dataId)
        assertEquals("123", retained.active("qq"))
        store.enable("alpha", true)
        val current = store.record("alpha")
        assertTrue(store.sessions.health(current).state.value.events.isEmpty())
        val session = store.sessions.get(current, "qq", false) { store.current(current) }
        assertEquals(1, session.host.call("storage.get", JSONArray().put("schema")) { _, _ -> })
        store.enable("alpha", false)
        assertNull(store.owner("qq"))
        assertEquals("extra", store.owner("other")?.id)
    }

    @Test fun takeoverCannotUseStaleConsentOrReceiveTheOtherPluginsAccount() = withStore { store, _, _ ->
        val first = store.stage(1)
        store.install(first, true, PluginHub.defaults(first.manifest))
        PluginIdentities(store).save(MusicProvider.QQ, JSONObject().put("token", "fixture"),
            JSONObject().put("userId", "123"), true, null)
        val other = store.stage(1, "other")
        store.install(other, false, PluginHub.defaults(other.manifest))
        val pending = store.record("other")
        assertThrows(IllegalStateException::class.java) { store.enableReviewed(pending, pending.grants, emptyMap()) }
        assertEquals("123", store.owner("qq")?.active("qq"))
        val owners = pending.modes.activeOwners(listOf(store.record("alpha")))
        store.enableReviewed(pending, pending.grants, owners)
        val displaced = store.record("alpha")
        assertNull(store.owner("qq")?.active("qq"))
        assertNotNull(displaced.login("qq", "123"))
        assertFalse(displaced.enabled)
        val upgrade = PreparedPlugin(store.stage(2), listOf(displaced, store.record("other")))
        assertEquals("other", upgrade.takeover["qq"])
        store.installReviewed(PluginApproval(upgrade, true, PluginHub.defaults(upgrade.manifest)))
        assertEquals("alpha", store.owner("qq")?.id)
        assertNull(store.owner("qq")?.active("qq"))
        assertNotNull(store.owner("qq")?.login("qq", "123"))
    }

    @Test fun failedActivationLeavesOldStorageCredentialsAndOwnerIntact() = withStore { store, engine, base ->
        val first = store.stage(1)
        val grants = PluginHub.defaults(first.manifest)
        store.install(first, true, grants)
        val live = engine.bridges.values.single()
        live.call("storage.set", JSONArray().put("schema").put("1")) { _, _ -> }
        live.call("secrets.set", JSONArray().put("session").put("secret-A")) { _, _ -> }
        val old = store.record("alpha")
        assertFalse(base.walkTopDown().filter(File::isFile).any { it.readText().contains("secret-A") })
        engine.fail = true
        assertThrows(PluginFailure::class.java) { store.install(store.stage(2), true, grants) }
        assertEquals(old.digest, store.owner("qq")?.digest)
        assertSame(live, engine.bridges.values.single())
        assertEquals(1, live.call("storage.get", JSONArray().put("schema")) { _, _ -> })
        assertEquals("secret-A", live.call("secrets.get", JSONArray().put("session")) { _, _ -> })
        store.install(store.stage(3), false, grants)
        val staged = store.record("alpha")
        engine.interrupted = true
        assertThrows(InterruptedException::class.java) { store.enable("alpha", true) }
        assertEquals(staged.digest, store.record("alpha").digest)
        assertTrue(engine.bridges.isEmpty())
        engine.interrupted = false
        assertThrows(PluginFailure::class.java) { store.enable("alpha", true) }
        engine.fail = false
        val restored = store.owner("qq")!!
        assertEquals(old.digest, restored.digest)
        val session = store.sessions.get(restored, "qq", false) { store.current(restored) }
        assertEquals("secret-A", session.host.call("secrets.get", JSONArray().put("session")) { _, _ -> })
        assertEquals(old.digest, PluginPersistence(base, PluginCipher()).load().single().digest)
        store.uninstall("alpha")
        assertEquals(0, base.resolve("state").list().orEmpty().size)
        assertTrue(PluginPersistence(base, PluginCipher()).load().isEmpty())
    }

    @Test fun suggestedEndpointRequiresExactConsentAndNeverOverridesSavedChoices() = withStore { store, _, base ->
        val stage = store.stage(1, source = "radio")
        store.install(stage, true, PluginHub.defaults(stage.manifest))
        fun current() = store.record("alpha")
        val spec = current().manifest.services.single()
        fun suggestions(url: String) = PluginServices(store, SigningRecommendations(JSONArray("""
            [{"protocol":"http-signature@1","target":"https://example.org/search","endpoint":"$url"}]
        """)))
        val preferred = "https://host.example/sign"
        val services = suggestions(preferred)
        val before = current()
        val proposed = requireNotNull(services.selection(before, spec))
        assertEquals(preferred, proposed.endpoint)
        assertFalse(proposed.anonymous)
        assertTrue(proposed.accounts.isEmpty())
        assertTrue(current().services.isEmpty())
        assertNull(PluginServices(store).selection(before, spec))
        val access = store.sessions.get(before, spec.source, false) { store.current(before) }.access
        assertThrows(PluginFailure::class.java) { access.service(spec, false) }
        services.review(before, spec, proposed.endpoint, null, false, true, emptySet())
        assertThrows(IllegalStateException::class.java) {
            services.review(before, spec, spec.preset!!, null, false, true, emptySet())
        }
        assertThrows(PluginFailure::class.java) { access.check() }
        val stored = PluginPersistence(base, PluginCipher()).load().single()
        val pinned = requireNotNull(suggestions("https://new.example/sign").selection(stored, spec))
        assertEquals(preferred, pinned.endpoint)
        assertTrue(pinned.anonymous)
        assertNull(pinned.token)
        assertTrue(pinned.accounts.isEmpty())

        services.review(current(), spec, "https://personal.example/path", "private", false, true, emptySet())
        assertEquals("https://personal.example/path", services.selection(current(), spec)?.endpoint)
        services.review(current(), spec, "https://personal.example/path", null, true, false, emptySet())
        assertNull(current().services["sign"]?.token)
        assertFalse(current().services["sign"]!!.anonymous)
        services.review(current(), spec, preferred, null, false, false, emptySet())
        assertEquals(proposed, services.selection(current(), spec))
        services.remove(current(), spec)
        assertTrue(current().services.isEmpty())
        assertEquals(proposed, services.selection(current(), spec))
    }

    @Test fun signerConfigurationCannotCrossPublisherOrUninstallBoundaries() = withStore { store, _, base ->
        val staged = store.stage(1)
        val grants = PluginHub.defaults(staged.manifest)
        store.install(staged, true, grants)
        val services = PluginServices(store)
        fun current() = store.record("alpha")
        val spec = current().manifest.services.single()
        fun configure() = services.review(current(), spec, "https://gate.example/sign",
            "bEaReR fixture-only", false, true, emptySet())
        configure()
        val before = current()
        store.install(store.stage(1), true, grants)
        val saved = PluginPersistence(base, PluginCipher()).load().single()
        assertEquals("fixture-only", saved.services.getValue(spec.id).token?.value)
        assertEquals(before.installation, saved.installation)
        store.install(store.stage(1).copy(origin = "other"), true, grants)
        assertTrue(current().services.isEmpty())
        assertFalse(store.current(before))
        configure()
        val reviewed = current()
        store.uninstall("alpha")
        store.install(store.stage(1).copy(origin = "other"), true, grants)
        assertNotEquals(reviewed.installation, current().installation)
        assertTrue(current().services.isEmpty())
        assertThrows(IllegalStateException::class.java) {
            services.review(reviewed, spec, "https://gate.example/sign", null, false, true, emptySet())
        }
    }

    @Test fun sameScopePreservesOnlyReviewedServicesAndNeverAutoActivatesProfiles() = withStore { store, engine, base ->
        val first = store.stage(1)
        val grants = PluginHub.defaults(first.manifest)
        store.install(first, true, grants)
        val identity = PluginIdentities(store)
        val services = PluginServices(store)
        val provider = MusicProvider.QQ
        fun current() = store.record("alpha")
        fun login(id: String) = identity.save(provider, JSONObject().put("cookie", "sessionid=$id"),
            JSONObject().put("userId", id), true, null)
        val spec = current().manifest.services.single()
        login("A")
        val before = current()
        val stale = store.sessions.get(before, "qq", false) { store.current(before) }.access
        assertThrows(PluginFailure::class.java) { stale.service(spec, false) }
        val endpoint = "https://sign.example/s"
        services.review(before, spec, endpoint, "Bearer fixture-only", false, true, setOf("A"))
        assertThrows(PluginFailure::class.java) { stale.check() }
        assertThrows(IllegalStateException::class.java) {
            services.review(before, spec, endpoint, null, false, true, emptySet())
        }
        val saved = PluginPersistence(base, PluginCipher()).load().single()
        assertEquals(setOf("A"), saved.services["sign"]?.accounts)
        val legacy = saved.encodeRecord()
        legacy.getJSONArray("services").getJSONObject(0).apply { remove("accounts"); put("account", "A") }
        assertEquals(setOf("A"), decodePluginRecord(legacy).services["sign"]?.accounts)
        assertTrue(saved.services["sign"]!!.anonymous)
        assertFalse(base.walkTopDown().filter(File::isFile).any { it.readText().contains("fixture-only") })
        login("B")
        val b = current()
        assertEquals("signer-account", assertThrows(PluginFailure::class.java) {
            store.sessions.get(b, "qq", false) { store.current(b) }.access.service(spec, true)
        }.code)
        services.review(b, spec, endpoint, null, false, true, setOf("A", "B"))
        login("A")
        identity.select(provider, "B")
        assertEquals(setOf("A", "B"), current().services["sign"]?.accounts)
        val r = current()
        val active = store.sessions.get(r, "qq", false) { store.current(r) }.access
        assertEquals("fixture-only", active.service(spec, true).token?.value)
        services.review(r, spec, endpoint, null, false, true, setOf("A", "B"))
        assertEquals(r.revision, current().revision)
        assertTrue(active.service(spec, false).anonymous)
        val replacement = "https://replacement.example/path"
        services.review(current(), spec, replacement, null, false, false, emptySet())
        assertNull(current().services["sign"]?.token)
        assertThrows(PluginFailure::class.java) { active.service(spec, true) }
        assertFalse(current().services["sign"]!!.anonymous)
        assertTrue(current().services["sign"]!!.accounts.isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            services.review(current(), spec, replacement, null, false, true, setOf("A"))
        }
        services.review(current(), spec, replacement, null, false, false, setOf("B"))
        identity.grant(current(), grants.copy(permissions = grants.permissions - "net"))
        assertTrue(current().services["sign"]!!.accounts.isEmpty())
        identity.grant(current(), grants)
        services.review(current(), spec, replacement, "secret", false, true, setOf("B"))
        val count = engine.restored.size
        store.install(store.stage(2), true, grants)
        assertEquals(count, engine.restored.size)
        assertNull(current().active("qq"))
        assertEquals(setOf("A", "B"), identity.profiles(current()).map { it.id }.toSet())
        val retained = current().services.getValue("sign")
        assertEquals("secret", retained.token?.value)
        assertTrue(retained.anonymous)
        assertEquals(setOf("B"), retained.accounts)
        assertEquals(current().digest, retained.digest)
        identity.select(provider, "A")
        identity.remove(provider, "B")
        assertTrue(current().services.getValue("sign").accounts.isEmpty())
        assertEquals("sessionid=A", store.sessions.credentials(current(), "qq", "A")["cookie"])
        assertThrows(PluginFailure::class.java) { store.sessions.credentials(current(), "qq", "B") }
        services.remove(current(), spec)
        assertTrue(current().services.isEmpty())
    }

    @Test fun neteaseRestoresOnlyTheSelectedAccountAndDiscardsQrState() = withStore { store, engine, _ ->
        val credentials = mapOf("MUSIC_U" to "test-token", "__csrf" to "test-csrf")
        val staged = store.stage(1, source = "netease")
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        PluginIdentities(store).save(MusicProvider.Netease, JSONObject(credentials),
            JSONObject().put("userId", "42"), true, null)
        val record = store.record("alpha")
        val expected = credentials + ("userid" to "42")
        val router = PluginRouter(store, RuntimeEnvironment.getApplication())
        val main = router.session(MusicProvider.Netease)
        assertEquals(expected, engine.restored.single().pluginStringMap())
        main.access.writeCookies(JSONArray().put("persisted"))
        val qr = router.session(MusicProvider.Netease, true)
        assertTrue(qr.access.credentials.isEmpty())
        assertEquals(0, qr.access.readCookies().length())
        qr.access.writeCookies(JSONArray().put("temporary"))
        qr.access.stored("secrets.set", JSONArray().put("session").put("temporary"))
        store.sessions.finishLogin(record, "netease")
        assertThrows(PluginFailure::class.java) { qr.access.readCookies() }
        val second = router.session(MusicProvider.Netease, true)
        assertEquals(0, second.access.readCookies().length())
        assertEquals(JSONObject.NULL, second.access.stored("secrets.get", JSONArray().put("session")))
        assertEquals("persisted", main.access.readCookies().getString(0))
        assertEquals(1, engine.restored.size)
        store.clear("alpha")
        val next = router.session(MusicProvider.Netease)
        assertEquals("persisted", next.access.readCookies().getString(0))
        assertEquals(expected, engine.restored.last().pluginStringMap())
    }

    @Test fun restoredProfilesAreRepairedWithoutReplacingSessionsOrCrossingAccounts() = withStore { store, engine, _ ->
        val source = "dynamic"
        val provider = MusicProvider.of(source)
        fun profile(id: String, name: String, url: String? = null) = JSONObject()
            .put("userId", id).put("nickname", name).put("avatarUrl", url)
        val avatar = "https://example.org/a.jpg"
        engine.profile = { credentials ->
            assertEquals("active", credentials.getString("session"))
            profile("A", "Real", avatar)
        }
        val pkg = store.stage(1, source = source)
        store.install(pkg, true, PluginHub.defaults(pkg.manifest))
        val identity = PluginIdentities(store)
        fun record() = store.record("alpha")
        fun active() = identity.profiles(record()).single { it.active }
        val credentials = JSONObject().put("session", "active")
        identity.save(provider, credentials, profile("A", "Unit"), true, null)
        store.change("alpha") { it.copy(logins = it.logins.map { old -> old.copy(name = "Unit") }) }
        val before = record()
        val session = store.sessions.get(before, source, false) { store.current(before) }
        assertNotEquals("Unit", active().nickname)
        assertTrue(active().needsProfile)
        assertTrue(identity.repairProfile(active()))
        assertFalse(identity.repairProfile(active()))
        assertEquals(before.revision, record().revision)
        assertSame(session, store.sessions.get(record(), source, false) { store.current(before) })
        assertEquals("Real", active().nickname)
        assertEquals(avatar, active().avatar)
        assertEquals("Real", decodePluginRecord(record().encodeRecord()).logins.single().name)
        identity.save(provider, credentials, profile("A", "Unit", "content://placeholder"), true, null)
        assertEquals("Real", active().nickname)
        assertEquals(avatar, active().avatar)
        val stale = record()
        identity.save(provider, credentials, profile("B", ""), true, null)
        assertFalse(store.updateProfile(stale, source, "A", profile("A", "Stale")))
        assertFalse(identity.repairProfile(active())) // getProfile returned A for B
        assertNull(active().avatar)
        assertNotEquals("Real", active().nickname)
    }

    @Test @Config(sdk = [35])
    fun interruptedFirstReaderDoesNotRestartSharedActivationOrBlockNextReader() = withStore { store, engine, _ ->
        val staged = store.stage(1)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        store.clear("alpha")
        val router = PluginRouter(store, RuntimeEnvironment.getApplication())
        val starts = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        engine.onStart = {
            starts.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        fun request() = FutureTask { router.session(MusicProvider.QQ) }
        val first = request()
        val reader = Thread(first).apply { start() }
        val second = request()
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            Thread(second).start()
            first.cancel(true)
            reader.join(1_000)
            assertFalse(reader.isAlive)
            assertFalse(second.isDone)
        } finally { release.countDown() }
        val session = second.get(3, TimeUnit.SECONDS)
        assertSame(session, router.session(MusicProvider.QQ))
        assertEquals(1, starts.get())
        store.clear("alpha")
        assertThrows(PluginFailure::class.java) { session.access.check() }
    }

    @Test @Config(sdk = [35])
    fun automaticRefreshRespectsRotatedCredentialsDeadlineButNotAnotherLogin() = withStore { store, engine, _ ->
        val provider = MusicProvider.QQ
        var checks = 0
        engine.refresh = {
            checks++
            JSONObject().put("credentials", JSONObject().put("musickey", "renewed-$checks"))
                .put("nextCheckSeconds", 600)
        }
        val staged = store.stage(1)
        store.install(staged, true, PluginHub.defaults(staged.manifest))
        val identities = PluginIdentities(store)
        fun login(key: String) = identities.save(provider, JSONObject().put("musickey", key),
            JSONObject().put("userId", "42"), true, null)
        fun status() = identities.prepareStatus(identities.profiles(store.record("alpha")).single())
        login("a")
        assertTrue(status())
        val revision = store.record("alpha").revision
        assertTrue(status())
        assertEquals(revision, store.record("alpha").revision)
        assertEquals(1, checks)
        login("b")
        assertTrue(status())
        assertEquals(2, checks)
    }

    @Test fun renewalCannotChangeTheConfirmedAccountOrOverwriteItsStoredFields() = withStore { store, engine, base ->
        val first = store.stage(1)
        engine.refresh = { JSONObject().put("credentials", JSONObject().put("userid", 99).put("token", "other")) }
        store.install(first, true, PluginHub.defaults(first.manifest))
        val fields = mapOf("uin" to "42", "token" to "saved")
        PluginIdentities(store).save(MusicProvider.QQ, JSONObject(fields), JSONObject().put("userId", "42"), true, null)
        val session = PluginRouter(store, RuntimeEnvironment.getApplication()).session(MusicProvider.QQ)
        assertEquals("invalid-profile", assertThrows(PluginFailure::class.java) { session.refresh() }.code)
        val disk = PluginPersistence(base, PluginCipher()).load().single()
        assertEquals("42", disk.active("qq"))
        assertEquals(fields, store.sessions.credentials(disk, "qq", "42"))
        assertEquals(fields + ("userid" to "42"), session.validationCredentials())
    }

    @Test fun refreshRetiresOldSessionAndStatusUsesRenewedFields() = withStore { store, engine, _ ->
        val original = mapOf("uin" to "42", "musickey" to "original")
        val provider = MusicProvider.QQ
        val renewed = original + ("musickey" to "renewed")
        engine.refresh = { JSONObject().put("credentials", JSONObject(renewed)) }
        val first = store.stage(1)
        store.install(first, true, PluginHub.defaults(first.manifest))
        PluginIdentities(store).save(provider, JSONObject(original), JSONObject().put("userId", "42"), true, null)
        val router = PluginRouter(store, RuntimeEnvironment.getApplication())
        val old = router.session(provider)
        assertEquals(original + ("userid" to "42"), engine.restored.single().pluginStringMap())
        assertEquals(original, store.sessions.credentials(store.record("alpha"), "qq", "42"))
        val identities = PluginIdentities(store)
        assertTrue(identities.prepareStatus(identities.profiles(store.record("alpha")).single()))
        assertThrows(PluginFailure::class.java) { old.access.check() }
        router.call(provider, "auth@1", "validate", JSONArray(), null)
        router.call(provider, "auth@1", "getMembership", JSONArray().put(JSONObject(original)), null)
        val expected = renewed + ("userid" to "42")
        assertEquals(listOf(expected, expected), engine.checked.map { it.pluginStringMap() })
        assertEquals(original, store.sessions.credentials(store.record("alpha"), "qq", "42"))
        val replacement = original + ("musickey" to "replacement")
        engine.refresh = {
            identities.save(provider, JSONObject(replacement), JSONObject().put("userId", "42"), true, null)
            JSONObject().put("credentials", JSONObject(original))
        }
        assertThrows(PluginFailure::class.java) { router.session(provider).refresh() }
        store.clear("alpha")
        assertEquals(replacement, router.session(provider).access.credentials)
    }

    @Test fun syncedPackagesRequireLocalReviewAndKeepCredentialsOutOfTheWireFormat() = withStore { store, engine, _ ->
        val staged = store.stage(1)
        val modes = mapOf("qq" to SourceMode.MatchOnly)
        assertEquals(SyncApply.Applied, store.applySynced("alpha", null, staged, modes, approved = true))
        val pending = store.record("alpha")
        assertFalse(pending.approved)
        assertFalse(pending.enabled)
        assertEquals(PluginGrants(), pending.grants)
        assertNull(store.owner("qq"))
        assertThrows(IllegalArgumentException::class.java) { store.enable("alpha", true) }
        assertTrue(engine.bridges.isEmpty())
        val restored = decodePluginRecord(pending.encodeRecord())
        assertFalse(restored.approved)
        assertEquals(true, restored.syncedApproval)

        val local = restored.copy(origin = "https://example.org/plugin.zip?token=secret",
            logins = listOf(PluginLogin("qq", "42", "Profile", null, PluginSecret("secret"))))
        val wire = local.syncedPlugin().getJSONObject("package")
        assertTrue(wire.getBoolean("approved"))
        assertEquals("matchOnly", wire.getJSONObject("states").getString("qq"))
        assertFalse(wire.toString().contains("secret"))
        assertFalse(wire.has("permissions"))
        assertNull(syncedPluginAddress("https://user:secret@example.org/index.json"))
        assertNull(syncedPluginAddress("local:index.json"))

        val files = store.packages.syncFiles(pending)
        val copy = store.packages.stageSynced(files, "alpha.zip", null)
        assertEquals(staged.digest, copy.digest)
        store.packages.discard(copy)
        assertThrows(IllegalArgumentException::class.java) {
            store.packages.stageSynced(files.put("../outside.js", "AA=="), "alpha.zip", null)
        }
        store.enableReviewed(pending, PluginHub.defaults(pending.manifest), emptyMap())
        val localOwner = requireNotNull(store.owner("qq"))
        assertTrue(localOwner.approved)
        assertNull(localOwner.syncedApproval)
        assertEquals(modes, localOwner.modes)
        assertEquals(SyncApply.Later, store.applySynced("alpha", pending, null, modes, approved = true))
        assertEquals(SyncApply.Applied, store.applySynced("alpha", localOwner, store.stage(2), modes, approved = true))
        assertTrue(engine.bridges.isEmpty())
        assertFalse(store.record("alpha").approved)
        assertEquals(PluginGrants(), store.record("alpha").grants)
    }

    @Test @Config(sdk = [35])
    fun fullModeEditsOnlyTheEncryptedRecordAndCannotStartOrTakeOverASource() = withStore { store, engine, _ ->
        val pkg = store.stage(1)
        store.install(pkg, true, PluginHub.defaults(pkg.manifest))
        val app = RuntimeEnvironment.getApplication()
        val modes = ModeStore(app.noBackupFilesDir)
        val original = modes.read()
        val priorStarts = engine.bridges.keys.toSet()
        try {
            RuntimeSafety.finishStartup()
            modes.write(ModeChoice(RuntimeMode.Full, ModeReason.Diagnostics))
            RuntimeSafety.install(app)
            val item = PausedPluginSettings.read(app).single()
            val reduced = item.grants.withPermission("net", false)
            val stopped = PausedPluginSettings.save(app, item, reduced, false).single()
            assertFalse(stopped.enabled)
            assertEquals(reduced, stopped.grants)
            assertTrue(stopped.canResumeOffline(listOf(stopped)))
            assertFalse(stopped.copy(approved = false).canResumeOffline(listOf(stopped)))
            assertFalse(stopped.canResumeOffline(listOf(item.copy(manifest = store.stage(2, "other", "qq").manifest))))
            assertThrows(IllegalStateException::class.java) { PausedPluginSettings.save(app, item, item.grants, true) }
            val reenabled = PausedPluginSettings.save(app, stopped, stopped.grants, true).single()
            assertTrue(reenabled.enabled)
            assertEquals(priorStarts, engine.bridges.keys)
            assertEquals(item.dataId, reenabled.dataId)
            assertFalse("net" in PausedPluginSettings.read(app).single().grants.permissions)
        } finally {
            RuntimeSafety.finishStartup()
            modes.write(original)
            RuntimeSafety.install(app)
            RuntimeSafety.finishStartup()
        }
        assertThrows(IllegalStateException::class.java) { PausedPluginSettings.read(app) }
    }
}
