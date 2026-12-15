package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue

class DownloadHybridAndPrefetchTest {

    @Test
    fun media3CacheLeaseTrackerDefersEvictionUntilFinalRelease() {
        val tracker = Media3CacheLeaseTracker()
        val key = "netease:123:lossless"

        val token1 = tracker.acquire(key)
        val token2 = tracker.acquire(key)
        assertTrue(tracker.isPinned(key))

        // Requesting eviction while pinned returns false (deferred, not immediate)
        assertFalse(tracker.requestEvict(key))

        // Releasing first pin still holds second pin -> returns null (still pinned)
        assertNull(tracker.release(token1))
        assertTrue(tracker.isPinned(key))

        // Idempotent duplicate release of token1 does not prematurely unpin
        assertNull(tracker.release(token1))
        assertTrue(tracker.isPinned(key))

        // Final release returns deferred key exactly once
        assertEquals(key, tracker.release(token2))
        assertFalse(tracker.isPinned(key))
        // Unpinned key can now be evicted immediately
        assertTrue(tracker.requestEvict(key))
    }

    @Test
    fun aNewLeaseDoesNotCancelAnAlreadyRequestedDeferredEviction() {
        val tracker = Media3CacheLeaseTracker()
        val key = "coda-official|stale-resource"
        val original = tracker.acquire(key)
        assertFalse(tracker.requestEvict(key))

        val overlapping = tracker.acquire(key)
        assertNull(tracker.release(original))
        assertTrue(tracker.isPinned(key))
        assertEquals("the last release still completes the explicit eviction", key, tracker.release(overlapping))
        assertFalse(tracker.isPinned(key))
    }

