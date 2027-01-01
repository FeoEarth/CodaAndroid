// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OptimizationRegressionTest {
    private fun verifiedAudio(tag: String) = OfficialAudio(
        url = URI("https://example.invalid/$tag.flac"),
        quality = AudioQuality.Lossless,
        bytes = 4_000_000L,
        verification = AudioVerification.Verified,
        sourceId = "opt-source",
        sourcePlatform = "wy",
    )

    @Test
    fun lxPlaybackCachePrioritizesPlaybackOverQueuedLowerPriorityWork() {
        LxPlaybackCache.clear()
        val blockersEntered = CountDownLatch(4)
        val releaseFirstBlocker = CountDownLatch(1)
        val releaseAllBlockers = CountDownLatch(1)
        val startedOrder = Collections.synchronizedList(mutableListOf<String>())
        val queuedPlaybackEntered = CountDownLatch(1)
        val pool = Executors.newCachedThreadPool()
        val source = "opt-prio-${System.nanoTime()}"
        try {
            // Occupy all 4 producer threads with Download-priority work.
            val blockers = (0 until 4).map { i ->
                pool.submit<OfficialAudio> {
                    LxPlaybackCache.share("$source|block-$i", source, LxRequestPriority.Download, {}) {
                        blockersEntered.countDown()
                        if (i == 0) {
                            assertTrue(releaseFirstBlocker.await(5, TimeUnit.SECONDS))
                        } else {
                            assertTrue(releaseAllBlockers.await(5, TimeUnit.SECONDS))
                        }
                        verifiedAudio("block-$i")
                    }
                }
            }
            assertTrue("All 4 producer threads should be occupied", blockersEntered.await(5, TimeUnit.SECONDS))

            // Queue a lower-priority Probe job first, then a higher-priority Playback job.
            val queuedProbe = pool.submit<OfficialAudio> {
                LxPlaybackCache.share("$source|probe", source, LxRequestPriority.Probe, {}) {
                    startedOrder.add("probe")
                    verifiedAudio("probe")
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (LxPlaybackCache.inFlightSubscriberCount("$source|probe") < 1 && System.nanoTime() < deadline) {
                Thread.yield()
            }

            val queuedPlayback = pool.submit<OfficialAudio> {
                LxPlaybackCache.share("$source|playback", source, LxRequestPriority.Playback, {}) {
                    startedOrder.add("playback")
                    queuedPlaybackEntered.countDown()
                    verifiedAudio("playback")
                }
            }
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (LxPlaybackCache.inFlightSubscriberCount("$source|playback") < 1 && System.nanoTime() < deadline2) {
                Thread.yield()
            }

            // Free a single producer slot: Playback must jump ahead of queued Probe.
            releaseFirstBlocker.countDown()
            assertTrue("Queued Playback should run first", queuedPlaybackEntered.await(5, TimeUnit.SECONDS))
            assertEquals("playback", startedOrder.first())

            releaseAllBlockers.countDown()
            blockers.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(verifiedAudio("playback"), queuedPlayback.get(5, TimeUnit.SECONDS))
            assertEquals(verifiedAudio("probe"), queuedProbe.get(5, TimeUnit.SECONDS))
        } finally {
            releaseFirstBlocker.countDown()
            releaseAllBlockers.countDown()
            pool.shutdownNow()
            LxPlaybackCache.clear()
        }
    }

    @Test
    fun codaWorkerShortCircuitsLogCallsWithoutBridgeRequest() {
        val prelude = File("src/main/assets/coda-host.js").readBytes()
        val bridgeMethods = CopyOnWriteArrayList<String>()
        val owner = ScheduledThreadPoolExecutor(1)
        val dir = Files.createTempDirectory("coda-log-noop").toFile()
        var worker: CodaWorker? = null
        try {
            dir.resolve("plugin.json").writeText(
                """{"coda":1,"id":"logdemo","name":"logdemo","main":"index.js","version":"1.0","sources":[{"id":"logdemo","name":"LogDemo","requires":["search@1"]}]}""",
            )
            dir.resolve("index.js").writeText(
                """
                module.exports.default = {
                  activate(coda) {
                    console.log('ignored', 1, 2);
                    console.warn('ignored');
                    console.error('ignored');
                    coda.log.debug('ignored');
                    coda.log.info('ignored');
                    coda.log.warn('ignored');
                    coda.log.error('ignored');
                    coda.sources.register({ id: 'logdemo', capabilities: { 'search@1': { ping() { return 'ok'; } } } });
                  }
                };
                """.trimIndent(),
            )
            val manifest = PluginManifest.parse(JSONObject(dir.resolve("plugin.json").readText()))
            val loadBytes = CodaWire.load(
                manifest,
                dir,
                JSONObject().put("platform", "android").put("language", "zh-Hans-CN")
                    .put("appVersion", BuildConfig.VERSION_NAME).put("deviceId", "dev"),
            )
            worker = owner.submit<CodaWorker> {
                CodaWorker(prelude, { _, _ -> }) { method, _, _ ->
                    bridgeMethods.add(method)
                    "{}"
                }
            }.get(5, TimeUnit.SECONDS)
            owner.submit {
                worker!!.run("load", loadBytes, System.nanoTime() + TimeUnit.SECONDS.toNanos(5))
            }.get(5, TimeUnit.SECONDS)
            assertFalse("coda-host.js/CodaWorker must not forward log calls to host bridge", "log" in bridgeMethods)
            assertTrue("sources.register should still reach the host bridge", "sources.register" in bridgeMethods)
        } finally {
            worker?.let { w -> runCatching { owner.submit { w.close() }.get(5, TimeUnit.SECONDS) } }
            owner.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun coverFlowWindowTransitionIsEnteringReflectsThresholdCleanly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val transition = CoverFlowWindowTransition(scope)
            assertFalse(transition.isEntering)
            transition.enterProgress.snapTo(0.25f)
            assertTrue(transition.isEntering)
            transition.enterProgress.snapTo(0.998f)
            assertTrue(transition.isEntering)
            transition.enterProgress.snapTo(1f)
            assertFalse(transition.isEntering)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun playerCoverAnchorsScalesLargePoseAroundCenterWithoutAffectingOtherSlots() {
        val anchors = PlayerCoverAnchors()
        val mini = CoverPose(Rect(20f, 700f, 60f, 740f), 6f)
        val large = CoverPose(Rect(50f, 140f, 350f, 440f), 12f, 26f)
        val panel = CoverPose(Rect(24f, 72f, 84f, 132f), 12f)
        @Suppress("UNCHECKED_CAST")
        val map = PlayerCoverAnchors::class.java.getDeclaredField("anchors").apply { isAccessible = true }
            .get(anchors) as MutableMap<CoverSlot, CoverPose>
        map[CoverSlot.Mini] = mini
        map[CoverSlot.Large] = large
        map[CoverSlot.Panel] = panel
        val scale = mutableFloatStateOf(0.74f)
        anchors.largeScale = scale

        val scaled = requireNotNull(anchors.pose(dockOrigin = null, open = 1f, panelProgress = 0f))
        assertEquals(large.bounds.center.x, scaled.bounds.center.x, 0.01f)
        assertEquals(large.bounds.center.y, scaled.bounds.center.y, 0.01f)
        assertEquals(large.bounds.width * 0.74f, scaled.bounds.width, 0.01f)
        assertEquals(large.bounds.height * 0.74f, scaled.bounds.height, 0.01f)

        // Panel and Mini endpoints remain unaffected.
        assertEquals(panel, anchors.pose(dockOrigin = null, open = 1f, panelProgress = 1f))
        scale.floatValue = 1f
        assertEquals(large, anchors.pose(dockOrigin = null, open = 1f, panelProgress = 0f))
    }

    @Test
    fun offlineStoreSkipsCleanReloadPersistAndDebouncesMarkPlayedWithoutEmittingIndexChanges() = runBlocking {
        val root = Files.createTempDirectory("coda-opt-offline").toFile()
        try {
            val firstWrites = AtomicInteger()
            val store1 = OfflineStore(root, onBeforePersistIndex = { firstWrites.incrementAndGet() })
            val track = Track("opt-track-1", "测试歌曲", "测试歌手", duration = 180_000L)
            val staged = store1.stagingFile("t1").apply { writeBytes(ByteArray(4096) { (it * 7).toByte() }) }
            store1.commit(
                scope = "scope-1",
                track = track,
                stagingFile = staged,
                meta = OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg", bytes = 4096L),
            )
            val indexJson = JSONObject(File(root, "index-v2.json").readText(Charsets.UTF_8))
            assertTrue("index-v2.json should record legacyMigrated=true", indexJson.optBoolean("legacyMigrated", false))

            // Clean reload must NOT rewrite index-v2.json.
            val reloadWrites = AtomicInteger()
            val store2 = OfflineStore(root, onBeforePersistIndex = { reloadWrites.incrementAndGet() })
            assertEquals(1, store2.records(listOf("scope-1")).size)
            assertEquals("Clean startup must not rewrite index-v2.json", 0, reloadWrites.get())

            // Probing with markPlayed=false must NOT write index-v2.json.
            val probeLease = requireNotNull(store2.acquireLease("scope-1", track.id, markPlayed = false))
            store2.releaseLease(probeLease.token)
            assertEquals("Probe lease must not persist index", 0, reloadWrites.get())

            // markPlayed writes once without emitting indexChanges, then debounces repeats within 60s.
            val emitted = AtomicInteger()
            val collector = launch(Dispatchers.Unconfined) {
                OfflineStore.indexChanges.collect { emitted.incrementAndGet() }
            }
            try {
                store2.markPlayed("scope-1", track.id)
                assertEquals("First markPlayed should persist lastPlayedAt once", 1, reloadWrites.get())
                store2.markPlayed("scope-1", track.id)
                assertEquals("Second markPlayed within 60s should be debounced", 1, reloadWrites.get())
                assertNull(withTimeoutOrNull(50L) { OfflineStore.indexChanges.first() })
                assertEquals("markPlayed must not emit indexChanges", 0, emitted.get())
            } finally {
                collector.cancel()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineMetadataStoreMissingTracksRespectsLimitAndInvalidatesLyricCache() {
        val root = Files.createTempDirectory("coda-opt-meta").toFile()
        try {
            val store = OfflineMetadataStore(root)
            val records = (1..5).map { idx ->
                val track = Track("m-$idx", "歌$idx", "歌手", duration = 200_000L)
                OfflineAudioRecord(
                    assetId = "asset-$idx",
                    scope = "scope-1",
                    track = track,
                    relativePath = "scope-1/m-$idx/audio.mp3",
                    meta = OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg", bytes = 1024L),
                    state = OfflineAudioState.Complete,
                )
            }
            val limited = store.missingMetadataTracks(records, limit = 2)
            assertEquals(2, limited.size)
            assertEquals(listOf("m-1", "m-2"), limited.map { it.trackId })

            // Save lyrics for m-1; cache must invalidate and exclude m-1.
            val track1 = records[0].track
            val selection = LyricSelection(
                source = LyricSource.Netease,
                recording = track1.lyricReference(),
                document = LyricDocument(listOf(LyricLine(1000L, "你好世界", duration = 2000L))),
                match = LyricMatch(100.0, LyricConfidence.Direct, 0L),
                quality = LyricQuality(1.0, 1.0, 1.0, 1.0, 1),
            )
            store.saveLyrics(track1.id, selection)
            val afterSave = store.missingMetadataTracks(records, limit = 2)
            assertEquals(listOf("m-2", "m-3"), afterSave.map { it.trackId })

            // GC removes unreferenced lyrics and invalidates cache.
            store.garbageCollect(emptyList())
            val afterGc = store.missingMetadataTracks(records, limit = 2)
            assertEquals(listOf("m-1", "m-2"), afterGc.map { it.trackId })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun audioTransferInlineHashesMatchFullFileDigestForFreshAndResumedDownloads() {
        val payload = ByteArray(16_384) { (it * 31 + 17).toByte() }
        val expectedSha256 = OfflineStore.sha256Hex(payload)
        val expectedMd5 = Hex.lower(MessageDigest.getInstance("MD5").digest(payload))

        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val worker = Thread {
            // 1) Fresh 200 OK full response (inline SHA-256 + MD5 path)
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nContent-Type: audio/flac\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(payload)
            }
            // 2) Resumed 206 Partial Content response (post-download hash fallback path)
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                assertTrue(headers.any { it.equals("Range: bytes=4096-", ignoreCase = true) })
                val remainder = payload.copyOfRange(4096, payload.size)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 4096-${payload.size - 1}/${payload.size}\r\n" +
                        "Content-Length: ${remainder.size}\r\nContent-Type: audio/flac\r\nConnection: close\r\n\r\n").toByteArray(),
                )
                out.write(remainder)
            }
        }.apply { start() }

        val dir = Files.createTempDirectory("coda-opt-transfer").toFile()
        try {
            val resource = DownloadResource(
                uri = URI("http://fixture.test:${server.localPort}/song.flac"),
                bytes = payload.size.toLong(),
                md5 = expectedMd5,
                quality = AudioQuality.Lossless,
                fileId = "song.flac",
            )
            val freshPart = File(dir, "fresh.part")
            val freshResult = runBlocking {
                AudioTransfer(resource, freshPart, mediaHttpClient = loopbackTestHttpClient()).downloadDetailed {}
            }
            assertEquals(expectedSha256, freshResult.sha256)
            assertEquals(expectedMd5, freshResult.md5)
            assertArrayEquals(payload, freshPart.readBytes())

            val resumedPart = File(dir, "resumed.part").apply { writeBytes(payload.copyOf(4096)) }
            val resumedResult = runBlocking {
                AudioTransfer(resource, resumedPart, mediaHttpClient = loopbackTestHttpClient()).downloadDetailed {}
            }
            assertEquals(expectedSha256, resumedResult.sha256)
            assertEquals(expectedMd5, resumedResult.md5)
            assertArrayEquals(payload, resumedPart.readBytes())
        } finally {
            dir.deleteRecursively()
            server.close()
            worker.join(5_000)
        }
    }

    @Test
    fun pluginCookiesCachesReadsSkipsNoopWritesAndPluginDataPreservesOtherSections() {
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        var persisted = JSONArray()
        var failNextWrite = false
        val url = "https://api.example.com/v1/song".toHttpUrl()
        val cookies = PluginCookies(
            read = {
                reads.incrementAndGet()
                JSONArray(persisted.toString())
            },
            write = { array ->
                writes.incrementAndGet()
                if (failNextWrite) throw IllegalStateException("disk full")
                persisted = JSONArray(array.toString())
            },
            allowed = { it == "example.com" || it.endsWith(".example.com") },
            now = { 1_000_000L },
        )

        // Repeated header reads hit the in-memory cache after the initial load.
        assertNull(cookies.header(url))
        assertNull(cookies.header(url))
        assertEquals(1, reads.get())

        // Receiving a new cookie writes once; receiving the identical cookie skips write.
        val headerLine = "sid=abc123; Domain=example.com; Path=/; Expires=Wed, 21 Oct 2037 07:28:00 GMT"
        cookies.receive(url, listOf(headerLine))
        assertEquals(1, writes.get())
        assertEquals("sid=abc123", cookies.header(url))
        cookies.receive(url, listOf(headerLine))
        assertEquals("Identical Set-Cookie must not trigger a vault write", 1, writes.get())
        assertEquals(1, reads.get())

        // Failed write invalidates cache so next read reloads durable state.
        failNextWrite = true
        assertThrows(IllegalStateException::class.java) {
            cookies.receive(url, listOf("sid=changed; Domain=example.com; Path=/; Expires=Wed, 21 Oct 2037 07:28:00 GMT"))
        }
        failNextWrite = false
        assertEquals("sid=abc123", cookies.header(url))
        assertEquals(2, reads.get())

        // PluginData.edit skips no-op writes and preserves untouched sections.
        val saves = AtomicInteger()
        var savedDoc = JSONObject().put("storage", JSONObject().put("token", "keep-me"))
        val data = PluginData(savedDoc) { doc ->
            saves.incrementAndGet()
            savedDoc = doc
        }
        data.edit("cookies") { it.put("jar", JSONArray().put("c1")) }
        assertEquals(1, saves.get())
        assertEquals("keep-me", savedDoc.getJSONObject("storage").getString("token"))
        data.edit("cookies") { it.put("jar", JSONArray().put("c1")) }
        assertEquals("Unchanged section edit must skip save()", 1, saves.get())
    }
}
