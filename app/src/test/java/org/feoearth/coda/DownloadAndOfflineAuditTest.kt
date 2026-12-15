package org.feoearth.coda

import androidx.work.WorkInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue

class DownloadAndOfflineAuditTest {

    @Test
    fun platformDownloadRejectsLoopbackDnsBeforeConnecting() {
        val dir = Files.createTempDirectory("coda-private-download").toFile()
        try {
            val resource = DownloadResource(URI("http://127.0.0.1:9/private.flac"), bytes = 1L)
            val error = runCatching {
                runBlocking { AudioTransfer(resource, File(dir, "private.part")).downloadDetailed {} }
            }.exceptionOrNull()
            assertTrue("Private IP literals must be rejected before connecting, got $error", error is InvalidAudioTransfer)
            assertThrows(UnknownHostException::class.java) { lxPublicDns.lookup("localhost") }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun exactDownloadIdentitySurvivesSignedUrlRefreshOnlyWithStableContentId() {
        val md5 = "0123456789abcdef0123456789abcdef"
        val first = DownloadResource(
            uri = URI("https://cdn.example/song.flac?token=old"), bytes = 25_000_000L,
            md5 = md5, quality = AudioQuality.Lossless, mime = "audio/flac",
            durationMs = 240_000L, fileId = md5,
        )
        val refreshed = first.copy(uri = URI("https://cdn.example/song.flac?token=new"))
        assertEquals(downloadResourceIdentity(first), downloadResourceIdentity(refreshed))
        assertNotEquals(downloadResourceIdentity(first), downloadResourceIdentity(first.copy(md5 = "f".repeat(32), fileId = "f".repeat(32))))

        val addressOnly = DownloadResource(uri = URI("https://cdn.example/song.flac?token=old"), bytes = 1L)
        assertTrue(hasStableDownloadResourceIdentity(first))
        assertFalse(hasStableDownloadResourceIdentity(addressOnly))
        assertNotEquals(downloadResourceIdentity(addressOnly), downloadResourceIdentity(
            addressOnly.copy(uri = URI("https://cdn.example/song.flac?token=new")),
        ))
    }

    @Test
    fun urlDerivedCustomIdentityCannotBePinnedButStableIdentityCanAndAutomaticRemainsAvailable() {
        val url = URI("https://cdn.example/song.flac?token=ephemeral")
        val urlDerived = OfficialAudio(
            url = url,
            quality = AudioQuality.Lossless,
            fileId = customPlaybackResourceId(url),
            sourceId = "custom-source-1", verification = AudioVerification.Verified
        )
        assertFalse(hasStableDownloadResourceIdentity(urlDerived))
        assertFalse(hasStableDownloadResourceIdentity(urlDerived.copy(fileId = url.rawPath)))

        val unstableOption = DownloadProbeOption(
            quality = AudioQuality.Lossless,
            sourceId = "custom-source-1",
            sourceName = "Third party",
            provider = MusicProvider.QQ,
            sourceRevision = "revision-1",
            matchedTrackId = "qq:42",
            requestedToken = "flac",
            resourceIdentity = audioResourceIdentity(urlDerived),
            fileId = urlDerived.fileId,
            exactSelectable = false,
        )
        assertSame(unstableOption, chooseDownloadProbeOption(
            listOf(unstableOption), AudioQuality.Lossless, highest = false,
        ))
        val noPin = unstableOption.selection(DownloadSelectionMode.Exact)
        assertEquals(DownloadSelectionMode.Source, noPin.mode)
        assertEquals(MusicProvider.QQ, noPin.provider)
        assertNull(noPin.resourceIdentity)

        val stableAudio = urlDerived.copy(fileId = "script-content-id")
        assertTrue(hasStableDownloadResourceIdentity(stableAudio))
        val stableOption = unstableOption.copy(
            resourceIdentity = audioResourceIdentity(stableAudio),
            fileId = stableAudio.fileId,
            exactSelectable = true,
        )
        val exactPin = stableOption.selection(DownloadSelectionMode.Exact)
        assertEquals(DownloadSelectionMode.Exact, exactPin.mode)
        assertEquals(stableOption.resourceIdentity, exactPin.resourceIdentity)
    }

    @Test
    fun sourceOnlyPinRemainsPlatformFlexibleUntilTheScriptResolvesAnActualPlatform() {
        val sourceOnly = DownloadSourceSelection(
            mode = DownloadSelectionMode.Source,
            sourceId = "custom-source-1",
            sourceRevision = "revision-2",
        )
        val normalized = requireNotNull(normalizeCustomSourceSelection(
            sourceOnly, MusicProvider.Netease, setOf("tx"),
        ))
        assertNull(normalized.provider)
        assertEquals(MusicProvider.QQ, resolveCustomDownloadPlatform(setOf("tx"), null, MusicProvider.Netease))
        assertNull(normalizeCustomSourceSelection(
            sourceOnly.copy(provider = MusicProvider.Netease), MusicProvider.Netease, setOf("tx"),
        ))

        val option = DownloadProbeOption(
            quality = AudioQuality.HiRes,
            sourceId = "custom-source-1",
            sourceName = "Third party",
            provider = MusicProvider.QQ,
            sourceRevision = normalized.sourceRevision,
            exactSelectable = false,
        )
        val taskSelection = option.selection(DownloadSelectionMode.Source)
        val track = Track("123", "Title", "Artist")
        val task = DownloadTaskRecord(
            id = DownloadTaskRecord.taskId(OfflineScope.CUSTOM_SOURCE, track.id),
            scope = OfflineScope.CUSTOM_SOURCE,
            track = track,
            requestedQuality = option.quality,
            alwaysHighest = false,
            selection = taskSelection,
        )
        val restored = requireNotNull(DownloadTaskRecord.fromJson(task.toJson()))
        assertEquals(MusicProvider.QQ, restored.selection.provider)
        assertEquals("custom-source-1", restored.selection.sourceId)
        assertEquals(MusicProvider.Netease, restored.track.playbackProvider)

        val flexibleRestored = requireNotNull(DownloadTaskRecord.fromJson(task.copy(selection = normalized).toJson()))
        assertNull(flexibleRestored.selection.provider)
        assertEquals("custom-source-1", flexibleRestored.selection.sourceId)

        val replacement = task.copy(replaceExisting = true, replacementSourceScope = "netease-account-1")
        assertEquals(
            "netease-account-1",
            requireNotNull(DownloadTaskRecord.fromJson(replacement.toJson())).replacementSourceScope,
        )
    }

    @Test
    fun automaticTaskUsesCustomPlaceholderBeforeOfficialScopeWhenCustomSourcesAreEnabled() {
        assertEquals(
            OfflineScope.CUSTOM_SOURCE,
            automaticDownloadPlaceholderScope(true, "netease-account-1"),
        )
        assertEquals(
            "netease-account-1",
            automaticDownloadPlaceholderScope(false, "netease-account-1"),
        )
        assertEquals(
            "qq-account-1",
            automaticDownloadPlaceholderScope(false, null, listOf("qq-account-1")),
        )
        assertNull(automaticDownloadPlaceholderScope(false, null))
    }

    @Test
    fun sourceOnlyDownloadVerifiesTheResolvedPlatformAgainstDeclaredCapabilities() {
        assertTrue(resolvedCustomDownloadPlatformAllowed(setOf("tx"), null, MusicProvider.QQ))
        assertFalse(resolvedCustomDownloadPlatformAllowed(setOf("wy"), null, MusicProvider.QQ))
        assertFalse(resolvedCustomDownloadPlatformAllowed(setOf("tx", "wy"), MusicProvider.Netease, MusicProvider.QQ))
        assertFalse(resolvedCustomDownloadPlatformAllowed(setOf("tx"), null, null))
    }

    @Test
    fun offlineAssetIdentityUsesResolvedCustomSourcePlatform() {
        val track = Track("123", "Title", "Artist")
        val metadata = OfflineAudioQualityMeta(
            quality = AudioQuality.HiRes,
            sourceId = "custom-source-1",
            sourcePlatform = MusicProvider.QQ,
        )

        assertEquals(MusicProvider.QQ, offlineAudioIdentityProvider(OfflineScope.CUSTOM_SOURCE, track, metadata))
        assertEquals(MusicProvider.Netease, offlineAudioIdentityProvider(
            OfflineScope.CUSTOM_SOURCE, track, metadata.copy(sourcePlatform = null),
        ))
    }

    @Test
    fun exactDownloadSelectionRoundTripsAllPinnedIdentityAndMediaFacts() {
        val selection = DownloadSourceSelection(
            mode = DownloadSelectionMode.Exact,
            sourceId = "custom-source-1",
            provider = MusicProvider.Netease,
            sourceRevision = "revision-3",
            matchedTrackId = "netease:123",
            requestedToken = "flac_24bit",
            resourceIdentity = "resource-sha256",
            actualQuality = AudioQuality.HiRes,
            mime = "audio/flac",
            bitrate = 2_000_000,
            estimatedBitrate = false,
            sampleRate = 96_000,
            bitDepth = 24,
            channels = 2,
            bytes = 75_000_000L,
            durationMs = 240_000L,
            fileId = "stable-file-id",
        )
        assertEquals(selection, DownloadSourceSelection.fromJson(selection.toJson()))
        val task = DownloadTaskRecord(
            id = DownloadTaskRecord.taskId(OfflineScope.CUSTOM_SOURCE, "netease:123"),
            scope = OfflineScope.CUSTOM_SOURCE,
            track = Track("netease:123", "Title", "Artist"),
            requestedQuality = AudioQuality.HiRes,
            alwaysHighest = false,
            selection = selection,
        )
        val restored = requireNotNull(DownloadTaskRecord.fromJson(task.toJson()))
        assertEquals(task.scope, restored.scope)
        assertEquals(task.track.id, restored.track.id)
        assertEquals(selection, restored.selection)
    }

    @Test
    fun automaticDownloadPickerChoosesBestVerifiedSourceAndStrictRequestedTier() {
        val official = DownloadProbeOption(
            quality = AudioQuality.Lossless, sourceName = "Official", provider = MusicProvider.Netease,
            resourceIdentity = "official-resource", exactSelectable = true,
        )
        val custom = DownloadProbeOption(
            quality = AudioQuality.HiRes, sourceId = "custom-source-1", sourceName = "Third party",
            provider = MusicProvider.Netease, resourceIdentity = "custom-resource", exactSelectable = true,
        )
        assertSame(custom, chooseDownloadProbeOption(listOf(official, custom), AudioQuality.Lossless, highest = true))
        assertSame(official, chooseDownloadProbeOption(listOf(custom, official), AudioQuality.Lossless, highest = false))
        assertEquals(DownloadSelectionMode.Resolved, requireNotNull(
            chooseDownloadProbeOption(listOf(official), AudioQuality.Lossless, highest = false),
        ).selection(DownloadSelectionMode.Resolved).mode)
    }

    @Test
    fun automaticCandidateBindsTheWinningCrossPlatformScopeAndIdentity() {
        val official = AutomaticDownloadCandidate(
            scope = "netease-account-1",
            provider = MusicProvider.Netease,
            resource = DownloadResource(
                uri = URI("https://official.example/lossless.flac"), bytes = 30_000_000L,
                quality = AudioQuality.Lossless, md5 = "a".repeat(32), sourcePlatform = MusicProvider.Netease,
                matchedTrackId = "netease:matched-123",
            ),
            selection = DownloadSourceSelection(
                mode = DownloadSelectionMode.Resolved, provider = MusicProvider.Netease,
                matchedTrackId = "netease:matched-123",
                resourceIdentity = "official-identity",
            ),
        )
        val custom = AutomaticDownloadCandidate(
            scope = OfflineScope.CUSTOM_SOURCE,
            provider = MusicProvider.QQ,
            resource = DownloadResource(
                uri = URI("https://custom.example/hires.flac"), bytes = 52_000_000L,
                quality = AudioQuality.HiRes, fileId = "custom-content-id", scriptId = "source-a",
                sourcePlatform = MusicProvider.QQ,
            ),
            selection = DownloadSourceSelection(
                mode = DownloadSelectionMode.Resolved, sourceId = "source-a", provider = MusicProvider.QQ,
                resourceIdentity = "custom-identity",
            ),
        )

        val highest = requireNotNull(chooseAutomaticDownloadCandidate(
            listOf(official, custom), AudioQuality.Lossless, highest = true,
        ))
        assertSame(custom, highest)
        assertEquals(OfflineScope.CUSTOM_SOURCE, highest.scope)
        assertEquals(MusicProvider.QQ, highest.selection.provider)
        assertEquals("source-a", highest.selection.sourceId)
        assertEquals("custom-identity", highest.selection.resourceIdentity)
        val lossless = requireNotNull(chooseAutomaticDownloadCandidate(
            listOf(official, custom), AudioQuality.Lossless, highest = false,
        ))
        assertSame(official, lossless)
        assertEquals("netease:matched-123", lossless.selection.matchedTrackId)
    }

    @Test
    fun officialCrossPlatformCandidateMustMatchProviderAndSameRecording() {
        val original = Track(
            id = "123",
            title = "Song",
            artist = "Artist",
            album = "Album",
            duration = 210_000L,
            isrc = "USAAA0000001",
        )
        val sameRecordingOnQq = Track(
            id = "qq:456",
            title = "Song",
            artist = "Artist",
            album = "Album",
            duration = 210_000L,
            isrc = "USAAA0000001",
        )
        val differentRecordingOnQq = sameRecordingOnQq.copy(
            id = "qq:789",
            title = "Different Song",
            isrc = "USAAA0000002",
        )

        assertTrue(PlaybackIdentity.matches(original, sameRecordingOnQq))
        assertTrue(isSafeOfficialDownloadMatch(original, MusicProvider.QQ, sameRecordingOnQq))
        assertFalse(PlaybackIdentity.matches(original, differentRecordingOnQq))
        assertFalse(isSafeOfficialDownloadMatch(original, MusicProvider.QQ, differentRecordingOnQq))
        assertFalse(isSafeOfficialDownloadMatch(original, MusicProvider.Netease, sameRecordingOnQq))
    }

    @Test
    fun automaticBatchScopeMigrationMovesOnlyTheChosenTrackClaim() {
        val source = DownloadCollectionRecord(
            id = "playlist-1", title = "歌单", provider = MusicProvider.Netease,
            kind = CatalogKind.Playlists, trackIds = listOf("track-1", "track-2"), scope = "netease-account-1",
        )
        val target = DownloadCollectionRecord(
            id = "playlist-1", title = "歌单", provider = MusicProvider.Netease,
            kind = CatalogKind.Playlists, trackIds = listOf("track-3", "track-1"), scope = OfflineScope.CUSTOM_SOURCE,
        )

        val moved = moveAutomaticCollectionClaims(
            listOf(source, target), "netease-account-1", OfflineScope.CUSTOM_SOURCE,
            "track-1", setOf("playlist-1", OfflineStore.MANUAL_OWNER), MusicProvider.QQ,
        )

        assertEquals(listOf("track-2"), moved.single { it.scope == "netease-account-1" }.trackIds)
        val destination = moved.single { it.scope == OfflineScope.CUSTOM_SOURCE }
        assertEquals(listOf("track-3", "track-1"), destination.trackIds)
        assertEquals(MusicProvider.QQ, destination.provider)
    }

    @Test
    fun platformDownloadAuthorizationStrictlySeparatesCacheReusePerPlatform() {
        val md5 = "0123456789abcdef0123456789abcdef"
        val authorizedNetease = DownloadResource(
            uri = URI("https://m8.music.126.net/song.flac"),
            bytes = 25_000_000L,
            md5 = md5,
            quality = AudioQuality.Lossless,
            durationMs = 240_000L,
            fileId = md5,
        )
        val matchingCache = OfficialAudio(
            url = URI("https://cache.local/1"),
            quality = AudioQuality.Lossless,
            bytes = 25_000_000L,
            bitrate = 920_000,
            fileId = md5.uppercase(),
            verification = AudioVerification.Verified,
            preview = false,
            durationMs = 240_000L,
        )
        assertTrue(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.Netease, authorizedNetease, matchingCache))
        // Different MD5/fileId must NEVER be reused for Netease/Kugou
        assertFalse(
            PlatformDownloadAuthorization.canReuseCachedAudio(
                MusicProvider.Netease,
                authorizedNetease,
                matchingCache.copy(fileId = "ffffffffffffffffffffffffffffffff"),
            )
        )
        // Preview or unverified or mismatched quality or size must NEVER be reused
        assertFalse(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.Netease, authorizedNetease, matchingCache.copy(preview = true)))
        assertFalse(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.Netease, authorizedNetease, matchingCache.copy(verification = AudioVerification.Unknown)))
        assertFalse(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.Netease, authorizedNetease, matchingCache.copy(quality = AudioQuality.Extra)))
        assertFalse(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.Netease, authorizedNetease, matchingCache.copy(bytes = 24_999_999L)))

        // QQ/Bodian/Qishui reuse requires matching fileId + quality + size
        val authorizedQQ = DownloadResource(
            uri = URI("https://isure.stream.qqmusic.qq.com/F000abc.flac"),
            bytes = 30_000_000L,
            md5 = null,
            quality = AudioQuality.Lossless,
            durationMs = 200_000L,
            fileId = "F000abc.flac",
        )
        val qqCache = OfficialAudio(
            url = URI("https://cache.local/qq"),
            quality = AudioQuality.Lossless,
            bytes = 30_000_000L,
            fileId = "F000abc.flac",
            verification = AudioVerification.Verified,
            durationMs = 200_000L,
        )
        assertTrue(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.QQ, authorizedQQ, qqCache))
        assertFalse(PlatformDownloadAuthorization.canReuseCachedAudio(MusicProvider.QQ, authorizedQQ, qqCache.copy(fileId = "M800abc.mp3")))

        // Disabled platform, local files, and privateCloud tracks are ineligible
        val track = Track("qq:001", "Song", "Artist")
        assertTrue(PlatformDownloadAuthorization.isTrackEligible(track, emptySet()))
        assertFalse(PlatformDownloadAuthorization.isTrackEligible(track, setOf(MusicProvider.QQ)))
        assertFalse(PlatformDownloadAuthorization.isTrackEligible(track.copy(localUri = "content://local/1"), emptySet()))
        assertFalse(PlatformDownloadAuthorization.isTrackEligible(track.copy(privateCloud = true), emptySet()))
    }

    @Test
    fun rangeResumeValidatesEtagAndRecoversCleanlyWhenRemoteResourceChanges() {
        val v1 = ByteArray(1024) { (it and 0xFF).toByte() }
        val v2 = ByteArray(1024) { ((it * 7 + 3) and 0xFF).toByte() }
        val requests = LinkedBlockingQueue<List<String>>()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val worker = Thread {
            // Request 1: client resumes with Range + If-Range: "etag-v1", server simulates changed ETag "etag-v2" in 206
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine)
                    .takeWhile(String::isNotEmpty).toList()
                requests.offer(headers)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Range: bytes 256-1023/1024\r\n" +
                        "Content-Length: 768\r\n" +
                        "ETag: \"etag-v2\"\r\n" +
                        "Content-Type: audio/flac\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.write(v2, 256, 768)
            }
            // Request 2: after detecting changed ETag, AudioTransfer resets partial and requests full file from byte 0
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine)
                    .takeWhile(String::isNotEmpty).toList()
                requests.offer(headers)
                val out = socket.getOutputStream()
                out.write(
                    ("HTTP/1.1 200 OK\r\n" +
                        "Content-Length: 1024\r\n" +
                        "ETag: \"etag-v2\"\r\n" +
                        "Content-Type: audio/flac\r\n" +
                        "Connection: close\r\n\r\n").toByteArray()
                )
                out.write(v2)
            }
        }.apply { start() }

        val dir = Files.createTempDirectory("coda-transfer-etag").toFile()
        try {
            val partial = File(dir, "audio.part").apply { writeBytes(v1.copyOf(256)) }
            val resource = DownloadResource(
                uri = URI("http://fixture.test:${server.localPort}/track.flac"),
                bytes = 1024L,
                md5 = null,
                quality = AudioQuality.Lossless,
                fileId = "F000track.flac",
            )
            val fp = AudioTransfer.defaultFingerprint(resource)
            File(dir, "audio.part.meta.json").writeText(
                TransferResumeState(fp, 1024L, etag = "\"etag-v1\"", contentType = "audio/flac").toJson().toString(),
                Charsets.UTF_8,
            )

            val result = runBlocking {
                AudioTransfer(resource, partial, fp, mediaHttpClient = loopbackTestHttpClient()).downloadDetailed {}
            }
            val req1 = requireNotNull(requests.poll())
            val req2 = requireNotNull(requests.poll())
            assertTrue("First request must send Range header", req1.any { it.equals("Range: bytes=256-", ignoreCase = true) })
            assertTrue("First request must send If-Range validator", req1.any { it.equals("If-Range: \"etag-v1\"", ignoreCase = true) })
            assertTrue("Recovery request must restart from byte 0 without Range", req2.none { it.startsWith("Range:", ignoreCase = true) })
            assertArrayEquals("Recovered file must match v2 cleanly without v1 splice corruption", v2, partial.readBytes())
            assertEquals(OfflineStore.sha256Hex(v2), result.sha256)
            assertFalse("Sidecar must be deleted after completion", File(dir, "audio.part.meta.json").exists())
        } finally {
            dir.deleteRecursively()
            server.close()
            worker.join(5_000)
        }
    }

    @Test
    fun nonMd5PartialWithoutSidecarRestartsFromZeroAndRejectsHtmlErrorResponses() {
        val audio = ByteArray(512) { 0x55 }
        val requests = LinkedBlockingQueue<List<String>>()
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        val worker = Thread {
            // Request 1: non-MD5 partial without sidecar -> must NOT send Range
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val headers = generateSequence(socket.getInputStream().bufferedReader()::readLine)
                    .takeWhile(String::isNotEmpty).toList()
                requests.offer(headers)
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 512\r\nContent-Type: audio/mpeg\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(audio)
            }
            // Request 2: HTML error page returned with HTTP 200 -> must throw InvalidAudioTransfer
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                generateSequence(socket.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                val html = "<html><body>Access Denied</body></html>".toByteArray()
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${html.size}\r\nContent-Type: text/html; charset=utf-8\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(html)
            }
        }.apply { start() }

        val dir = Files.createTempDirectory("coda-transfer-html").toFile()
        try {
            val partial = File(dir, "unverified.part").apply { writeBytes(ByteArray(128) { 0x11 }) }
            val resource = DownloadResource(URI("http://fixture.test:${server.localPort}/song.mp3"), 512L, md5 = null, fileId = "song.mp3")
            runBlocking {
                AudioTransfer(resource, partial, mediaHttpClient = loopbackTestHttpClient()).downloadDetailed {}
            }
            val req1 = requireNotNull(requests.poll())
            assertTrue("Unverified non-MD5 partial without sidecar must NOT send Range", req1.none { it.startsWith("Range:", ignoreCase = true) })
            assertArrayEquals(audio, partial.readBytes())

            val badPart = File(dir, "bad.part")
            val badResource = DownloadResource(URI("http://fixture.test:${server.localPort}/error.mp3"), 0L, md5 = null, fileId = "error.mp3")
            try {
                runBlocking {
                    AudioTransfer(badResource, badPart, mediaHttpClient = loopbackTestHttpClient()).downloadDetailed {}
                }
                fail("HTML response must be rejected as InvalidAudioTransfer")
            } catch (_: InvalidAudioTransfer) {
                // expected
            }
        } finally {
            dir.deleteRecursively()
            server.close()
            worker.join(5_000)
        }
    }

    @Test
    fun accountIsolationWaitingAccountRecoveryAndAttemptIdFencingWorkDeterministically() {
        val trackA = Track("1001", "A", "Singer")
        val trackB = Track("qq:2002", "B", "Singer")
        val taskA = DownloadTaskRecord(
            id = DownloadTaskRecord.taskId("100", trackA.id),
            scope = "100",
            track = trackA,
            requestedQuality = AudioQuality.Lossless,
            alwaysHighest = false,
            status = DownloadStatus.Downloading,
            receivedBytes = 5_000_000L,
            expectedBytes = 20_000_000L,
            attemptId = "att-1",
        )
        val taskB = DownloadTaskRecord(
            id = DownloadTaskRecord.taskId("qq-200", trackB.id),
            scope = "qq-200",
            track = trackB,
            requestedQuality = AudioQuality.HiRes,
            alwaysHighest = true,
            status = DownloadStatus.Queued,
            attemptId = null,
        )

        // 1. Logged out (empty active scopes) must NEVER expose any account's tasks
        assertTrue(DownloadStateReconciler.visibleTasks(listOf(taskA, taskB), emptySet()).isEmpty())
        assertEquals(listOf(taskB), DownloadStateReconciler.visibleTasks(listOf(taskA, taskB), setOf("qq-200")))

        // 2. Switching away from account 100 transitions taskA to WaitingAccount and cancels its WorkManager work
        val wifi = DownloadNetworkState(connected = true, metered = false)
        val switchedOut = DownloadStateReconciler.applyAccountScopes(listOf(taskA, taskB), setOf("qq-200"), wifi)
        assertTrue(switchedOut.changed)
        assertEquals(listOf(AudioDownloadWorker.name("100", trackA.id)), switchedOut.workToCancel)
        val waitingA = switchedOut.tasks.first { it.id == taskA.id }
        assertEquals(DownloadStatus.WaitingAccount, waitingA.status)
        assertEquals(5_000_000L, waitingA.receivedBytes)
        assertNull(waitingA.attemptId)

        // 3. Logging back into account 100 automatically recovers WaitingAccount -> Queued
        val switchedBack = DownloadStateReconciler.applyAccountScopes(switchedOut.tasks, setOf("100", "qq-200"), wifi)
        assertTrue(switchedBack.changed)
        assertEquals(DownloadStatus.Queued, switchedBack.tasks.first { it.id == taskA.id }.status)

        // 4. Process restart reconciliation preserves live RUNNING WorkInfo instead of resetting/killing it
        val liveRunning = WorkSnapshot(
            workName = AudioDownloadWorker.name("100", trackA.id),
            attemptTag = AudioDownloadWorker.attemptTag("att-1"),
            state = WorkInfo.State.RUNNING,
            receivedBytes = 9_000_000L,
            expectedBytes = 20_000_000L,
            speedBytesPerSec = 1_500_000L,
        )
        val afterRestart = DownloadStateReconciler.reconcileStartup(
            tasks = listOf(taskA),
            liveSnapshots = listOf(liveRunning),
            activeScopes = setOf("100"),
            isStored = { _, _ -> false },
        )
        assertEquals(1, afterRestart.size)
        assertEquals(DownloadStatus.Downloading, afterRestart.single().status)
        assertEquals("att-1", afterRestart.single().attemptId)
        assertEquals(9_000_000L, afterRestart.single().receivedBytes)

        // 5. Stale FAILED WorkInfo with old attemptId MUST NOT clobber retried task with new attemptId
        val retriedTask = taskA.copy(status = DownloadStatus.Resolving, attemptId = "att-2")
        val staleFailed = WorkSnapshot(
            workName = AudioDownloadWorker.name("100", trackA.id),
            attemptTag = AudioDownloadWorker.attemptTag("att-1"),
            state = WorkInfo.State.FAILED,
            errorMessage = "old error",
        )
        val liveReconcile = DownloadStateReconciler.reconcileLiveWork(
            tasks = listOf(retriedTask),
            snapshots = listOf(staleFailed),
            isStored = { _, _ -> false },
        )
        assertFalse("Stale FAILED WorkInfo from att-1 must be ignored", liveReconcile.changed)
        assertEquals(DownloadStatus.Resolving, liveReconcile.tasks.single().status)
    }

    @Test
    fun lowQualityOfflineDownloadNeverBlocksHighQualityOnlinePlayback() {
        // Online + requested Lossless with Standard offline download -> MUST NOT block online Lossless
        assertFalse(
            PlaybackResourceResolver.offlineDownloadMeetsPreference(
                actual = AudioQuality.Standard,
                requested = AudioQuality.Lossless,
                highest = false,
                provider = MusicProvider.Netease,
                offline = false,
            )
        )
        // Online + alwaysHighest with Extra offline download -> MUST NOT block online HiRes/Master
        assertFalse(
            PlaybackResourceResolver.offlineDownloadMeetsPreference(
                actual = AudioQuality.Extra,
                requested = AudioQuality.Standard,
                highest = true,
                provider = MusicProvider.QQ,
                offline = false,
            )
        )
        // Online + requested Standard with Lossless offline download -> CAN use higher-quality local download
        assertTrue(
            PlaybackResourceResolver.offlineDownloadMeetsPreference(
                actual = AudioQuality.Lossless,
                requested = AudioQuality.Standard,
                highest = false,
                provider = MusicProvider.Netease,
                offline = false,
            )
        )
        // Online + requested Spatial (special tier) with Lossless offline download -> MUST NOT use non-Spatial
        assertFalse(
            PlaybackResourceResolver.offlineDownloadMeetsPreference(
                actual = AudioQuality.Lossless,
                requested = AudioQuality.Spatial,
                highest = false,
                provider = MusicProvider.Netease,
                offline = false,
            )
        )
        // Offline -> ALWAYS accepts verified Standard download even when preference is HiRes/alwaysHighest
        assertTrue(
            PlaybackResourceResolver.offlineDownloadMeetsPreference(
                actual = AudioQuality.Standard,
                requested = AudioQuality.HiRes,
                highest = true,
                provider = MusicProvider.QQ,
                offline = true,
            )
        )
        // Prefer offline over online when online returns equal or lower tier
        assertTrue(PlaybackResourceResolver.shouldPreferOfflineOverOnline(AudioQuality.Lossless, AudioQuality.Extra))
        assertFalse(PlaybackResourceResolver.shouldPreferOfflineOverOnline(AudioQuality.Standard, AudioQuality.Lossless))
    }

    @Test
    fun qishuiCachePinProtectsActiveFilesAndTrimZeroEvictsUnpinnedFiles() {
        val dir = Files.createTempDirectory("coda-qishui-pin").toFile()
        try {
            val cache = QishuiAudioCache(dir)
            val folder = File(dir, "qishui-audio").apply { mkdirs() }
            val pinnedFile = File(folder, "active.m4a").apply { writeBytes(ByteArray(4096) { 1 }) }
            val idleFile = File(folder, "idle.m4a").apply { writeBytes(ByteArray(4096) { 2 }) }

            val pin = requireNotNull(cache.acquirePin(pinnedFile))
            assertTrue(cache.isPinned(pinnedFile))
            assertEquals(1, cache.activePinCount())

            // trim(0L) must delete idleFile immediately while deferring deletion of pinnedFile
            cache.trim(0L)
            assertFalse("Unpinned file must be evicted by trim(0L)", idleFile.exists())
            assertTrue("Pinned file must stay readable until releasePin", pinnedFile.isFile)

            // Releasing the pin immediately performs the deferred unlink
            cache.releasePin(pin)
            assertFalse("Deferred delete must execute upon releasePin", pinnedFile.exists())
            assertEquals(0, cache.activePinCount())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun offlineStoreRollsBackFailedCommitProtectsManualOwnershipAndCleansResiduals() {
        val root = Files.createTempDirectory("coda-store-tx").toFile()
        try {
            var failPersist = false
            val store = OfflineStore(root, onBeforePersistIndex = {
                if (failPersist) throw IOException("Simulated disk full during index persist")
            })
            val track = Track("12345", "Test Song", "Artist", duration = 200_000L)
            val scope = "42"

            // 1. Standalone manual download gets MANUAL_OWNER
            val stage1 = store.stagingFile("t1").apply { writeBytes(ByteArray(8192) { 1 }) }
            val rec1 = store.commit(
                scope,
                track,
                stage1,
                OfflineAudioQualityMeta(AudioQuality.Standard, mime = "audio/mpeg", bytes = 8192L, durationMs = 200_000L),
            )
            assertTrue(OfflineStore.MANUAL_OWNER in rec1.collections)
            val originalFile = requireNotNull(store.playableFile(scope, track.id))
            val originalBytes = originalFile.readBytes()

            // 2. Attach & release a collection -> manual download MUST NOT be deleted
            assertTrue(store.retainCollection(scope, track.id, "playlist:99"))
            assertFalse(store.releaseCollection(scope, track.id, "playlist:99"))
            assertTrue("Manual download must survive collection release", originalFile.isFile)

            // 3. Simulated persistIndex failure during quality upgrade rolls back cleanly
            val stage2 = store.stagingFile("t2").apply { writeBytes(ByteArray(16384) { 2 }) }
            failPersist = true
            try {
                store.commit(
                    scope,
                    track,
                    stage2,
                    OfflineAudioQualityMeta(AudioQuality.Lossless, mime = "audio/flac", bytes = 16384L, durationMs = 200_000L),
                )
                fail("Expected IOException from persistIndex")
            } catch (_: IOException) {
                // expected
            } finally {
                failPersist = false
            }
            assertEquals("Original quality must remain intact after rollback", AudioQuality.Standard, store.record(scope, track.id)?.meta?.quality)
            assertTrue("Original audio file must remain intact after rollback", originalFile.isFile)
            assertArrayEquals("Failed replacement must preserve the original file bytes", originalBytes, originalFile.readBytes())
            val trackDir = store.trackDirectory(scope, track.id)
            assertEquals(
                "Newly moved orphan file must be cleaned on rollback",
                1,
                trackDir.listFiles().orEmpty().count { it.name.startsWith("audio-") },
            )

            // 4. Residual cleanup removes orphan audio/part/lock/staging files while keeping active task partials
            val orphanAudio = File(trackDir, "audio-orphan.flac").apply { writeBytes(ByteArray(100)) }
            val activeDir = store.trackDirectory(scope, "99999").apply { mkdirs() }
            val activePart = File(activeDir, "audio-abc.part").apply { writeBytes(ByteArray(100)) }
            val orphanDir = store.trackDirectory(scope, "88888").apply { mkdirs() }
            val orphanPart = File(orphanDir, "audio-dead.part").apply { writeBytes(ByteArray(100)) }
            val orphanLock = File(orphanDir, "transfer.lock").apply { writeBytes(ByteArray(1)) }
            val deletedCount = store.reconcileAndCleanupResiduals(
                activeTaskKeys = setOf(scope to "99999"),
                activeTaskIds = setOf("$scope:99999"),
            )
            assertTrue(deletedCount >= 3)
            assertFalse("Orphan audio must be removed", orphanAudio.exists())
            assertFalse("Orphan partial must be removed", orphanPart.exists())
            assertFalse("Orphan lock must be removed", orphanLock.exists())
            assertTrue("Active task partial must be preserved", activePart.isFile)
            assertTrue("Committed track audio must be preserved", originalFile.isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineMetadataSelfHealsCorruptLyricsValidatesImagesAndDiscoversMissingEntries() {
        val dir = Files.createTempDirectory("coda-meta-audit").toFile()
        try {
            val metaStore = OfflineMetadataStore(dir)
            val track = Track("555", "青花瓷", "周杰伦", artwork = "https://p1.music.126.net/cover.jpg")
            val record = OfflineAudioRecord(
                assetId = "asset1",
                scope = "42",
                track = track,
                relativePath = "42/555/audio.flac",
                meta = OfflineAudioQualityMeta(AudioQuality.Lossless, bytes = 1000L),
            )

            // HTML error payload must be rejected by saveArtwork and isValidImageBytes
            val htmlBytes = "<!DOCTYPE html><html><body>403</body></html>".toByteArray()
            assertNull(metaStore.saveArtwork(track.artwork!!, htmlBytes))
            assertFalse(OfflineMetadataStore.isValidImageBytes(htmlBytes))
            assertTrue(OfflineMetadataStore.isValidImageBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A)))
            assertTrue(OfflineMetadataStore.isValidImageBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))

            // Corrupt lyrics file is self-healed (deleted) on read and reported as missing
            val lyricsDir = File(dir, "lyrics").apply { mkdirs() }
            val corruptFile = File(lyricsDir, "lyrics-${OfflineStore.sha256Hex(track.id.toByteArray())}.json")
            corruptFile.writeText("{corrupted-json", Charsets.UTF_8)
            assertNull(metaStore.readLyrics(track.id))
            assertFalse("Corrupted lyrics file must be deleted automatically", corruptFile.exists())
            assertEquals(listOf(record), metaStore.missingMetadataTracks(listOf(record)))
        } finally {
            dir.deleteRecursively()
        }
    }
}