    @Test
    fun offlineStoreVerifyIntegrityDetectsTruncationAndDeepHashCorruption() = runBlocking {
        val root = Files.createTempDirectory("offline-integrity-test").toFile()
        try {
            val store = OfflineStore(root)
            store.ensureLoaded()
            val scope = "netease:42"
            val track = Track("1001", "Integrity Song", "Artist", duration = 180_000L)
            val payload = ByteArray(2048) { (it * 13 + 5).toByte() }
            val sha256 = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
            val staged = store.stagingFile("integrity-1").apply { writeBytes(payload) }
            val meta = OfflineAudioQualityMeta(
                quality = AudioQuality.Lossless,
                mime = "audio/flac",
                bytes = payload.size.toLong(),
                durationMs = 180_000L,
                sha256 = sha256,
            )
            val committed = store.commit(scope, track, staged, meta)

            // Valid file passes both fast length check and deep SHA-256 hash check
            assertTrue(store.verifyIntegrity(scope, track.id, deepHash = false))
            assertTrue(store.verifyIntegrity(scope, track.id, deepHash = true))

            // Corrupt 1 byte while keeping exact file length -> fast check passes, deep hash detects & marks Missing
            val audioFile = File(store.rootDir, committed.relativePath)
            val corrupted = payload.copyOf().also { it[100] = (it[100].toInt() xor 0xFF).toByte() }
            audioFile.writeBytes(corrupted)
            assertTrue(store.verifyIntegrity(scope, track.id, deepHash = false))
            assertFalse(store.verifyIntegrity(scope, track.id, deepHash = true))
            assertNull(store.record(scope, track.id))

            // Re-commit and test truncation detection on fast check
            val staged2 = store.stagingFile("integrity-2").apply { writeBytes(payload) }
            val committed2 = store.commit(scope, track, staged2, meta)
            File(store.rootDir, committed2.relativePath).writeBytes(payload.copyOf(512))
            assertFalse(store.verifyIntegrity(scope, track.id, deepHash = false))
            assertNull(store.record(scope, track.id))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun audioTransferBlocksUnsafeRedirectsAndRecoversFrom206LengthMismatch() = runBlocking {
        // Redirect safety checks
        assertTrue(AudioTransfer.isSafeRedirectTarget(URI("https://cdn.example.com/a.flac"), requireHttps = true))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("http://cdn.example.com/a.flac"), requireHttps = true))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("http://127.0.0.1/a.flac"), requireHttps = false))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("https://10.1.2.3/a.flac"), requireHttps = true))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("https://[::1]/a.flac"), requireHttps = true))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("file:///etc/passwd"), requireHttps = false))
        assertFalse(AudioTransfer.isSafeRedirectTarget(URI("https:///no-host"), requireHttps = true))

        // HTTP 206 Content-Length mismatch recovery
        val payload = ByteArray(1024) { ((it * 11 + 1) and 0xFF).toByte() }
        val requests = LinkedBlockingQueue<List<String>>()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val worker = Thread {
            // Request 1: client resumes at offset 256, server responds 206 with mismatched Content-Length (500 instead of 768)
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine)
                    .takeWhile(String::isNotEmpty).toList()
                requests.offer(headers)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes 256-1023/1024\r\n" +
                        "Content-Length: 500\r\n" +
                        "ETag: \"v1\"\r\n" +
                        "Content-Type: audio/flac\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.write(payload, 256, 500)
            }
            // Request 2: after detecting mismatch, AudioTransfer restarts cleanly from byte 0
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine)
                    .takeWhile(String::isNotEmpty).toList()
                requests.offer(headers)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Length: 1024\r\n" +
                        "ETag: \"v1\"\r\n" +
                        "Content-Type: audio/flac\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.write(payload)
            }
        }
        worker.start()
        val tempDir = Files.createTempDirectory("transfer-206-test").toFile()
        try {
            val partial = File(tempDir, "audio.part").apply { writeBytes(payload.copyOf(256)) }
            val resource = DownloadResource(
                uri = URI("http://fixture.test:${server.localPort}/song.flac"),
                bytes = 1024L,
                md5 = null,
                quality = AudioQuality.Lossless,
            )
            val fp = AudioTransfer.defaultFingerprint(resource)
            File(tempDir, "${partial.name}.meta.json").writeText(
                TransferResumeState(
                    fingerprint = fp,
                    expectedBytes = 1024L,
                    etag = "\"v1\"",
                    contentType = "audio/flac",
                ).toJson().toString()
            )
            val result = AudioTransfer(
                resource, partial, fp, mediaHttpClient = loopbackTestHttpClient(),
            ).downloadDetailed {}
            worker.join(3_000)

            assertEquals(1024L, result.bytes)
            assertArrayEquals(payload, partial.readBytes())
            val firstReq = requests.poll()
            val secondReq = requests.poll()
            assertNotNull(firstReq)
            assertNotNull(secondReq)
            assertTrue(firstReq!!.any { it.startsWith("Range: bytes=256-", ignoreCase = true) })
            assertTrue(secondReq!!.none { it.startsWith("Range:", ignoreCase = true) })
        } finally {
            server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun queuePrefetchEngineEnforcesBudgetGenerationAndNetworkPolicy() = runBlocking {
        // Network & power-save policy
        val wifi = DownloadNetworkState(connected = true, metered = false, constrained = false, known = true)
        val cellular = DownloadNetworkState(connected = true, metered = true, constrained = false, known = true)
        val constrained = DownloadNetworkState(connected = true, metered = false, constrained = true, known = true)
        val offline = DownloadNetworkState(connected = false, metered = false, constrained = false, known = true)
        assertTrue(QueuePrefetchEngine.permits(wifi, powerSaveMode = false))
        assertFalse(QueuePrefetchEngine.permits(wifi, powerSaveMode = true))
        assertFalse(QueuePrefetchEngine.permits(cellular, powerSaveMode = false))
        assertFalse(QueuePrefetchEngine.permits(constrained, powerSaveMode = false))
        assertFalse(QueuePrefetchEngine.permits(offline, powerSaveMode = false))

        // Per-track cache budget check (must be <= maxPerTrack and <= budget / 2)
        assertTrue(QueuePrefetchEngine.canCacheTrack(10_000_000L, cacheBudgetBytes = 40_000_000L, maxPerTrackBytes = 32_000_000L))
        assertFalse(QueuePrefetchEngine.canCacheTrack(25_000_000L, cacheBudgetBytes = 40_000_000L, maxPerTrackBytes = 32_000_000L))
        assertFalse(QueuePrefetchEngine.canCacheTrack(35_000_000L, cacheBudgetBytes = 100_000_000L, maxPerTrackBytes = 32_000_000L))

        // Window limits, pending-download skipping, already-cached accounting, and network-error stop
        val engine = QueuePrefetchEngine(QueuePrefetchLimits(maxTracks = 3, maxWindowBytes = 10_000L, maxPerTrackBytes = 8_000L))
        val t1 = Track("1", "T1", "A")
        val t2 = Track("2", "T2", "A")
        val t3 = Track("3", "T3", "A")
        val t4 = Track("4", "T4", "A")
        val req = QueuePrefetchRequest(
            currentTrackId = "0",
            upcoming = listOf(t1, t2, t3, t4),
            preference = PlaybackPreference(AudioQuality.Lossless, highest = false),
            pendingDownloadTrackIds = setOf("2"), // t2 is actively downloading -> must be skipped
        )
        val ticket = requireNotNull(engine.beginWindow(req))
        val attempted = mutableListOf<String>()
        engine.runWindow(req, ticket, isDownloaded = { false }) { track, remaining, _ ->
            attempted += track.id
            when (track.id) {
                "1" -> {
                    assertEquals(10_000L, remaining)
                    PrefetchTrackOutcome.AlreadyCached(6_000L)
                }
                "3" -> {
                    assertEquals(4_000L, remaining)
                    PrefetchTrackOutcome.Prefetched(3_500L)
                }
                else -> PrefetchTrackOutcome.Prefetched(1_000L)
            }
        }
        // Only t1 and t3 attempted: t2 skipped (pending download), t4 excluded by maxTracks=3
        assertEquals(listOf("1", "3"), attempted)
        assertEquals(listOf("3"), engine.completedTrackIds)

        // Network failure stops remaining tracks in the window
        val req2 = req.copy(currentTrackId = "10", pendingDownloadTrackIds = emptySet())
        val ticket2 = requireNotNull(engine.beginWindow(req2))
        val attempted2 = mutableListOf<String>()
        engine.runWindow(req2, ticket2, isDownloaded = { false }) { track, _, _ ->
            attempted2 += track.id
            PrefetchTrackOutcome.NetworkFailed
        }
        assertEquals(listOf("1"), attempted2)

        // Generation fencing invalidates previous ticket
        val stale = ticket2
        engine.cancel()
        assertFalse(engine.isCurrent(stale))
    }

    @Test
    fun downloadSchedulePolicySelectsUidtVsWorkManagerAccurately() {
        // Pre-Android 14 -> always WorkManagerForeground
        assertEquals(
            DownloadBackend.WorkManagerForeground,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 33,
                userInitiated = true,
                appInForeground = true,
                taskCount = 5,
                estimatedTotalBytes = 100_000_000L,
                requestedQuality = AudioQuality.Lossless,
                alwaysHighest = true,
            ),
        )

        // Android 14+ user-initiated foreground batch / lossless / >= 12MB -> UIDT
        assertEquals(
            DownloadBackend.Uidt,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 34,
                userInitiated = true,
                appInForeground = true,
                taskCount = 1,
                estimatedTotalBytes = 25_000_000L,
                requestedQuality = AudioQuality.Lossless,
                alwaysHighest = false,
            ),
        )
        assertEquals(
            DownloadBackend.Uidt,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 36,
                userInitiated = true,
                appInForeground = true,
                taskCount = 3,
                estimatedTotalBytes = 9_000_000L,
                requestedQuality = AudioQuality.Standard,
                alwaysHighest = false,
            ),
        )

        // Android 14+ short single standard task (< 12MB, !alwaysHighest) -> WorkManager
        assertEquals(
            DownloadBackend.WorkManager,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 34,
                userInitiated = true,
                appInForeground = true,
                taskCount = 1,
                estimatedTotalBytes = 4_000_000L,
                requestedQuality = AudioQuality.Standard,
                alwaysHighest = false,
            ),
        )

        // Android 14+ background recovery or non-user-initiated -> WorkManager (never UIDT from background)
        assertEquals(
            DownloadBackend.WorkManager,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 35,
                userInitiated = false,
                appInForeground = true,
                taskCount = 5,
                estimatedTotalBytes = 120_000_000L,
                requestedQuality = AudioQuality.Lossless,
                alwaysHighest = true,
            ),
        )
        assertEquals(
            DownloadBackend.WorkManager,
            DownloadSchedulePolicy.selectBackend(
                sdkInt = 35,
                userInitiated = true,
                appInForeground = false,
                taskCount = 5,
                estimatedTotalBytes = 120_000_000L,
                requestedQuality = AudioQuality.Lossless,
                alwaysHighest = true,
            ),
        )
    }

    @Test
    fun downloadNotificationFormatterAggregatesBatchProgressAndStates() {
        assertNull(DownloadNotificationFormatter.summarize(emptyList()))

        val t1 = DownloadTaskRecord(
            id = "netease:1:101",
            scope = "netease:1",
            track = Track("101", "晴天", "周杰伦"),
            requestedQuality = AudioQuality.Lossless,
            alwaysHighest = false,
            status = DownloadStatus.Downloading,
            receivedBytes = 10_000_000L,
            expectedBytes = 25_000_000L,
            speedBytesPerSec = 2_000_000L,
        )
        val single = requireNotNull(DownloadNotificationFormatter.summarize(listOf(t1)))
        assertFalse(single.isBatch)
        assertTrue(single.ongoing)
        assertEquals(40, single.percent)
        assertEquals("40%", single.chipText)
        assertEquals(7L, single.etaSeconds) // (25M - 10M) / 2M = 7
        assertEquals("正在下载 · 晴天", DownloadNotificationFormatter.formatTitle(single))
        val singleContent = DownloadNotificationFormatter.formatContentText(single)
        assertTrue(singleContent.contains("40%"))
        assertTrue(singleContent.contains("MB/s"))
        assertTrue(singleContent.contains("剩余 7秒"))

        // Batch aggregation: 1 downloading + 1 queued + 1 paused
        val t2 = t1.copy(
            id = "netease:1:102",
            track = Track("102", "七里香", "周杰伦"),
            status = DownloadStatus.Queued,
            receivedBytes = 0L,
            expectedBytes = 25_000_000L,
            speedBytesPerSec = 0L,
        )
        val t3 = t1.copy(
            id = "netease:1:103",
            track = Track("103", "夜曲", "周杰伦"),
            status = DownloadStatus.Paused,
            receivedBytes = 0L,
            expectedBytes = 0L,
            speedBytesPerSec = 0L,
        )
        val batch = requireNotNull(DownloadNotificationFormatter.summarize(listOf(t1, t2, t3)))
        assertTrue(batch.isBatch)
        assertTrue(batch.ongoing)
        assertEquals(3, batch.totalCount)
        assertEquals(20, batch.percent) // 10M / 50M
        assertTrue(DownloadNotificationFormatter.formatTitle(batch).contains("正在下载 2 首歌曲（共 3 项）"))

        // Failed-only state
        val failedOnly = requireNotNull(
            DownloadNotificationFormatter.summarize(listOf(t1.copy(status = DownloadStatus.Failed, speedBytesPerSec = 0L)))
        )
        assertFalse(failedOnly.ongoing)
        assertTrue(failedOnly.hasFailedOnly)
        assertEquals("失败", failedOnly.chipText)
    }

    @Test
    fun downloadCatalogStorePersistsCollectionsAlongsideTasks() {
        val dir = Files.createTempDirectory("catalog-collections-test").toFile()
        try {
            val store = DownloadCatalogStore(dir)
            val collection = DownloadCollectionRecord(
                id = "netease:playlists:998877",
                title = "深夜循环",
                provider = MusicProvider.Netease,
                kind = CatalogKind.Playlists,
                trackIds = listOf("101", "102", "103"),
                savedAt = 1_700_000_000_000L,
            )
            val catalog = DownloadCatalog(
                version = 1,
                revision = 3L,
                tasks = emptyList(),
                collections = listOf(collection),
            )
            store.save(catalog)

            val loaded = DownloadCatalogStore(dir).load()
            assertEquals(3L, loaded.revision)
            assertEquals(1, loaded.collections.size)
            assertEquals(collection, loaded.collections.first())
        } finally {
            dir.deleteRecursively()
        }
    }
}
