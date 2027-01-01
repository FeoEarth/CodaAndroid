// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TvConnectTest {

    private fun longQueue() = PlaybackQueue(
        generation = 7L,
        slots = List(128) { index ->
            val artist = if (index == 87) "Island" else "漫岛"
            QueueSlot("slot-$index", Track("local:$index", "曲目 $index", artist, duration = 123_000L))
        },
        currentId = "slot-87",
    )

    @Test fun remoteQueueSearchAndPagingRetainAbsolutePositions() {
        val queue = longQueue()
        val second = queue.tvPage(60, "")
        assertEquals(128, second.getInt("total"))
        assertEquals(7L, second.getLong("generation"))
        val items = second.getJSONArray("queue")
        assertEquals(60, items.length())
        assertEquals(60, items.getJSONObject(0).getInt("index"))
        assertTrue(items.getJSONObject(27).getBoolean("current"))
        assertEquals(8, queue.tvPage(120, "").getJSONArray("queue").length())
        assertEquals(0, queue.tvPage(Int.MAX_VALUE, "").getJSONArray("queue").length())
        val result = queue.tvPage(0, " island ")
        assertEquals(1, result.getInt("total"))
        val match = result.getJSONArray("queue").getJSONObject(0)
        assertEquals("slot-87", match.getString("id"))
        assertEquals(87, match.getInt("index"))
        assertEquals(123_000L, match.getLong("durationMs"))
    }

    @Test fun playlistPagesKeepProviderOrderAndSeparateLoadingFromErrors() {
        val provider = MusicProvider.of("demo")
        val cards = List(77) { CatalogEntry(it.toLong(), "歌单 $it", "", null, CatalogKind.Playlists, provider) }
        val state = DiscoveryState(entries = cards, loading = true)
        val first = state.tvPlaylistPage(provider, 0)
        assertEquals(cards.take(36), first.entries)
        assertTrue(first.hasMore && first.loading && !first.failed)
        val retry = state.copy(loading = false, error = "加载失败").tvPlaylistPage(provider, 36)
        assertEquals(cards.subList(36, 72), retry.entries)
        assertTrue(retry.hasMore && !retry.loading && retry.failed)
        val last = state.tvPlaylistPage(provider, 72)
        assertEquals(cards.takeLast(5), last.entries)
        assertFalse(last.hasMore)
        assertTrue(state.tvPlaylistPage(provider, Int.MAX_VALUE).entries.isEmpty())
    }

    @Test fun browserLyricsUsePlaybackMillisecondsWithTheTvOffset() {
        val lines = listOf(LyricLine(0, "开头"), LyricLine(12_345, "第二行", "Line two"))
        val snapshot = tvLyricsSnapshot(lines, 250)
        assertEquals(0L, snapshot.getJSONObject(0).getLong("timeMs"))
        assertEquals(12_095L, snapshot.getJSONObject(1).getLong("timeMs"))
        assertEquals("Line two", snapshot.getJSONObject(1).getString("translation"))
        assertEquals(12_845L, tvLyricsSnapshot(lines, -500).getJSONObject(1).getLong("timeMs"))
    }

    @Test
    fun cryptoAesGcmHmacEcdhAndSyncBundle() {
        val key = TvConnectCrypto.generateSecretKey()
        val plaintext = """{"hello":"coda-tv","unicode":"逐字歌词与加密同步"}"""
        val env = TvConnectCrypto.encryptAesGcmText(key, plaintext, "aad-1")
        assertEquals(plaintext, TvConnectCrypto.decryptAesGcmText(key, env, "aad-1"))

        // Tampered AAD must fail authentication.
        try {
            TvConnectCrypto.decryptAesGcmText(key, env, "aad-wrong")
            fail("Expected AES-GCM AAD mismatch to fail")
        } catch (_: Exception) {
            // expected
        }

        // Tampered ciphertext byte must fail authentication.
        val tamperedCt = TvConnectCrypto.decodeBase64Url(env.ct).also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        try {
            TvConnectCrypto.decryptAesGcmText(key, env.copy(ct = TvConnectCrypto.encodeBase64Url(tamperedCt)), "aad-1")
            fail("Expected tampered AES-GCM ciphertext to fail")
        } catch (_: Exception) {
            // expected
        }

        // Request HMAC signing & timestamp skew rejection.
        val now = 1_750_000_000L
        val sig = TvConnectCrypto.signRequest(key, "POST", "/api/remote/command", now)
        assertTrue(TvConnectCrypto.verifyRequestSignature(key, "POST", "/api/remote/command", now, sig, nowSec = now + 30))
        assertFalse(TvConnectCrypto.verifyRequestSignature(key, "POST", "/api/remote/command", now, sig, nowSec = now + 240))
        assertFalse(TvConnectCrypto.verifyRequestSignature(key, "GET", "/api/remote/command", now, sig, nowSec = now))
        assertFalse(TvConnectCrypto.verifyRequestSignature(key, "POST", "/api/other", now, sig, nowSec = now))

        // Ephemeral ECDH P-256 pairing derives identical 256-bit key on both peers.
        val phonePair = TvConnectCrypto.generateEcdhKeyPair()
        val tvPair = TvConnectCrypto.generateEcdhKeyPair()
        val phonePub = TvConnectCrypto.encodeBase64Url(phonePair.public.encoded)
        val tvPub = TvConnectCrypto.encodeBase64Url(tvPair.public.encoded)
        val kPhone = TvConnectCrypto.deriveEcdhPairingKey(phonePair, tvPub, "482910")
        val kTv = TvConnectCrypto.deriveEcdhPairingKey(tvPair, phonePub, "482910")
        val kWrongPin = TvConnectCrypto.deriveEcdhPairingKey(tvPair, phonePub, "000000")
        assertArrayEquals(kPhone, kTv)
        assertFalse(kPhone.contentEquals(kWrongPin))

        // .coda-sync encrypted bundle round-trip and wrong-passphrase rejection.
        val bundle = TvConnectCrypto.encryptSyncBundle(plaintext, "739104")
        assertEquals(plaintext, TvConnectCrypto.decryptSyncBundle(bundle, "739104"))
        try {
            TvConnectCrypto.decryptSyncBundle(bundle, "111111")
            fail("Expected wrong passphrase to fail bundle decryption")
        } catch (_: Exception) {
            // expected
        }
    }

    @Test
    fun connectStorePairingRotationReplayAndPersistence() {
        val prefs = InMemoryPrefs()
        val store = TvConnectStore(prefs)
        val initialPin = store.pairingPin.value
        val initialQrKey = store.qrKeyB64.value
        assertEquals(6, initialPin.length)
        assertTrue(initialPin.all(Char::isDigit))

        // Wrong PIN rotates both PIN and QR key after MAX_PIN_FAILURES.
        val wrong = if (initialPin == "000000") "999999" else "000000"
        repeat(TvConnectStore.MAX_PIN_FAILURES) {
            assertFalse(store.verifyPin(wrong))
        }
        assertNotEquals(initialQrKey, store.qrKeyB64.value)
        assertTrue(store.verifyPin(store.pairingPin.value))

        // Device registration persists across store reload and enforces strictly increasing seq.
        val dev = store.registerPairedDevice("Pixel 9 Pro", "android")
        assertEquals("android", dev.clientType)
        assertTrue(store.acceptSequence(dev.id, 1L))
        assertFalse(store.acceptSequence(dev.id, 1L))
        assertFalse(store.acceptSequence(dev.id, 0L))
        assertTrue(store.acceptSequence(dev.id, 5L))
        assertFalse(store.acceptSequence(dev.id, 4L))

        val reloaded = TvConnectStore(prefs)
        val restored = reloaded.findDevice(dev.id)
        assertNotNull(restored)
        assertEquals("Pixel 9 Pro", restored?.name)
        assertEquals(5L, restored?.lastSeq)
        assertFalse(reloaded.acceptSequence(dev.id, 5L))
        assertTrue(reloaded.acceptSequence(dev.id, 6L))

        assertTrue(reloaded.revokeDevice(dev.id))
        assertNull(reloaded.findDevice(dev.id))
    }

    @Test
    fun remoteInputBridgeLifecycleAndPrivateIpv4StringFilter() {
        val bridge = TvRemoteInputBridge()
        var current = ""
        var submitted: String? = null
        bridge.focus(
            TvInputTarget(
                id = "search-1",
                label = "搜索音乐",
                value = "",
                submitLabel = "搜索",
                isSecret = false,
                onValue = { current = it },
                onSubmit = { submitted = it },
            ),
        )
        assertTrue(bridge.deliverRemoteText("周杰伦", submit = false))
        assertEquals("周杰伦", current)
        assertNull(submitted)
        assertEquals("周杰伦", bridge.activeTarget?.value)

        assertTrue(bridge.deliverRemoteText("夜曲", submit = true))
        assertEquals("夜曲", current)
        assertEquals("夜曲", submitted)

        bridge.blur("search-1")
        assertNull(bridge.activeTarget)
        assertFalse(bridge.deliverRemoteText("ignored", submit = true))

        assertTrue(isPrivateLanIpv4("192.168.50.12"))
        assertTrue(isPrivateLanIpv4("10.1.2.3"))
        assertTrue(isPrivateLanIpv4("172.20.10.4"))
        assertTrue(isPrivateLanIpv4("100.64.1.9"))
        assertFalse(isPrivateLanIpv4("127.0.0.1"))
        assertFalse(isPrivateLanIpv4("169.254.10.1"))
        assertFalse(isPrivateLanIpv4("8.8.8.8"))
        assertFalse(isPrivateLanIpv4("192.168.1.999"))
        assertFalse(isPrivateLanIpv4("evil.example"))
    }

    @Test
    fun liveConnectServerPairingAuthSecureApprovalsAndSse() {
        val stagingDir = Files.createTempDirectory("coda-tv-connect-test").toFile()
        val store = TvConnectStore(InMemoryPrefs())
        val commands = CopyOnWriteArrayList<String>()
        val keys = CopyOnWriteArrayList<String>()
        val inputs = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val approvals = CopyOnWriteArrayList<TvPendingApproval>()
        val approvalLatch = CountDownLatch(4)

        val server = TvConnectServer(
            store = store,
            stagingDir = stagingDir,
            bindHost = "127.0.0.1",
            delegate = object : TvConnectServerDelegate {
                override val tvDisplayName: String = "Living Room TV"
                override val appVersion: String = "test"
                override val playbackQueue = longQueue()
                override fun readAsset(path: String): ByteArray? = when (path) {
                    "index.html" -> "<!doctype html><title>Coda TV</title>".toByteArray(StandardCharsets.UTF_8)
                    "library.js" -> "/* library */".toByteArray(StandardCharsets.UTF_8)
                    "queue.js" -> "/* queue */".toByteArray(StandardCharsets.UTF_8)
                    "player.js" -> "/* player */".toByteArray(StandardCharsets.UTF_8)
                    "crypto.js" -> "/* crypto */".toByteArray(StandardCharsets.UTF_8)
                    else -> null
                }
                override fun buildStateSnapshot(onlineDeviceIds: Set<String>): JSONObject =
                    JSONObject().put("tvName", tvDisplayName).put("online", onlineDeviceIds.size)
                override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject): JSONObject {
                    commands += action
                    return JSONObject().put("ok", true).put("action", action)
                }
                override fun handleRemoteKey(device: TvPairedDevice, keyName: String): Boolean {
                    keys += keyName
                    return keyName in setOf("up", "down", "left", "right", "center", "long_center", "back", "menu")
                }
                override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?): Boolean {
                    if (targetId != null && targetId != "search") return false
                    inputs += text to submit
                    return true
                }
                override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject): JSONObject =
                    JSONObject().put("ok", true).put("applied", true)
                override fun handleCatalogSearch(query: String, providerId: String?, kind: String?): JSONObject =
                    JSONObject()
                        .put("ok", true)
                        .put("query", query)
                        .put("provider", providerId ?: "all")
                        .put("kind", kind ?: "all")
                        .put("songs", JSONArray().put(JSONObject().put("id", "s-1").put("title", "稻香")))
                        .put("playlists", JSONArray())
                        .put("albums", JSONArray())
                override suspend fun handleCatalogLibrary(refresh: Boolean, offset: Int): JSONObject =
                    JSONObject()
                        .put("ok", true)
                        .put("refresh", refresh).put("offset", offset)
                        .put("counts", JSONObject().put("favorites", 12).put("history", 5).put("downloads", 2).put("hasLocal", true))
                override fun handleCatalogCollection(req: JSONObject): JSONObject =
                    JSONObject()
                        .put("ok", true)
                        .put("type", req.optString("type"))
                        .put("title", req.optString("title", "本地收藏"))
                        .put("tracks", JSONArray().put(JSONObject().put("id", "t-1").put("title", "晴天")))
                override fun handleCatalogPlay(device: TvPairedDevice, body: JSONObject): JSONObject =
                    JSONObject()
                        .put("ok", true)
                        .put("mode", body.optString("mode", "play"))
                        .put("count", body.optJSONArray("tracks")?.length() ?: 1)
                        .put("title", "稻香")
                override fun handleRefreshPairing(device: TvPairedDevice): JSONObject {
                    store.rotatePairingSecrets()
                    return JSONObject().put("ok", true).put("message", "已刷新")
                }
                override fun onApprovalQueued(approval: TvPendingApproval) {
                    approvals += approval
                    approvalLatch.countDown()
                }
                override fun onDeviceListChanged() = Unit
                override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit
            },
        )

        try {
            val port = server.start()
            val host = "127.0.0.1:$port"

            // 1. Static asset & public info.
            val indexRes = sendRawHttp(port, "GET / HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(indexRes.statusLine.contains("200"))
            assertTrue(indexRes.body.contains("Coda TV"))

            val playerRes = sendRawHttp(port, "GET /player.js HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(playerRes.statusLine.contains("200"))
            assertTrue(playerRes.body.contains("/* player */"))

            val libraryJs = sendRawHttp(port, "GET /library.js HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(libraryJs.statusLine.contains("200"))
            assertTrue(libraryJs.body.contains("/* library */"))
            val unauthLibrary = sendRawHttp(port, "GET /api/catalog/library?refresh=1 HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(unauthLibrary.statusLine.contains("401"))
            val queueJs = sendRawHttp(port, "GET /queue.js HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(queueJs.statusLine.contains("200"))
            assertTrue(queueJs.body.contains("/* queue */"))
            val unauthQueue = sendRawHttp(port, "GET /api/queue HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(unauthQueue.statusLine.contains("401"))

            val infoRes = sendRawHttp(port, "GET /api/info HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(infoRes.statusLine.contains("200"))
            assertEquals("Living Room TV", JSONObject(infoRes.body).getString("tvName"))

            // 2. Host DNS-rebinding & cross-site CSRF rejection.
            val badHost = sendRawHttp(port, "GET /api/info HTTP/1.1\r\nHost: attacker.example\r\nConnection: close\r\n\r\n")
            assertTrue(badHost.statusLine.contains("403"))
            val badOrigin = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nOrigin: https://evil.example\r\nSec-Fetch-Site: cross-site\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            )
            assertTrue(badOrigin.statusLine.contains("403"))

            // 3. Unauthenticated state and catalog requests rejected.
            val unauth = sendRawHttp(port, "GET /api/state HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(unauth.statusLine.contains("401"))
            val unauthSearch = sendRawHttp(port, "GET /api/catalog/search?q=test HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(unauthSearch.statusLine.contains("401"))
            val unauthPlay = sendRawHttp(port, "POST /api/catalog/play HTTP/1.1\r\nHost: $host\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}")
            assertTrue(unauthPlay.statusLine.contains("401"))

            // 4. QR-fragment AES-256-GCM encrypted pairing.
            val qrKey = TvConnectCrypto.decodeBase64Url(store.qrKeyB64.value)
            val qrReqPlain = JSONObject()
                .put("pin", store.pairingPin.value)
                .put("deviceName", "Safari Mobile")
                .put("clientType", "web")
                .toString()
            val plainPair = sendRawHttp(port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${qrReqPlain.toByteArray().size}\r\nConnection: close\r\n\r\n$qrReqPlain")
            assertTrue(plainPair.statusLine.contains("403"))
            assertFalse(plainPair.body.contains("secretKey"))
            assertTrue(store.devices.value.isEmpty())
            val qrEnv = TvConnectCrypto.encryptAesGcmText(qrKey, qrReqPlain, "qr-pair").toJson().toString()
            val qrPairRes = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${qrEnv.toByteArray().size}\r\nConnection: close\r\n\r\n$qrEnv",
            )
            assertTrue(qrPairRes.statusLine.contains("200"))
            val qrRespObj = JSONObject(qrPairRes.body).getJSONObject("encrypted")
            val qrPaired = JSONObject(
                TvConnectCrypto.decryptAesGcmText(qrKey, TvConnectCrypto.EncryptedEnvelope.fromJson(qrRespObj)!!, "qr-pair-resp"),
            )
            val webDeviceId = qrPaired.getString("deviceId")
            val webSecret = TvConnectCrypto.decodeBase64Url(qrPaired.getString("secretKey"))

            val nonce = TvConnectCrypto.generateId("probe")
            val proof = sendRawHttp(port,
                "GET /api/info?d=$webDeviceId&challenge=$nonce HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertEquals(TvConnectCrypto.signRequest(webSecret, "TV-ENDPOINT", "127.0.0.1:$port/$nonce", 0),
                JSONObject(proof.body).getString("proof"))

            // 5. Native Phone Coda ECDH P-256 pairing.
            val phonePair = TvConnectCrypto.generateEcdhKeyPair()
            val ecdhBody = JSONObject()
                .put("pin", store.pairingPin.value)
                .put("pubKey", TvConnectCrypto.encodeBase64Url(phonePair.public.encoded))
                .put("deviceName", "Coda Phone")
                .put("clientType", "android")
                .toString()
            val ecdhRes = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${ecdhBody.toByteArray().size}\r\nConnection: close\r\n\r\n$ecdhBody",
            )
            assertTrue(ecdhRes.statusLine.contains("200"))
            val ecdhJson = JSONObject(ecdhRes.body)
            val sharedKey = TvConnectCrypto.deriveEcdhPairingKey(phonePair, ecdhJson.getString("pubKey"), store.pairingPin.value)
            val phonePaired = JSONObject(
                TvConnectCrypto.decryptAesGcmText(sharedKey, TvConnectCrypto.EncryptedEnvelope.fromJson(ecdhJson)!!, "ecdh-pair"),
            )
            val phoneDeviceId = phonePaired.getString("deviceId")
            val phoneSecret = TvConnectCrypto.decodeBase64Url(phonePaired.getString("secretKey"))

            // 6. HMAC-authenticated remote command, directional & long_center key, and live input.
            val cmdRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/remote/command", JSONObject().put("action", "toggle"))
            assertTrue(cmdRes.statusLine.contains("200"))
            assertEquals(listOf("toggle"), commands)

            val keyRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/remote/key", JSONObject().put("key", "right"))
            assertTrue(keyRes.statusLine.contains("200"))
            val longKeyRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/remote/key", JSONObject().put("key", "long_center"))
            assertTrue(longKeyRes.statusLine.contains("200"))
            assertEquals(listOf("right", "long_center"), keys)

            val inputRes = sendSignedJson(
                port, host, phoneDeviceId, phoneSecret, "POST", "/api/remote/input",
                JSONObject().put("text", "晴天").put("submit", true),
            )
            assertTrue(inputRes.statusLine.contains("200"))
            val stale = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/remote/input",
                JSONObject().put("targetId", "old-field").put("text", "过期草稿").put("submit", false))
            assertTrue(stale.statusLine.contains("409"))
            assertEquals(listOf("晴天" to true), inputs)

            // 6b. Direct catalog search (query params signed on path only), library overview, collection & cast play.
            val searchRes = sendSignedJson(
                port, host, phoneDeviceId, phoneSecret, "GET",
                "/api/catalog/search?q=%E7%A8%BB%E9%A6%99&provider=netease&kind=songs", null,
            )
            assertTrue(searchRes.statusLine.contains("200"))
            val searchJson = JSONObject(searchRes.body)
            assertEquals("稻香", searchJson.getString("query"))
            assertEquals("netease", searchJson.getString("provider"))
            assertEquals(1, searchJson.getJSONArray("songs").length())

            val queueRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "GET", "/api/queue?offset=0&q=Island", null)
            assertTrue(queueRes.statusLine.contains("200"))
            assertEquals(87, JSONObject(queueRes.body).getJSONArray("queue").getJSONObject(0).getInt("index"))

            val libRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "GET", "/api/catalog/library", null)
            assertTrue(libRes.statusLine.contains("200"))
            assertEquals(12, JSONObject(libRes.body).getJSONObject("counts").getInt("favorites"))

            val refreshed = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "GET", "/api/catalog/library?refresh=1", null)
            assertTrue(JSONObject(refreshed.body).getBoolean("refresh"))
            val more = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "GET", "/api/catalog/library?offset=36&refresh=1", null)
            assertEquals(36, JSONObject(more.body).getInt("offset"))
            assertFalse(JSONObject(more.body).getBoolean("refresh"))

            val colRes = sendSignedJson(
                port, host, phoneDeviceId, phoneSecret, "POST", "/api/catalog/collection",
                JSONObject().put("type", "favorites").put("title", "本地收藏"),
            )
            assertTrue(colRes.statusLine.contains("200"))
            assertEquals(1, JSONObject(colRes.body).getJSONArray("tracks").length())

            val playRes = sendSignedJson(
                port, host, phoneDeviceId, phoneSecret, "POST", "/api/catalog/play",
                JSONObject().put("mode", "next").put("tracks", JSONArray().put(JSONObject().put("id", "s-1").put("title", "稻香"))),
            )
            assertTrue(playRes.statusLine.contains("200"))
            assertEquals("next", JSONObject(playRes.body).getString("mode"))

            // 6c. Refresh pairing PIN & QR key remotely.
            val beforeQrKey = store.qrKeyB64.value
            val refreshRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/pairing/refresh", JSONObject())
            assertTrue(refreshRes.statusLine.contains("200"))
            assertNotEquals(beforeQrKey, store.qrKeyB64.value)

            // 7. AES-256-GCM replay-protected sensitive endpoints MUST queue TV approvals and block replay.
            val syncPayload = JSONObject().put("settings", JSONObject().put("wifiQuality", "lossless"))
            val syncSeq1 = sendEncryptedJson(port, host, phoneDeviceId, phoneSecret, "/api/secure/sync", "sync", seq = 1L, payload = syncPayload)
            assertTrue(syncSeq1.statusLine.contains("202"))

            // Replaying seq=1 MUST fail with 409 Conflict.
            val syncReplay = sendEncryptedJson(port, host, phoneDeviceId, phoneSecret, "/api/secure/sync", "sync", seq = 1L, payload = syncPayload)
            assertTrue(syncReplay.statusLine.contains("409"))

            // Plugin permission change queued (seq=2).
            val permPayload = JSONObject()
                .put("pluginId", "demo.plugin")
                .put("pluginName", "Demo Plugin")
                .put("enable", true)
                .put("permissions", JSONArray().put("net"))
            val permRes = sendEncryptedJson(port, host, phoneDeviceId, phoneSecret, "/api/secure/plugin-action", "plugin-action", seq = 2L, payload = permPayload)
            assertTrue(permRes.statusLine.contains("202"))

            // File upload + commit with path traversal sanitization queued.
            val fileBytes = "console.log('tv');".toByteArray(StandardCharsets.UTF_8)
            val tsUp = System.currentTimeMillis() / 1000L
            val sigUp = TvConnectCrypto.signRequest(webSecret, "POST", "/api/upload", tsUp)
            val upRes = sendRawHttp(
                port,
                "POST /api/upload HTTP/1.1\r\nHost: $host\r\nX-Coda-Device: $webDeviceId\r\nX-Coda-Ts: $tsUp\r\nX-Coda-Sig: $sigUp\r\nX-Coda-Filename: ..%2F..%2Fsource.js\r\nContent-Length: ${fileBytes.size}\r\nConnection: close\r\n\r\n",
                extraBody = fileBytes,
            )
            assertTrue(upRes.statusLine.contains("200"))
            assertEquals("source.js", JSONObject(upRes.body).getString("name"))
            val commitRes = sendSignedJson(port, host, webDeviceId, webSecret, "POST", "/api/commit", JSONObject())
            assertTrue(commitRes.statusLine.contains("202"))

            // HTTPS import URL validation + approval queue.
            val badUrlRes = sendSignedJson(port, host, webDeviceId, webSecret, "POST", "/api/import/url", JSONObject().put("url", "http://192.168.1.2/a.js"))
            assertTrue(badUrlRes.statusLine.contains("400"))
            val okUrlRes = sendSignedJson(port, host, webDeviceId, webSecret, "POST", "/api/import/url", JSONObject().put("url", "https://example.com/plugins/index.json"))
            assertTrue(okUrlRes.statusLine.contains("202"))

            assertTrue(approvalLatch.await(3, TimeUnit.SECONDS))
            assertTrue(approvals.any { it is TvPendingApproval.SyncPayload })
            assertTrue(approvals.any { it is TvPendingApproval.PluginPermissionChange && it.pluginId == "demo.plugin" })
            assertTrue(approvals.any { it is TvPendingApproval.PluginFiles && it.items.single().second == "source.js" })
            assertTrue(approvals.any { it is TvPendingApproval.ImportUrl && it.url == "https://example.com/plugins/index.json" })
            approvals.filterIsInstance<TvPendingApproval.PluginFiles>().forEach { req ->
                req.items.forEach { (f, _) -> f.delete() }
            }

            // 8. Live SSE event stream receives initial state, input broadcast, and lightweight 1s tick event.
            val tsSse = System.currentTimeMillis() / 1000L
            val sigSse = TvConnectCrypto.signRequest(phoneSecret, "GET", "/api/events", tsSse)
            Socket("127.0.0.1", port).use { sseSock ->
                sseSock.soTimeout = 3_000
                val out = sseSock.getOutputStream()
                out.write("GET /api/events?d=$phoneDeviceId&ts=$tsSse&sig=$sigSse HTTP/1.1\r\nHost: $host\r\nAccept: text/event-stream\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
                val reader = BufferedReader(InputStreamReader(sseSock.getInputStream(), StandardCharsets.UTF_8))
                val status = reader.readLine()
                assertTrue(status.contains("200"))
                var sawInitialState = false
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (line!!.startsWith("data:") && line!!.contains("Living Room TV")) {
                        sawInitialState = true
                        break
                    }
                }
                assertTrue(sawInitialState)
                server.broadcastEvent("input", JSONObject().put("active", true).put("label", "搜索"))
                var sawBroadcast = false
                while (reader.readLine().also { line = it } != null) {
                    if (line!!.startsWith("data:") && line!!.contains("搜索")) {
                        sawBroadcast = true
                        break
                    }
                }
                assertTrue(sawBroadcast)

                server.broadcastEvent("tick", JSONObject().put("positionMs", 42_000L).put("durationMs", 240_000L).put("playing", true))
                var sawTick = false
                while (reader.readLine().also { line = it } != null) {
                    if (line!!.startsWith("data:") && line!!.contains("42000")) {
                        sawTick = true
                        break
                    }
                }
                assertTrue(sawTick)
            }

            // 9. Revoking a paired device immediately invalidates its HMAC credentials.
            val revokeRes = sendSignedJson(port, host, phoneDeviceId, phoneSecret, "POST", "/api/devices/revoke", JSONObject().put("deviceId", webDeviceId))
            assertTrue(revokeRes.statusLine.contains("200"))
            val afterRevoke = sendSignedJson(port, host, webDeviceId, webSecret, "GET", "/api/state", null)
            assertTrue(afterRevoke.statusLine.contains("401"))
        } finally {
            server.close()
            stagingDir.deleteRecursively()
        }
    }

    @Test
    fun catalogEntryWireRoundTripPreservesFields() {
        val original = CatalogEntry(
            id = 987654321L,
            title = "深夜歌单",
            subtitle = "精选氛围电音",
            artwork = "https://example.com/art.jpg",
            kind = CatalogKind.Playlists,
            provider = MusicProvider.of("netease"),
            providerSource = 2,
            remoteKey = "pl:987654321",
            owned = true,
            likedList = false,
            isChart = false,
            trackCount = 42,
            remoteId = "rid-42",
            opaqueData = """{"token":"abc"}""",
            creatorName = "Coda User",
        )
        val wire = TvConnectCatalog.entryToWireJson(original)
        val restored = TvConnectCatalog.entryFromWireJson(wire)
        assertNotNull(restored)
        assertEquals(original.id, restored?.id)
        assertEquals(original.title, restored?.title)
        assertEquals(original.subtitle, restored?.subtitle)
        assertEquals(original.artwork, restored?.artwork)
        assertEquals(original.kind, restored?.kind)
        assertEquals(original.provider.sourceId, restored?.provider?.sourceId)
        assertEquals(original.remoteKey, restored?.remoteKey)
        assertEquals(original.remoteId, restored?.remoteId)
        assertEquals(original.opaqueData, restored?.opaqueData)
        assertEquals(original.owned, restored?.owned)
        assertEquals(original.trackCount, restored?.trackCount)
        assertEquals(original.creatorName, restored?.creatorName)
        assertNull(TvConnectCatalog.entryFromWireJson(JSONObject().put("title", "Missing Provider")))
    }

    @Test
    fun hardeningBlocksSequenceDosEcdhDowngradeSsrfAndOriginMismatch() {
        val stagingDir = Files.createTempDirectory("coda-tv-hardening-test").toFile()
        val store = TvConnectStore(InMemoryPrefs())
        val server = TvConnectServer(
            store = store,
            stagingDir = stagingDir,
            bindHost = "127.0.0.1",
            delegate = object : TvConnectServerDelegate {
                override val tvDisplayName = "Hardened TV"
                override val appVersion = "test"
                override val playbackQueue = longQueue()
                override fun readAsset(path: String): ByteArray? =
                    if (path == "index.html") "<!doctype html>".toByteArray(StandardCharsets.UTF_8) else null
                override fun buildStateSnapshot(onlineDeviceIds: Set<String>) = JSONObject()
                override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject) = JSONObject().put("ok", true)
                override fun handleRemoteKey(device: TvPairedDevice, keyName: String) = true
                override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?) = true
                override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject) = JSONObject().put("ok", true)
                override fun handleCatalogSearch(query: String, providerId: String?, kind: String?) = JSONObject()
                override suspend fun handleCatalogLibrary(refresh: Boolean, offset: Int) = JSONObject()
                override fun handleCatalogCollection(req: JSONObject) = JSONObject()
                override fun handleCatalogPlay(device: TvPairedDevice, body: JSONObject) = JSONObject().put("ok", true)
                override fun handleRefreshPairing(device: TvPairedDevice) = JSONObject().put("ok", true)
                override fun onApprovalQueued(approval: TvPendingApproval) = Unit
                override fun onDeviceListChanged() = Unit
                override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit
            },
        )
        try {
            val port = server.start()
            val host = "127.0.0.1:$port"

            // Missing static asset must return 404, not 200 index fallback.
            val missing = sendRawHttp(port, "GET /does-not-exist.js HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n")
            assertTrue(missing.statusLine.contains("404"))

            // Origin port mismatch must be rejected with 403.
            val wrongOriginPort = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nOrigin: http://127.0.0.1:1\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            )
            assertTrue(wrongOriginPort.statusLine.contains("403"))

            // Mode 2 ECDH with invalid pubKey MUST fail closed (400) and never downgrade to plaintext pairing.
            val badEcdh = JSONObject()
                .put("pin", store.pairingPin.value)
                .put("pubKey", "not-a-valid-ecdh-key")
                .put("deviceName", "Bad Client")
                .toString()
            val badEcdhRes = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${badEcdh.toByteArray().size}\r\nConnection: close\r\n\r\n$badEcdh",
            )
            assertTrue(badEcdhRes.statusLine.contains("400"))
            assertTrue(store.devices.value.isEmpty())

            // Pair cleanly via ECDH.
            val phonePair = TvConnectCrypto.generateEcdhKeyPair()
            val ecdhBody = JSONObject()
                .put("pin", store.pairingPin.value)
                .put("pubKey", TvConnectCrypto.encodeBase64Url(phonePair.public.encoded))
                .put("deviceName", "Good Phone")
                .put("clientType", "android")
                .toString()
            val ecdhRes = sendRawHttp(
                port,
                "POST /api/pair HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${ecdhBody.toByteArray().size}\r\nConnection: close\r\n\r\n$ecdhBody",
            )
            assertTrue(ecdhRes.statusLine.contains("200"))
            val ecdhJson = JSONObject(ecdhRes.body)
            val sharedKey = TvConnectCrypto.deriveEcdhPairingKey(phonePair, ecdhJson.getString("pubKey"), store.pairingPin.value)
            val paired = JSONObject(
                TvConnectCrypto.decryptAesGcmText(sharedKey, TvConnectCrypto.EncryptedEnvelope.fromJson(ecdhJson)!!, "ecdh-pair"),
            )
            val deviceId = paired.getString("deviceId")
            val secret = TvConnectCrypto.decodeBase64Url(paired.getString("secretKey"))

            // Tampered GCM ciphertext with high seq=999 must fail (400) AND must NOT advance lastSeq!
            val badCipherBody = JSONObject()
                .put("seq", 999L)
                .put("iv", TvConnectCrypto.encodeBase64Url(ByteArray(12)))
                .put("ct", TvConnectCrypto.encodeBase64Url(ByteArray(32)))
            val tamperedRes = sendSignedJson(port, host, deviceId, secret, "POST", "/api/secure/sync", badCipherBody)
            assertTrue(tamperedRes.statusLine.contains("400"))

            // Subsequent valid encrypted request with seq=1 must still succeed (not locked out by seq=999).
            val validPayload = JSONObject().put("settings", JSONObject().put("wifiQuality", "jymaster"))
            val validRes = sendEncryptedJson(port, host, deviceId, secret, "/api/secure/sync", "sync", seq = 1L, payload = validPayload)
            assertTrue(validRes.statusLine.contains("202"))

            // SSRF URL validation rejects IPv6 loopback, mapped IPv4, private/link-local, and internal TLDs.
            for (blocked in listOf(
                "https://[::1]/a.js",
                "https://[::ffff:127.0.0.1]/a.js",
                "https://127.0.0.1/a.js",
                "https://169.254.169.254/latest/meta-data",
                "https://10.0.0.1/a.js",
                "https://service.internal/a.js",
                "https://nas.local/a.js",
            )) {
                assertNull("Expected SSRF rejection for $blocked", TvLanCompanionServer.validateHttpsImportUrl(blocked))
            }
            assertNotNull(TvLanCompanionServer.validateHttpsImportUrl("https://example.com/plugins/index.json"))
        } finally {
            server.close()
            stagingDir.deleteRecursively()
        }
    }

    @Test
    fun storeEvictionCallbackAndApprovalOverflowCleanup() {
        val store = TvConnectStore(InMemoryPrefs())
        val evicted = mutableListOf<String>()
        var oldestId = ""
        repeat(TvConnectStore.MAX_PAIRED_DEVICES + 1) { idx ->
            val device = store.registerPairedDevice("Device $idx", "android") { evicted += it }
            if (idx == 0) oldestId = device.id
        }
        assertEquals(listOf(oldestId), evicted)
        assertEquals(TvConnectStore.MAX_PAIRED_DEVICES, store.devices.value.size)

        val tempDir = Files.createTempDirectory("coda-tv-approval-cleanup").toFile()
        try {
            val firstFile = java.io.File(tempDir, "first.js").apply { writeText("first") }
            assertTrue(firstFile.exists())
            store.enqueueApproval(
                TvPendingApproval.PluginFiles(
                    id = "apr-0",
                    fromDeviceName = "Test",
                    viaBrowser = false,
                    createdAt = System.currentTimeMillis(),
                    title = "Plugin 0",
                    details = emptyList(),
                    items = listOf(firstFile to "first.js"),
                ),
            )
            repeat(TvConnectStore.MAX_PENDING_APPROVALS) { i ->
                val f = java.io.File(tempDir, "f-$i.js").apply { writeText("$i") }
                store.enqueueApproval(
                    TvPendingApproval.PluginFiles(
                        id = "apr-${i + 1}",
                        fromDeviceName = "Test",
                        viaBrowser = false,
                        createdAt = System.currentTimeMillis(),
                        title = "Plugin ${i + 1}",
                        details = emptyList(),
                        items = listOf(f to "f-$i.js"),
                    ),
                )
            }
            assertFalse("Evicted approval's temp file must be deleted", firstFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun castWindowingLocalFilteringSecretInputAndPermissionSanitization() {
        // Windowing centers selected index in large lists.
        val all = (0 until 500).map { "track-$it" }
        val (window, idx) = windowCastTracks(all, index = 350, maxCount = 200)
        assertEquals(200, window.size)
        assertEquals("track-350", window[idx])

        val (tailWindow, tailIdx) = windowCastTracks(all, index = 499, maxCount = 200)
        assertEquals(200, tailWindow.size)
        assertEquals("track-499", tailWindow[tailIdx])

        // Local-only phone tracks are rejected cleanly when selected; mixed list strips local entries and remaps index.
        val localTrack = Track("local:1", "Local", "Artist", localUri = "content://media/1")
        val onlineA = Track("net:1", "Online A", "Artist")
        val onlineB = Track("net:2", "Online B", "Artist")
        assertNull(filterOnlineTracksForCast(listOf(localTrack), 0))
        assertNull(filterOnlineTracksForCast(listOf(onlineA, localTrack, onlineB), 1))
        val filtered = filterOnlineTracksForCast(listOf(localTrack, onlineA, localTrack, onlineB), 3)
        assertNotNull(filtered)
        assertEquals(listOf(onlineA, onlineB), filtered!!.first)
        assertEquals(1, filtered.second)

        // Remote input bridge rejects secret fields.
        val bridge = TvRemoteInputBridge()
        var received = ""
        bridge.focus(
            TvInputTarget(
                id = "secret-1",
                label = "密码",
                value = "",
                isSecret = true,
                onValue = { received = it },
                onSubmit = { received = "submitted:$it" },
            ),
        )
        assertFalse(bridge.deliverRemoteText("top-secret", submit = true))
        assertEquals("", received)

        // Revoking "net" permission strips network address grants.
        val addresses = mapOf(
            "http://api.example.com" to AddressGrant("http://api.example.com", publicAccess = true, cleartext = true, credentials = true),
            "https://safe.example.com" to AddressGrant("https://safe.example.com", publicAccess = false),
        )
        val sanitized = TvConnectSync.sanitizeAddressesForPermissions(addresses, setOf("playback"))
        assertFalse("http://api.example.com" in sanitized)
        assertTrue("https://safe.example.com" in sanitized)
        val kept = TvConnectSync.sanitizeAddressesForPermissions(addresses, setOf("net", "playback"))
        assertEquals(addresses, kept)
    }

    @Test
    fun webSocketCodecHandshakeFramingAndFocusMotionState() {
        // RFC 6455 Section 1.3 official test vector.
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", TvWebSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ=="))
        assertTrue(TvWebSocket.isValidClientKey("dGhlIHNhbXBsZSBub25jZQ=="))
        assertFalse(TvWebSocket.isValidClientKey(null))
        assertFalse(TvWebSocket.isValidClientKey("not-16-bytes"))

        // Masked text frame (small and medium >125B) + fragmented continuation round-trip.
        val mediumText = "CodaTV-" + "x".repeat(220)
        val mediumBytes = encodeMaskedClientFrame(TvWebSocket.OPCODE_TEXT, mediumText.toByteArray(StandardCharsets.UTF_8), fin = true)
        val decodedMedium = TvWebSocket.readClientFrame(mediumBytes.inputStream())
        assertEquals(TvWebSocket.IncomingFrame.Text(mediumText), decodedMedium)

        val frag1 = encodeMaskedClientFrame(TvWebSocket.OPCODE_TEXT, "hello ".toByteArray(StandardCharsets.UTF_8), fin = false)
        val frag2 = encodeMaskedClientFrame(TvWebSocket.OPCODE_CONTINUATION, "coda".toByteArray(StandardCharsets.UTF_8), fin = true)
        val decodedFrag = TvWebSocket.readClientFrame((frag1 + frag2).inputStream())
        assertEquals(TvWebSocket.IncomingFrame.Text("hello coda"), decodedFrag)

        // Unmasked client frames must be rejected per RFC 6455.
        val unmasked = TvWebSocket.encodeTextFrame("illegal-client-frame")
        try {
            TvWebSocket.readClientFrame(unmasked.inputStream())
            fail("Expected unmasked client frame to fail")
        } catch (_: Exception) {
            // expected
        }

        // Oversized payload must be rejected before allocation.
        val oversized = encodeMaskedClientFrame(TvWebSocket.OPCODE_TEXT, ByteArray(1024), fin = true)
        try {
            TvWebSocket.readClientFrame(oversized.inputStream(), maxMessageBytes = 128)
            fail("Expected oversized client frame to fail")
        } catch (_: Exception) {
            // expected
        }

        // TvRemoteTouchTilt & TvFocusMotionState clamping, NaN sanitization, and token scoping.
        TvRemoteTouchTilt.clear()
        TvRemoteTouchTilt.update(2.4f, -1.8f, active = true)
        assertEquals(1f, TvRemoteTouchTilt.state.value.x, 0.0001f)
        assertEquals(-1f, TvRemoteTouchTilt.state.value.y, 0.0001f)
        TvRemoteTouchTilt.update(Float.NaN, Float.POSITIVE_INFINITY, active = true)
        assertEquals(0f, TvRemoteTouchTilt.state.value.x, 0.0001f)
        assertEquals(0f, TvRemoteTouchTilt.state.value.y, 0.0001f)
        TvRemoteTouchTilt.update(0.5f, 0.5f, active = false)
        assertEquals(0f, TvRemoteTouchTilt.state.value.x, 0.0001f)

        val motion = TvFocusMotionState()
        val tokenA = Any()
        val tokenB = Any()
        motion.reportFocused(tokenA, androidx.compose.ui.geometry.Rect(10f, 20f, 110f, 90f), 18f, 1.05f)
        assertEquals(tokenA, motion.target?.id)
        motion.reportBlurred(tokenB) // unrelated token must not clear active target
        assertEquals(tokenA, motion.target?.id)
        motion.reportBlurred(tokenA)
        assertNull(motion.target)
    }

    @Test
    fun liveConnectServerWebSocketAuthOriginTiltKeysAndRevoke() {
        val stagingDir = Files.createTempDirectory("coda-tv-ws-test").toFile()
        val store = TvConnectStore(InMemoryPrefs())
        val keySteps = CopyOnWriteArrayList<Pair<String, Int>>()
        val tilts = CopyOnWriteArrayList<Triple<Float, Float, Boolean>>()
        val commands = CopyOnWriteArrayList<String>()
        val inputs = CopyOnWriteArrayList<Pair<String, Boolean>>()
        val interactionsLatch = CountDownLatch(4)
        val tiltResetLatch = CountDownLatch(1)

        val server = TvConnectServer(
            store = store,
            stagingDir = stagingDir,
            bindHost = "127.0.0.1",
            delegate = object : TvConnectServerDelegate {
                override val tvDisplayName: String = "Studio TV"
                override val appVersion: String = "test"
                override fun readAsset(path: String): ByteArray? = null
                override fun buildStateSnapshot(onlineDeviceIds: Set<String>): JSONObject =
                    JSONObject().put("tvName", tvDisplayName).put("online", onlineDeviceIds.size)
                override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject): JSONObject {
                    commands += action
                    interactionsLatch.countDown()
                    return JSONObject().put("ok", true)
                }
                override fun handleRemoteKey(device: TvPairedDevice, keyName: String): Boolean {
                    keySteps += keyName to 1
                    return true
                }
                override fun handleRemoteKeyStep(device: TvPairedDevice, keyName: String, count: Int): Boolean {
                    keySteps += keyName to count
                    interactionsLatch.countDown()
                    return true
                }
                override fun handleRemoteTouchTilt(device: TvPairedDevice, nx: Float, ny: Float, active: Boolean) {
                    tilts += Triple(nx, ny, active)
                    if (active) interactionsLatch.countDown() else tiltResetLatch.countDown()
                }
                override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?): Boolean {
                    inputs += text to submit
                    interactionsLatch.countDown()
                    return true
                }
                override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject): JSONObject =
                    JSONObject().put("ok", true)
                override fun onApprovalQueued(approval: TvPendingApproval) = Unit
                override fun onDeviceListChanged() = Unit
                override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit
            },
        )
        val port = server.start()
        try {
            val device = store.registerPairedDevice("iPhone Browser", "web")
            val host = "127.0.0.1:$port"
            val wsKey = "dGhlIHNhbXBsZSBub25jZQ=="
            val ts = System.currentTimeMillis() / 1000L
            val sig = TvConnectCrypto.signRequest(device.secretKey, "GET", "/api/ws", ts)
            val wsPath = "/api/ws?d=${device.id}&ts=$ts&sig=$sig"

            // 1) Cross-site WebSocket upgrade must be rejected (anti-CSWSH).
            val cswsh = sendRawHttp(
                port,
                "GET $wsPath HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "Origin: http://evil.example\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $wsKey\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n",
            )
            assertTrue("Expected 403 for cross-origin WS, got ${cswsh.statusLine}", cswsh.statusLine.contains("403"))

            // 2) Bad signature must return 401.
            val badSig = sendRawHttp(
                port,
                "GET /api/ws?d=${device.id}&ts=$ts&sig=invalid HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "Origin: http://$host\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $wsKey\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n",
            )
            assertTrue("Expected 401 for bad WS signature, got ${badSig.statusLine}", badSig.statusLine.contains("401"))

            // 3) Valid same-origin WebSocket upgrade streams state, key steps, touch_tilt, command, input, ping/pong, and cleans up on revoke.
            Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 5_000
                val out = sock.getOutputStream()
                val input = sock.getInputStream()
                val upgradeReq = "GET $wsPath HTTP/1.1\r\n" +
                    "Host: $host\r\n" +
                    "Origin: http://$host\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $wsKey\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                out.write(upgradeReq.toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()

                val responseHead = readHttpHeadRaw(input)
                assertTrue("Expected 101 Switching Protocols, got $responseHead", responseHead.startsWith("HTTP/1.1 101"))
                assertTrue(responseHead.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="))

                // First server frame is initial state snapshot.
                val initial = JSONObject(readServerTextFrame(input))
                assertEquals("state", initial.getString("type"))
                assertEquals("Studio TV", initial.getJSONObject("data").getString("tvName"))
                assertTrue(device.id in server.onlineDeviceIds())

                // Send key step, touch_tilt, command, input, and application ping over WebSocket.
                fun sendClientJson(json: String) {
                    out.write(encodeMaskedClientFrame(TvWebSocket.OPCODE_TEXT, json.toByteArray(StandardCharsets.UTF_8), fin = true))
                    out.flush()
                }
                sendClientJson("""{"type":"key","key":"right","count":3}""")
                sendClientJson("""{"type":"touch_tilt","nx":0.6,"ny":-0.3,"active":true}""")
                sendClientJson("""{"type":"command","action":"toggle"}""")
                sendClientJson("""{"type":"input","text":"海湾","submit":true}""")
                sendClientJson("""{"type":"ping","t":42}""")

                assertTrue("Expected server to process all WS frames", interactionsLatch.await(3, TimeUnit.SECONDS))
                assertEquals(listOf("right" to 3), keySteps.toList())
                assertEquals(listOf("toggle"), commands.toList())
                assertEquals(listOf("海湾" to true), inputs.toList())
                assertTrue(tilts.any { it.third && kotlin.math.abs(it.first - 0.6f) < 0.01f && kotlin.math.abs(it.second + 0.3f) < 0.01f })

                val pong = JSONObject(readServerTextFrame(input))
                assertEquals("pong", pong.getString("type"))
                assertEquals(42L, pong.getLong("t"))

                // Broadcast event arrives on WebSocket as JSON envelope.
                server.broadcastEvent("tick", JSONObject().put("positionMs", 15_000L).put("playing", true))
                val tick = JSONObject(readServerTextFrame(input))
                assertEquals("tick", tick.getString("type"))
                assertEquals(15_000L, tick.getJSONObject("data").getLong("positionMs"))

                // Disconnecting device clears tilt and removes device from onlineDeviceIds.
                server.disconnectDevice(device.id)
                assertTrue("Expected tilt reset on disconnect", tiltResetLatch.await(2, TimeUnit.SECONDS))
                assertFalse(device.id in server.onlineDeviceIds())
            }
        } finally {
            server.close()
            stagingDir.deleteRecursively()
        }
    }

    @Test fun pointerSmoothingBoundsAndStreamIsolation() {
        val key = TvConnectCrypto.generateSecretKey()
        val first = TvPointerStream("one", key)
        fun sample(dx: Number) = JSONObject().put("seq", 1).put("dx", dx).put("dy", -5000)
            .put("action", "move").put("smooth", 40)
            .put("sig", TvConnectCrypto.signRequest(key, "POINTER", "one/move/$dx/-5000/40", 1L))
        assertNull(first.accept(sample(5001)))
        assertNull(first.accept(sample(1.1)))
        assertNull(TvPointerStream("two", key).accept(sample(5000)))
        val event = requireNotNull(first.accept(sample(5000)))
        assertNull(first.accept(sample(5000)))
        val motion = TvPointerMotion()
        motion.move(event)
        assertTrue(motion.advance(16))
        assertTrue(motion.x > .5f && motion.x < 1f && motion.y > .01f && motion.y < .49f)
        motion.move(event)
        repeat(40) { motion.advance(16) }
        assertFalse(motion.advance(16))
        assertEquals(1f, motion.x)
        assertEquals(0f, motion.y)
        motion.center()
        assertEquals(.5f, motion.x)
        assertEquals(.5f, motion.y)
    }

    @Test fun liveLanHttpsPairsAndRejectsDowngradesAndUnverifiedPointerFrames() {
        val dir = Files.createTempDirectory("coda-tv-https-test").toFile()
        val prefs = InMemoryPrefs()
        val store = TvConnectStore(prefs)
        val received = CopyOnWriteArrayList<TvPointerEvent>()
        val server = TvConnectServer(
            store = store, stagingDir = dir, bindHost = "127.0.0.1",
            delegate = object : TvConnectServerDelegate {
                override val tvDisplayName = "TV"
                override val appVersion = "test"
                override fun readAsset(path: String): ByteArray? = null
                override fun buildStateSnapshot(onlineDeviceIds: Set<String>) = JSONObject()
                override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject) = JSONObject()
                override fun handleRemoteKey(device: TvPairedDevice, keyName: String) = false
                override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?) = false
                override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject) = JSONObject()
                override fun handlePointer(device: TvPairedDevice, connection: String, event: TvPointerEvent) { received += event }
                override fun onApprovalQueued(approval: TvPendingApproval) = Unit
                override fun onDeviceListChanged() = Unit
                override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit
            },
        )
        try {
            val ip = "127.0.0.1"
            val pair = TvConnectCrypto.generateEcdhKeyPair()
            val file = dir.resolve("tv.cer")
            val tls = TvLocalTls.identity(pair, file, setOf(ip))
            assertEquals(tls.fingerprint, TvLocalTls.identity(pair, file, setOf(ip)).fingerprint)
            val changed = TvLocalTls.identity(pair, file, setOf("192.168.1.4"))
            assertNotEquals(tls.fingerprint, changed.fingerprint)
            assertArrayEquals(pair.public.encoded, changed.certificate.publicKey.encoded)
            val http = server.start()
            val endpoint = requireNotNull(server.serveHttps(tls, 0))
            val host = "$ip:${endpoint.port}"
            val factory = okhttp3.tls.HandshakeCertificates.Builder().addTrustedCertificate(tls.certificate)
                .build().sslSocketFactory()
            fun open() = (factory.createSocket(ip, endpoint.port) as javax.net.ssl.SSLSocket).apply {
                soTimeout = 5000
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                startHandshake()
                assertTrue(session.protocol in setOf("TLSv1.2", "TLSv1.3"))
            }
            fun pairRequest(scheme: String) = open().use { sock ->
                val body = """{"pin":"${store.pairingPin.value}","deviceName":"Phone"}"""
                val head = "POST /api/pair HTTP/1.1\r\nHost: $host\r\nOrigin: $scheme://$host\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n"
                sock.getOutputStream().write((head + body).toByteArray())
                sock.getInputStream().bufferedReader().readText()
            }
            assertTrue(pairRequest("http").startsWith("HTTP/1.1 403"))
            val response = pairRequest("https")
            assertTrue(response.startsWith("HTTP/1.1 200"))
            val device = store.devices.value.single()
            assertEquals(device.id, JSONObject(response.substringAfter("\r\n\r\n")).getString("deviceId"))
            assertTrue(TvConnectStore(prefs).devices.value.single().tlsOnly)
            assertTrue(sendSignedJson(http, "$ip:$http", device.id, device.secretKey, "GET", "/api/state", null)
                .statusLine.contains("401"))
            val ts = System.currentTimeMillis() / 1000L
            val sig = TvConnectCrypto.signRequest(device.secretKey, "GET", "/api/ws", ts)
            fun Socket.upgrade(signature: String, scheme: String = "https"): String {
                val req = "GET /api/ws?d=${device.id}&ts=$ts&sig=$signature HTTP/1.1\r\n" +
                    "Host: $host\r\nOrigin: $scheme://$host\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"
                getOutputStream().write(req.toByteArray())
                return readHttpHeadRaw(getInputStream())
            }
            open().use { assertTrue(it.upgrade(sig, "http").startsWith("HTTP/1.1 403")) }
            open().use { assertTrue(it.upgrade("bad").startsWith("HTTP/1.1 401")) }
            open().use { sock ->
                assertTrue(sock.upgrade(sig).startsWith("HTTP/1.1 101"))
                val nonce = JSONObject(readServerTextFrame(sock.getInputStream())).getString("pointerNonce")
                val sampleSig = TvConnectCrypto.signRequest(device.secretKey, "POINTER", "$nonce/move/120/-40/35", 1L)
                val sample = """{"type":"pointer","action":"move","dx":120,"dy":-40,"smooth":35,"seq":1,"sig":"$sampleSig"}"""
                fun send(body: String) = sock.getOutputStream().write(
                    encodeMaskedClientFrame(TvWebSocket.OPCODE_TEXT, body.toByteArray(), true))
                send(sample.replace("120", "121"))
                send(sample)
                send(sample)
                send("""{"type":"ping","t":1}""")
                assertEquals("pong", JSONObject(readServerTextFrame(sock.getInputStream())).getString("type"))
                assertEquals(listOf(TvPointerEvent("move", 120, -40, 35)), received.toList())
            }
        } finally {
            server.close()
            dir.deleteRecursively()
        }
    }

    private fun encodeMaskedClientFrame(opcode: Int, payload: ByteArray, fin: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((if (fin) 0x80 else 0x00) or (opcode and 0x0F))
        when {
            payload.size <= 125 -> out.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                out.write(0x80 or 126)
                out.write((payload.size ushr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> throw IllegalArgumentException("Payload too large for test helper")
        }
        val mask = byteArrayOf(0x37, 0xFA.toByte(), 0x21, 0x3D)
        out.write(mask)
        for (i in payload.indices) {
            out.write(payload[i].toInt() xor mask[i and 3].toInt())
        }
        return out.toByteArray()
    }

    private fun readHttpHeadRaw(input: java.io.InputStream): String {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b == -1) break
            buf.write(b)
            matched = when {
                matched == 0 && b == '\r'.code -> 1
                matched == 1 && b == '\n'.code -> 2
                matched == 2 && b == '\r'.code -> 3
                matched == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return buf.toString(StandardCharsets.ISO_8859_1.name())
    }

    private fun readServerTextFrame(input: java.io.InputStream): String {
        val b0 = input.read()
        val b1 = input.read()
        assertEquals(0x81, b0)
        val len7 = b1 and 0x7F
        val len = when (len7) {
            126 -> (input.read() shl 8) or input.read()
            else -> len7
        }
        val payload = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(payload, off, len - off)
            assertTrue(r > 0)
            off += r
        }
        return String(payload, StandardCharsets.UTF_8)
    }

    private data class RawHttpResponse(val statusLine: String, val body: String)

    @Test
    fun remoteDiagnosticsAccessGatingAndRemoteLoginRoutes() {
        val prefs = InMemoryPrefs()
        val store = TvConnectStore(prefs)
        val staging = Files.createTempDirectory("coda-connect-diag-test").toFile()
        var diagGranted = false
        var lastSmsVerify: List<String>? = null
        var qrActive = false

        val delegate = object : TvConnectServerDelegate {
            override val tvDisplayName = "Coda TV Test"
            override val appVersion = "1.0-test"
            override fun readAsset(path: String): ByteArray? = null
            override fun buildStateSnapshot(onlineDeviceIds: Set<String>) = JSONObject().put("ok", true)
            override fun handleRemoteCommand(device: TvPairedDevice, action: String, params: JSONObject) = JSONObject().put("ok", true)
            override fun handleRemoteKey(device: TvPairedDevice, keyName: String) = true
            override suspend fun handleRemoteInput(device: TvPairedDevice, text: String, submit: Boolean, targetId: String?) = true
            override fun handleUpdateSettings(device: TvPairedDevice, json: JSONObject) = JSONObject().put("ok", true)
            override fun onApprovalQueued(approval: TvPendingApproval) = Unit
            override fun onDeviceListChanged() = Unit
            override fun onOnlineClientsChanged(onlineDeviceIds: Set<String>) = Unit

            override suspend fun handleDiagnosticsSummary(device: TvPairedDevice): JSONObject =
                JSONObject().put("ok", true).put("mode", "STANDARD").put("accessGranted", diagGranted)

            override fun handleDiagnosticsAccessRequest(device: TvPairedDevice): JSONObject =
                JSONObject().put("ok", true).put("granted", diagGranted).put("approvalId", "apr-diag-1")

            override fun handleDiagnosticsAccessRevoke(device: TvPairedDevice): JSONObject {
                diagGranted = false
                return JSONObject().put("ok", true).put("granted", false)
            }

            override fun hasDiagnosticsAccess(device: TvPairedDevice): Boolean = diagGranted

            override suspend fun handleDiagnosticsEntries(
                device: TvPairedDevice, query: String?, module: String?, level: String?, sinceMinutes: Long, limit: Int, offset: Int,
            ): JSONObject = JSONObject().put("ok", true).put("count", 1).put("entries", JSONArray().put(JSONObject().put("module", "TV")))

            override suspend fun handleDiagnosticsExport(
                device: TvPairedDevice, format: LogFormat, output: java.io.OutputStream, query: String?, module: String?, level: String?, sinceMinutes: Long,
            ): Int {
                output.write("PK\u0003\u0004mock-zip".toByteArray(StandardCharsets.ISO_8859_1))
                return 1
            }

            override fun handleDiagnosticsMode(device: TvPairedDevice, mode: String, minutes: Int): JSONObject =
                JSONObject().put("ok", true).put("mode", mode)

            override fun handleLoginQrStatus(): JSONObject =
                JSONObject().put("ok", true).put("active", qrActive).put("phase", if (qrActive) "waiting" else "idle")

            override fun handleLoginQrStart(device: TvPairedDevice, provider: String, channel: String?, showOnTv: Boolean): JSONObject {
                qrActive = true
                return JSONObject().put("ok", true).put("active", true).put("provider", provider).put("phase", "loading")
            }

            override fun handleLoginQrCancel(device: TvPairedDevice): JSONObject {
                qrActive = false
                return JSONObject().put("ok", true)
            }

            override suspend fun handleLoginSmsSend(device: TvPairedDevice, provider: String, country: String, phone: String): JSONObject =
                JSONObject().put("ok", true).put("retrySeconds", 60)

            override suspend fun handleLoginSmsVerify(device: TvPairedDevice, provider: String, country: String, phone: String, code: String): JSONObject {
                lastSmsVerify = listOf(provider, country, phone, code)
                return JSONObject().put("ok", true).put("approvalId", "apr-login-1")
            }
        }

        val server = TvConnectServer(store, staging, bindHost = "127.0.0.1", preferredPort = 0, delegate = delegate)
        try {
            val port = server.start()
            val host = "127.0.0.1:$port"
            val device = store.registerPairedDevice("Test Browser", "web")
            val secret = device.secretKey

            // 1. Summary works before grant, but entries & export must return 403 until TV approves.
            val sum1 = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/summary", null)
            assertTrue(sum1.statusLine.contains("200"))
            assertFalse(JSONObject(sum1.body).getBoolean("accessGranted"))

            val deniedEntries = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/entries", null)
            assertTrue(deniedEntries.statusLine.contains("403"))
            val deniedExport = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/export?format=zip", null)
            assertTrue(deniedExport.statusLine.contains("403"))

            // 2. Access request returns 202; once approved, entries & export succeed.
            val reqAccess = sendSignedJson(port, host, device.id, secret, "POST", "/api/diagnostics/access/request", JSONObject())
            assertTrue(reqAccess.statusLine.contains("202"))

            diagGranted = true
            val okEntries = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/entries?module=TV", null)
            assertTrue(okEntries.statusLine.contains("200"))
            assertEquals(1, JSONObject(okEntries.body).getInt("count"))

            val okExport = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/export?format=zip", null)
            assertTrue(okExport.statusLine.contains("200"))
            assertTrue(okExport.body.startsWith("PK"))

            // 3. Revoking immediately restores 403.
            val revoke = sendSignedJson(port, host, device.id, secret, "POST", "/api/diagnostics/access/revoke", JSONObject())
            assertTrue(revoke.statusLine.contains("200"))
            val deniedAgain = sendSignedJson(port, host, device.id, secret, "GET", "/api/diagnostics/entries", null)
            assertTrue(deniedAgain.statusLine.contains("403"))

            // 4. Remote QR start / status / cancel.
            val qrStart = sendSignedJson(port, host, device.id, secret, "POST", "/api/login/qr/start", JSONObject().put("provider", "netease"))
            assertTrue(qrStart.statusLine.contains("200"))
            assertTrue(JSONObject(qrStart.body).getBoolean("active"))
            val qrCancel = sendSignedJson(port, host, device.id, secret, "POST", "/api/login/qr/cancel", JSONObject())
            assertTrue(qrCancel.statusLine.contains("200"))
            val qrStatus = sendSignedJson(port, host, device.id, secret, "GET", "/api/login/qr/status", null)
            assertFalse(JSONObject(qrStatus.body).getBoolean("active"))

            // 5. Encrypted SMS send & verify require AES-256-GCM envelope and strict monotonic seq.
            val smsSend = sendEncryptedJson(
                port, host, device.id, secret, "/api/secure/login/sms/send", "login-sms-send", 1L,
                JSONObject().put("provider", "netease").put("country", "86").put("phone", "13800138000"),
            )
            assertTrue(smsSend.statusLine.contains("200"))
            val smsVerify = sendEncryptedJson(
                port, host, device.id, secret, "/api/secure/login/sms/verify", "login-sms-verify", 2L,
                JSONObject().put("provider", "netease").put("country", "86").put("phone", "13800138000").put("code", "123456"),
            )
            assertTrue(smsVerify.statusLine.contains("202"))
            assertEquals(listOf("netease", "86", "13800138000", "123456"), lastSmsVerify)

            // Replay of seq=2 must be rejected with 409.
            val replay = sendEncryptedJson(
                port, host, device.id, secret, "/api/secure/login/sms/verify", "login-sms-verify", 2L,
                JSONObject().put("provider", "netease").put("country", "86").put("phone", "13800138000").put("code", "123456"),
            )
            assertTrue(replay.statusLine.contains("409"))
        } finally {
            server.close()
            staging.deleteRecursively()
        }
    }

    private fun sendSignedJson(
        port: Int,
        host: String,
        deviceId: String,
        secret: ByteArray,
        method: String,
        path: String,
        body: JSONObject?,
    ): RawHttpResponse {
        val ts = System.currentTimeMillis() / 1000L
        val signPath = path.substringBefore('?')
        val sig = TvConnectCrypto.signRequest(secret, method, signPath, ts)
        val payload = body?.toString()?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)
        val head = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: $host\r\n")
            append("X-Coda-Device: $deviceId\r\n")
            append("X-Coda-Ts: $ts\r\n")
            append("X-Coda-Sig: $sig\r\n")
            if (body != null) append("Content-Type: application/json\r\n")
            append("Content-Length: ${payload.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        return sendRawHttp(port, head, extraBody = payload.takeIf { it.isNotEmpty() })
    }

    private fun sendEncryptedJson(
        port: Int,
        host: String,
        deviceId: String,
        secret: ByteArray,
        path: String,
        kind: String,
        seq: Long,
        payload: JSONObject,
    ): RawHttpResponse {
        val aad = "$deviceId:$seq:$kind"
        val env = TvConnectCrypto.encryptAesGcmText(secret, payload.toString(), aad)
        val body = JSONObject().put("seq", seq).put("iv", env.iv).put("ct", env.ct)
        return sendSignedJson(port, host, deviceId, secret, "POST", path, body)
    }

    private fun sendRawHttp(port: Int, requestHead: String, extraBody: ByteArray? = null): RawHttpResponse {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(requestHead.toByteArray(StandardCharsets.UTF_8))
            if (extraBody != null) out.write(extraBody)
            out.flush()
            val raw = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val input = socket.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                raw.write(buf, 0, n)
            }
            val text = raw.toString(StandardCharsets.UTF_8.name())
            val sep = text.indexOf("\r\n\r\n")
            val head = if (sep >= 0) text.substring(0, sep) else text
            val body = if (sep >= 0) text.substring(sep + 4) else ""
            val status = head.lineSequence().firstOrNull().orEmpty()
            return RawHttpResponse(status, body)
        }
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }
}
