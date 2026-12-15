package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.Executor
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class OfflineMetadataAndCachePolicyTest {
    @Test
    fun oversizedUnknownLengthArtworkResponseIsRejectedAtTheConfiguredBound() {
        val maximum = 8 * 1024 * 1024
        val source = object : InputStream() {
            var remaining = maximum + 100_000
            var consumed = 0

            override fun read(): Int {
                if (remaining == 0) return -1
                remaining--
                consumed++
                return 1
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining == 0) return -1
                val count = minOf(length, remaining)
                java.util.Arrays.fill(buffer, offset, offset + count, 1.toByte())
                remaining -= count
                consumed += count
                return count
            }
        }

        assertNull(OfflineMetadataStore.readBoundedArtwork(source, declaredLength = -1L))
        assertEquals(maximum + 1, source.consumed)
    }

    @Test
    fun firstArtworkLookupSchedulesDirectoryIndexOffCallerAndStillFindsExistingArtwork() {
        val root = Files.createTempDirectory("coda-artwork-index-test").toFile()
        try {
            val url = "https://example.org/cover.png"
            val normalized = requireNotNull(OfflineMetadataStore.normalizeArtworkKey(url))
            val artworkDir = File(root, "artwork").apply { mkdirs() }
            val persisted = File(artworkDir, "art-${Hashing.sha256Hex(normalized)}.img")
                .apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            var directoryScans = 0
            var queuedScan: Runnable? = null
            val store = OfflineMetadataStore(
                rootDir = root,
                artworkIndexExecutor = Executor { queuedScan = it },
                artworkDirectoryLister = { directory ->
                    directoryScans++
                    directory.list()
                },
            )

            assertEquals(persisted.canonicalPath, store.artworkFile(url)?.canonicalPath)
            assertEquals("The caller must not enumerate the artwork directory", 0, directoryScans)
            assertNotNull("The full index scan should be queued for background execution", queuedScan)

            requireNotNull(queuedScan).run()
            assertEquals(1, directoryScans)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offlineMetadataSurvivesOnlineLyricCacheClearAndGarbageCollectsOrphans() {
        val temp = Files.createTempDirectory("coda-meta-test").toFile()
        try {
            val lyricCacheDir = File(temp, "lyrics")
            val offlineMetaDir = File(temp, "offline-metadata")
            val lyricCache = LyricCache(lyricCacheDir)
            val metaStore = OfflineMetadataStore(offlineMetaDir)

            val track = Track("12345", "稻香", "周杰伦", artwork = "https://p1.music.126.net/cover.jpg?param=300y300", duration = 223_000L)
            val line = LyricLine(
                time = 1000L,
                text = "还记得你说家是唯一的城堡",
                translation = "Remember you said home is the only castle",
                romanization = "hai ji de ni shuo jia shi wei yi de cheng bao",
                syllables = listOf(LyricSyllable(1000L, 400L, "还记得", LyricTimingOrigin.Original, true)),
                duration = 3000L,
            )
            val selection = LyricSelection(
                source = LyricSource.Netease,
                recording = track.lyricReference(),
                document = LyricDocument(listOf(line)),
                match = LyricMatch(100.0, LyricConfidence.Direct, 0L),
                quality = LyricQuality(1.0, 1.0, 1.0, 1.0, 1),
                supplementalSources = setOf(LyricSource.QQ),
            )

            // Save to both online lyric cache and independent offline metadata store
            val request = LyricRequest(track)
            lyricCache.write(request.cacheKey, selection, now = 1_000_000L)
            lyricCache.keepImport(track.id, selection.document)
            metaStore.saveLyrics(track.id, selection)
            val artFile = requireNotNull(metaStore.saveArtwork(track.artwork!!, byteArrayOf(1, 2, 3, 4, 5)))
            assertTrue(artFile.isFile)
            assertTrue(metaStore.bytes() > 0L)
            assertTrue(lyricCache.onlineCacheBytes() > 0L)

            // Clear online lyric cache: imports and offline metadata MUST stay intact
            lyricCache.clearOnlineMatches()
            assertEquals(0L, lyricCache.onlineCacheBytes())
            assertNull(lyricCache.read(request.cacheKey))
            assertNotNull(lyricCache.imported(track.id))

            val restored = requireNotNull(metaStore.readLyrics(track.id))
            assertEquals("还记得你说家是唯一的城堡", restored.document.lines.single().text)
            assertEquals("Remember you said home is the only castle", restored.document.lines.single().translation)
            assertEquals("hai ji de ni shuo jia shi wei yi de cheng bao", restored.document.lines.single().romanization)
            assertEquals(1, restored.document.lines.single().syllables.size)
            assertEquals(artFile.canonicalPath, metaStore.artworkFile("https://p1.music.126.net/cover.jpg?param=960y960")?.canonicalPath)

            // Offline LyricRepository resolves from OfflineMetadataStore even with cleared LyricCache and no network
            val repo = LyricRepository(
                gateway = object : LyricGateway {
                    override suspend fun fetch(hit: LyricHit): TrackLyrics = error("must not hit network offline")
                    override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> = emptyList()
                    override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?): List<String> = emptyList()
                },
                cache = lyricCache,
                local = { t, _ -> LocalLyricInputs(t, emptyMap()) },
                connected = { false },
                offlineLyrics = metaStore::readLyrics,
            )
            val offlineResult = runBlocking { repo.resolve(request, refresh = false) {} }
            assertEquals("还记得你说家是唯一的城堡", offlineResult.selection?.document?.lines?.single()?.text)

            // Garbage collection cleans up once no downloaded track retains the artwork/lyrics
            metaStore.garbageCollect(emptyList())
            assertNull(metaStore.readLyrics(track.id))
            assertNull(metaStore.artworkFile(track.artwork))
            assertEquals(0L, metaStore.bytes())
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun lowQualityCacheNeverBlocksHighQualityOnlinePlaybackButFallsBackOffline() {
        val uri = URI("https://example.org/song")
        val standard = "k-std" to OfficialAudio(uri, AudioQuality.Standard, bytes = 3_000_000L, bitrate = 128_000, verification = AudioVerification.Verified)
        val lossless = "k-sq" to OfficialAudio(uri, AudioQuality.Lossless, bytes = 25_000_000L, bitrate = 920_000, verification = AudioVerification.Verified)
        val hiRes = "k-hr" to OfficialAudio(uri, AudioQuality.HiRes, bytes = 60_000_000L, bitrate = 2_400_000, verification = AudioVerification.Verified)

        // Online + requested Lossless when only Standard is cached -> MUST return null (do not block fetching Lossless!)
        assertNull(
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(standard),
                requested = AudioQuality.Lossless,
                highest = false,
                offline = false,
                provider = MusicProvider.QQ,
            )
        )

        // Online + alwaysHighest when only Standard & Lossless are cached (top tier for QQ is HiRes) -> MUST return null
        assertNull(
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(standard, lossless),
                requested = AudioQuality.Standard,
                highest = true,
                offline = false,
                provider = MusicProvider.QQ,
            )
        )

        // An unknown plugin quality ceiling cannot be inferred from a historical QQ id.
        assertNull(
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(standard, lossless, hiRes),
                requested = AudioQuality.Standard,
                highest = true,
                offline = false,
                provider = MusicProvider.QQ,
            ),
        )

        // Online + fixed Lossless -> hits exact Lossless cache
        assertEquals(
            "k-sq",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(standard, lossless),
                requested = AudioQuality.Lossless,
                highest = false,
                offline = false,
                provider = MusicProvider.QQ,
            )?.first,
        )

        // Offline -> falls back to highest complete cached tier available (even if lower than preference)
        assertEquals(
            "k-sq",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(standard, lossless),
                requested = AudioQuality.HiRes,
                highest = true,
                offline = true,
                provider = MusicProvider.QQ,
            )?.first,
        )
    }

    @Test
    fun cachedSpatialCandidateUsesTheCurrentRouteSpatializerFormatResultBeforeRanking() {
        val uri = URI("https://example.org/cached-audio")
        val spatial = "spatial" to OfficialAudio(
            uri, AudioQuality.Spatial,
            specification = AudioSpecification("audio/flac", sampleRate = 48_000, bitsPerSample = 24, channels = 6), verification = AudioVerification.Verified
        )
        val hires = "hires" to OfficialAudio(
            uri, AudioQuality.HiRes,
            specification = AudioSpecification("audio/flac", sampleRate = 96_000, bitsPerSample = 24, channels = 2), verification = AudioVerification.Verified
        )
        val stereoRoute = AudioOutputCapabilities(
            channels = 2,
            spatializerAvailable = true,
            spatializerEnabled = true,
            spatializerImmersiveAudioLevel = 1,
            spatializerSupportsStereo = true,
        )
        val surroundRoute = stereoRoute.copy(channels = 8, spatializerSupportsMultichannel = true)
        fun usable(route: AudioOutputCapabilities, spatializable: Boolean = true): (OfficialAudio) -> Boolean = { audio ->
            playbackResourceCompatibleWithOutput(
                audio,
                route,
                apiLevel = android.os.Build.VERSION_CODES.S_V2,
                formatCanBeSpatialized = spatializable,
                decoderSupported = true,
            )
        }

        assertEquals(
            "spatial",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(spatial, hires),
                requested = AudioQuality.HiRes,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                preferSpatialAudio = true,
                isUsable = usable(stereoRoute),
            )?.first,
        )
        assertEquals(
            "hires",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(spatial, hires),
                requested = AudioQuality.HiRes,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                preferSpatialAudio = true,
                isUsable = usable(stereoRoute, spatializable = false),
            )?.first,
        )
        assertEquals(
            "spatial",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(spatial, hires),
                requested = AudioQuality.HiRes,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                preferSpatialAudio = true,
                isUsable = usable(surroundRoute),
            )?.first,
        )
        assertEquals(
            "hires",
            StreamingAudioCache.selectCachedEntry(
                entries = listOf(spatial, hires.copy(second = hires.second.copy(
                    quality = AudioQuality.HiRes,
                    specification = hires.second.specification?.copy(channels = 6),
                ))),
                requested = AudioQuality.HiRes,
                highest = false,
                offline = false,
                provider = MusicProvider.Netease,
                preferSpatialAudio = false,
                isUsable = usable(stereoRoute),
            )?.first,
        )
    }

    @Test
    fun qishuiStreamingDecryptFileMatchesInMemoryDecryptByteForByte() {
        val temp = Files.createTempDirectory("coda-qishui-stream").toFile()
        try {
            val key = ByteArray(16) { (it + 1).toByte() }
            val iv0 = ByteArray(8) { (0x10 + it).toByte() }
            val iv1 = ByteArray(8) { (0x20 + it).toByte() }
            val plain0 = ByteArray(1024) { (it % 251).toByte() }
            val plain1 = ByteArray(1536) { ((it * 7) % 251).toByte() }

            fun aesCtr(data: ByteArray, iv8: ByteArray): ByteArray {
                val iv16 = ByteArray(16).also { iv8.copyInto(it, 0, 0, 8) }
                val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
                }
                return cipher.doFinal(data)
            }

            val enc0 = aesCtr(plain0, iv0)
            val enc1 = aesCtr(plain1, iv1)
            val encryptedMp4 = buildEncryptedMp4(listOf(enc0, enc1), listOf(iv0, iv1))

            val inMemoryOut = ByteArrayOutputStream()
            QishuiAudio.decrypt(encryptedMp4, inMemoryOut, key)

            val encFile = File(temp, "encrypted.m4a").apply { writeBytes(encryptedMp4) }
            val streamedOut = ByteArrayOutputStream()
            QishuiAudio.decryptFile(encFile, streamedOut, key)

            assertArrayEquals(inMemoryOut.toByteArray(), streamedOut.toByteArray())
            val outBytes = streamedOut.toByteArray()
            assertTrue(outBytes.toString(Charsets.ISO_8859_1).contains("mp4a"))
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun downloadCatalogEnforcesMonotonicRevisionsAndNetworkPolicyRules() {
        val dir = Files.createTempDirectory("coda-dl-catalog").toFile()
        try {
            val store = DownloadCatalogStore(dir)
            val track = Track("555", "测试", "歌手")
            val task = DownloadTaskRecord(
                id = DownloadTaskRecord.taskId("42", track.id),
                scope = "42",
                track = track,
                requestedQuality = AudioQuality.Lossless,
                alwaysHighest = false,
                status = DownloadStatus.Paused,
                receivedBytes = 1024L,
                expectedBytes = 4096L,
            )
            store.save(DownloadCatalog(revision = 2L, tasks = listOf(task)))
            // Stale revision 1 must not overwrite revision 2
            store.save(DownloadCatalog(revision = 1L, tasks = emptyList()))

            val loaded = store.load()
            assertEquals(2L, loaded.revision)
            assertEquals(1, loaded.tasks.size)
            assertEquals(DownloadStatus.Paused, loaded.tasks.single().status)
            assertEquals(25, loaded.tasks.single().percent)

            val wifi = DownloadNetworkState(connected = true, metered = false, constrained = false)
            val cellular = DownloadNetworkState(connected = true, metered = true, constrained = false)
            val offline = DownloadNetworkState(connected = false, metered = false, constrained = false)
            assertTrue(wifi.permits(allowsMetered = false))
            assertFalse(cellular.permits(allowsMetered = false))
            assertTrue(cellular.permits(allowsMetered = true))
            assertFalse(offline.permits(allowsMetered = true))
            assertTrue(cellular.needsMeteredConfirmation(bulk = true))
            assertFalse(cellular.needsMeteredConfirmation(bulk = false))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = 8 + payload.size
        out.write((size ushr 24) and 0xff)
        out.write((size ushr 16) and 0xff)
        out.write((size ushr 8) and 0xff)
        out.write(size and 0xff)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun u32(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xff).toByte(),
        ((v ushr 16) and 0xff).toByte(),
        ((v ushr 8) and 0xff).toByte(),
        (v and 0xff).toByte(),
    )

    private fun buildEncryptedMp4(samples: List<ByteArray>, ivs: List<ByteArray>): ByteArray {
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val stszPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // version/flags
            write(u32(0)) // variable sample size
            write(u32(samples.size))
            samples.forEach { write(u32(it.size)) }
        }.toByteArray()
        val sencPayload = ByteArrayOutputStream().apply {
            write(ByteArray(4)) // flags=0 (full-sample encryption)
            write(u32(samples.size))
            ivs.forEach { write(it) }
        }.toByteArray()
        val tenc = box("tenc", ByteArray(8).also { it[7] = 8 })
        val schi = box("schi", tenc)
        val frma = box("frma", "mp4a".toByteArray(Charsets.US_ASCII))
        val sinf = box("sinf", frma + schi)
        val enca = box("enca", ByteArray(28) + sinf)
        val stsd = box("stsd", ByteArray(8).also { it[7] = 1 } + enca)
        val stbl = box("stbl", stsd + box("stsz", stszPayload) + box("senc", sencPayload))
        val moov = box("moov", box("trak", box("mdia", box("minf", stbl))))
        val mdatPayload = ByteArrayOutputStream().apply { samples.forEach(::write) }.toByteArray()
        return ftyp + moov + box("mdat", mdatPayload)
    }
}
