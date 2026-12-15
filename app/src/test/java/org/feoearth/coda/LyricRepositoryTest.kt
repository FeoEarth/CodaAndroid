package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class LyricRepositoryTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    @get:Rule val folder = TemporaryFolder()

    private val song = Track("1234", "一首歌", "歌手", "专辑", duration = 40_000,
        artists = listOf(TrackArtist("歌手", 18)))
    private val lines = listOf("今天一起前进", "眼中还有光芒", "继续向前奔跑", "我们不会停留", "希望就在身旁", "直到天亮时分")

    @Test
    fun traditionalNamesCatalogAliasesAndIsrcGateWrongRecordings() {
        val track = song.copy(title = "夏天（电影插曲）", artist = "久石譲", artists = listOf(TrackArtist("久石譲", 18)),
            aliases = listOf("Summer"), isrc = "JPA991234567")
        val hit = track.copy(id = "qq:MidX", title = "Summer", artist = "久石讓", artists = emptyList(),
            duration = track.duration + 300)
        assertEquals(LyricConfidence.Recording, LyricMatching.match(track, hit)?.confidence)
        assertNotNull(LyricMatching.match(track, hit.copy(artist = "Joe Hisaishi", isrc = null),
            aliases = mapOf(18L to listOf("Joe Hisaishi")), instrumental = false))
        assertNull(LyricMatching.match(track, hit.copy(title = "Summer (Remix)")))
        assertNull(LyricMatching.match(track, hit.copy(isrc = "JPA991234568")))
        assertNull(LyricMatching.match(track, hit.copy(isrc = null, artist = "Another", duration = track.duration + 400),
            instrumental = false))
        assertNull(LyricMatching.match(track.copy(title = "Summer (Artist A Remix)"), hit.copy(title = "Summer (Artist B Remix)")))
        assertNull(LyricMatching.match(track.copy(title = "Summer (Live 2022)"), hit.copy(title = "Summer (Live 2023)")))
        assertTrue(LyricMatching.keywords(track).any { it.contains("久石让") })
        assertNotNull(LyricMatching.match(song.copy(title = "一首歌 (Live)"), song.copy(duration = song.duration + 800)))
        assertNull(LyricMatching.match(song, song.copy(title = "一首歌 (Live)")))
    }

    @Test
    fun nativeLrcIsPublishedBeforeTheHigherQualityQrcAndOfflineCache() = runBlocking {
        val requested = java.util.Collections.synchronizedList(mutableListOf<String>())
        val visible = CompletableDeferred<Unit>()
        val wrong = song.copy(id = "qq:bad", title = "一首歌 (伴奏)")
        val matching = song.copy(id = "qq:match")
        val empty = song.copy(id = "qq:empty", duration = 39_800)
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                requested += source.name
                return if (source == LyricSource.QQ) listOf(wrong, empty, matching).map { LyricHit(source, it) } else emptyList()
            }

            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                requested += hit.recording.id
                return when (hit.recording.id) {
                    song.id -> plain()
                    empty.id -> TrackLyrics("", "", "", "")
                    matching.id -> { visible.await(); precise() }
                    else -> error("An accompaniment must fail the metadata gate")
                }
            }
        }
        val cache = LyricCache(folder.newFolder())
        val model = LyricRepository(gateway, cache, { track, _ -> LocalLyricInputs(track, emptyMap()) })
        val progressive = mutableListOf<LyricSource>()
        val summary = model.resolve(LyricRequest(song), false) {
            progressive += it.source
            visible.complete(Unit)
        }
        assertEquals(listOf(LyricSource.Netease, LyricSource.QQ), progressive)
        assertEquals(LyricSource.QQ, summary.selection?.source)
        assertTrue("Kugou" !in requested)
        assertTrue("qq:bad" !in requested)
        requested.clear()

        val cold = LyricRepository(gateway, cache, { track, _ -> LocalLyricInputs(track, emptyMap()) }, connected = { false })
        val offline = cold.resolve(LyricRequest(song), false) { }
        assertEquals(summary.selection?.document, offline.selection?.document)
        assertEquals(summary.selection?.quality, offline.selection?.quality)
        assertTrue(requested.isEmpty())
    }

    @Test
    fun aManualSourceNeverQueriesAnotherAndNativeInstrumentalIsFinal() = runBlocking {
        val providers = java.util.Collections.synchronizedList(mutableListOf<LyricSource>())
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                providers += source
                return emptyList()
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                providers += hit.source
                return TrackLyrics("", "", "", "", instrumental = true)
            }
        }
        val cache = LyricCache(folder.newFolder())
        val repository = LyricRepository(gateway, cache, { track, _ -> LocalLyricInputs(track, emptyMap()) })
        assertNull(repository.resolve(LyricRequest(song, LyricChoice(LyricSource.QQ)), true) { }.selection)
        assertEquals(setOf(LyricSource.QQ), providers.toSet())
        providers.clear()
        assertTrue(repository.resolve(LyricRequest(song), true) { }.selection?.document?.instrumental == true)
        // QQ can already be in flight when the native instrumental notice arrives.
        assertEquals(1, providers.count { it == LyricSource.Netease })
        assertTrue(providers.all { it == LyricSource.Netease || it == LyricSource.QQ })
    }

    @Test fun completedChecksFollowCachedWinnerWithoutExtraLookups() = runBlocking {
        var calls = 0
        var now = 1_000L
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                calls++
                return emptyList()
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls++
                return plain()
            }
        }
        val cache = LyricCache(folder.newFolder())
        val repository = LyricRepository(gateway, cache, { track, _ -> LocalLyricInputs(track, emptyMap()) }, now = { now })
        val checks = mutableListOf<LyricSourceCheck>()
        val request = LyricRequest(song)
        val result = repository.observe(request, false, { checks += it }) {}
        assertEquals(LyricSource.Netease, result.selection?.source)
        assertTrue(LyricSourceCheck(LyricSource.QQ, false) in checks)
        assertTrue(LyricSourceCheck(LyricSource.Netease, true) in checks)
        assertFalse(checks.any { it.source == LyricSource.Amll })
        val before = calls
        checks.clear()
        repository.observe(request, false, { checks += it }) {}
        assertTrue(LyricSourceCheck(LyricSource.QQ, false, cached = true) in checks)
        assertEquals(before, calls)
        checks.clear()
        now += 8 * 86_400_000L
        repository.observe(request, false, { checks += it }) {}
        assertFalse(checks.any { it.cached })
        assertTrue(calls > before)
    }

    @Test fun unavailableSourceCanRetryAndManualMissDoesNotDisableProvider() = runBlocking {
        var fail = true
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (fail) throw java.io.IOException()
                return emptyList()
            }
            override suspend fun fetch(hit: LyricHit) = TrackLyrics("", "", "", "")
        }
        val repository = LyricRepository(gateway, LyricCache(folder.newFolder()), { track, _ -> LocalLyricInputs(track, emptyMap()) })
        val checks = mutableListOf<LyricSourceCheck>()
        val request = LyricRequest(song, LyricChoice(LyricSource.QQ))
        val failed = repository.observe(request, true, { checks += it }) {}
        assertEquals(LyricFailure.Network, failed.failure)
        assertTrue(checks.isEmpty())
        fail = false
        repository.observe(request.copy(choice = LyricChoice(LyricSource.QQ, song)), true, { checks += it }) {}
        assertTrue(checks.isEmpty())
        repository.observe(request, true, { checks += it }) {}
        assertEquals(listOf(LyricSourceCheck(LyricSource.QQ, false)), checks)
    }

    @Test fun fusedAndManualSelectionsShowActualProviderAndType() {
        val selected = selection(LyricSource.QQ, Lyrics.parse("[00:01]听见风声")).copy(
            supplementalSources = setOf(LyricSource.Netease))
        val fused = LyricsState(selection = selected, status = LyricStatus.Ready,
            sourceChecks = mapOf(LyricSource.QQ to false, LyricSource.Netease to false))
        assertEquals(LyricSource.Automatic, LyricSource.valueOf("Automatic"))
        assertEquals("自动优选", LyricSource.Automatic.label)
        assertTrue(fused.subtitle.contains("自动优选"))
        assertFalse(fused.copy(selection = selected.copy(supplementalSources = emptySet())).subtitle.contains("补充"))
        assertTrue(fused.sourceEnabled(LyricSource.QQ))
        assertTrue(fused.sourceEnabled(LyricSource.Netease))
        assertTrue(fused.sourceStatus!!.contains("补充 ${LyricSource.Netease.label}"))
        val manual = fused.copy(choice = LyricChoice(LyricSource.QQ, song),
            selection = selected.copy(document = LyricDocument(instrumental = true), supplementalSources = emptySet()))
        assertEquals("当前：${LyricSource.QQ.label} · 纯音乐 · 手动匹配", manual.sourceStatus)
    }

    @Test fun menuChecksAreBoundToRecordingAndRefreshClearsThePreviousMiss() = runBlocking {
        val resolver = object : LyricResolver {
            override suspend fun observe(request: LyricRequest, refresh: Boolean, checked: (LyricSourceCheck) -> Unit,
                update: (LyricSelection) -> Unit): LyricResolution {
                if (request.track == song) checked(LyricSourceCheck(LyricSource.QQ, refresh))
                return resolve(request, refresh, update)
            }
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit) =
                LyricResolution(selection(LyricSource.Netease, Lyrics.parse("[00:01]歌词正文")))
            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        val store = LyricsStore(CoroutineScope(coroutineContext), resolver, MemoryLyricPreferences())
        store.setTrack(song)
        assertEquals("自动优选中…", store.state.sourceStatus)
        yield()
        assertFalse(store.state.sourceEnabled(LyricSource.QQ))
        assertTrue(store.state.sourceEnabled(LyricSource.Automatic))
        assertTrue(store.state.sourceStatus!!.startsWith("当前：${LyricSource.Netease.label} · 逐行歌词"))
        store.refresh(song)
        yield()
        assertTrue(store.state.sourceEnabled(LyricSource.QQ))
        store.setTrack(song.copy(id = "5678"))
        yield()
        assertFalse(LyricSource.QQ in store.state.sourceChecks)
    }

    @Test
    fun localNetworkSettingDoesNotSuppressEmbeddedLyrics() = runBlocking {
        val local = song.copy(id = "local:test", localUri = "content://audio/test")
        val gateway = object : LyricGateway {
            override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?): List<String> = error("Automatic search is disabled")
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> = error("Automatic search is disabled")
            override suspend fun fetch(hit: LyricHit): TrackLyrics = error("Automatic search is disabled")
        }
        val repository = LyricRepository(gateway, LyricCache(folder.newFolder()),
            { track, _ -> LocalLyricInputs(track, mapOf(LyricSource.Embedded to Lyrics.document(plain()))) })
        val result = repository.resolve(LyricRequest(local), false) { }.selection
        assertEquals(LyricSource.Embedded, result?.source)
        assertEquals(lines, result?.document?.lines?.map(LyricLine::text))
    }

    @Test
    fun stableCrossSourceAlignmentSuppliesRecoveredWordWithoutRetimingOtherWordsOrForcingAMismatch() {
        val text = listOf("先唱一声", "夜里有光", "一起回家", "回到此处")
        val base = text.mapIndexed { index, t ->
            val at = 1_000L + 4_000L * index
            LyricLine(at, t, syllables = t.mapIndexed { i, c ->
                LyricSyllable(at + i * 210L, 210L, c.toString(),
                    if (i == 1 && index == 1) LyricTimingOrigin.Inferred else LyricTimingOrigin.Original)
            }, duration = 840)
        }
        val donor = base.mapIndexed { index, row ->
            row.copy(time = row.time + 80, translation = if (index == 1) "At night" else null,
                syllables = row.syllables.map { it.copy(time = it.time + 80, timing = LyricTimingOrigin.Original) })
        }.toMutableList().apply {
            val row = this[1]
            this[1] = row.copy(syllables = row.syllables.mapIndexed { j, word ->
                if (j == 1) word.copy(time = word.time + 25, duration = 185) else word
            })
        }
        val own = selection(LyricSource.Netease, base)
        val secondary = selection(LyricSource.QQ, donor)
        val merged = LyricFusion.supplement(own, secondary, song.duration)
        assertEquals(own.document.lines[1].syllables[0], merged.document.lines[1].syllables[0])
        assertEquals(LyricTimingOrigin.AlignedSource, merged.document.lines[1].syllables[1].timing)
        assertEquals(base[1].syllables[1].time + 25, merged.document.lines[1].syllables[1].time)
        assertEquals("At night", merged.document.lines[1].translation)
        assertEquals(setOf(LyricSource.QQ), merged.supplementalSources)
        val zeroBurst = base.toMutableList().apply {
            this[1] = this[1].copy(syllables = this[1].syllables.map {
                it.copy(time = this[1].time, duration = 0, timing = LyricTimingOrigin.Original, authoredOnset = true)
            })
        }
        val repairedBurst = LyricTimelinePreparation.prepare(zeroBurst)
        assertFalse(repairedBurst[1].hasPlayableWordTiming)
        val restoredFromDonor = LyricFusion.supplement(selection(LyricSource.Netease, repairedBurst), secondary, song.duration)
        assertTrue(restoredFromDonor.document.lines[1].hasPlayableWordTiming)
        assertEquals(LyricTimingOrigin.AlignedSource, restoredFromDonor.document.lines[1].syllables[1].timing)
        val shifted = donor.mapIndexed { index, row -> row.copy(time = row.time + 500 * index) }
        assertEquals(own, LyricFusion.supplement(own, selection(LyricSource.QQ, shifted), song.duration))
    }

    @Test fun networkRecoveryUpdatesAReadyOfflineDocumentOnlyOnce() = runBlocking {
        val refreshes = mutableListOf<Boolean>()
        val resolver = object : LyricResolver {
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution {
                refreshes += refresh
                val text = if (refresh) "[00:01]更新" else "[00:01]离线"
                return LyricResolution(selection(LyricSource.Netease, Lyrics.parse(text)), revalidateOnReconnect = !refresh)
            }
            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        val store = LyricsStore(CoroutineScope(coroutineContext), resolver, MemoryLyricPreferences())
        store.setTrack(song)
        yield()
        assertEquals(LyricStatus.Ready, store.state.status)
        assertEquals("离线", store.state.document!!.lines.single().text)
        store.networkReconnected()
        yield()
        store.networkReconnected()
        yield()
        assertEquals(listOf(false, true), refreshes)
        assertEquals("更新", store.state.document!!.lines.single().text)
    }

    @Test(timeout = 5_000)
    fun lateCancelledTrackCannotPublishAndDuplicateTrackUpdatesCoalesce() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val b = song.copy(id = "5678")
        var launches = 0
        val resolver = object : LyricResolver {
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution {
                launches++
                val result = selection(LyricSource.Netease, Lyrics.parse("[00:01]${request.track.id}"))
                if (request.track.id == song.id) withContext(NonCancellable) {
                    entered.complete(Unit)
                    late.await()
                    update(result)
                } else update(result)
                return LyricResolution(result)
            }
            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        val store = LyricsStore(CoroutineScope(coroutineContext), resolver, MemoryLyricPreferences())
        store.setTrack(song)
        entered.await()
        store.setTrack(song)
        store.setTrack(b)
        yield()
        assertEquals(b.id, store.state.trackId)
        assertEquals(LyricStatus.Ready, store.state.status)
        late.complete(Unit)
        yield()
        assertEquals(listOf(b.id), store.state.document?.lines?.map(LyricLine::text))
        assertEquals(2, launches)
        assertFalse(store.forTrack(song).resolved)
    }

    @Test
    fun onlineLyricCacheUsesAccessOrderAndDoesNotTouchDiskOnEveryRead() {
        val root = folder.newFolder()
        val cache = LyricCache(root, maxFiles = 2)
        cache.write("first", selection(LyricSource.QQ, Lyrics.parse("[00:01]First")), now = 1_000L)
        cache.write("second", selection(LyricSource.QQ, Lyrics.parse("[00:01]Second")), now = 2_000L)
        val firstFile = root.resolve("matches-v3/${Hashing.sha256Hex("first")}.json")
        val originalModified = firstFile.lastModified()

        assertNotNull(cache.read("first"))
        assertEquals("A hot read should only update the in-memory LRU", originalModified, firstFile.lastModified())
        cache.write("third", selection(LyricSource.QQ, Lyrics.parse("[00:01]Third")), now = 3_000L)

        assertNotNull("Recently accessed entry should remain", cache.read("first"))
        assertNull("Least recently used entry should be evicted", cache.read("second"))
        assertNotNull(cache.read("third"))
        assertEquals(2, root.resolve("matches-v3").listFiles { file -> file.extension == "json" }?.size)
    }

    @Test
    fun invalidAndOversizedOnlineLyricEntriesAreRemovedFromDiskAndIndex() {
        val root = folder.newFolder()
        val results = root.resolve("matches-v3").apply { mkdirs() }
        val oversized = results.resolve("${Hashing.sha256Hex("oversized")}.json")
        oversized.writeBytes(ByteArray(2 * 1024 * 1024 + 1))
        val malformed = results.resolve("${Hashing.sha256Hex("malformed")}.json")
        malformed.writeText("{")
        val cache = LyricCache(root)

        assertTrue(cache.onlineCacheBytes() > 2 * 1024 * 1024)
        assertNull(cache.read("oversized"))
        assertFalse(oversized.exists())
        assertNull(cache.read("malformed"))
        assertFalse(malformed.exists())
        assertEquals(0L, cache.onlineCacheBytes())
    }

    @Test
    fun userImportSurvivesCacheQuotaAndKeepsItsTimingOrigin() {
        val cache = LyricCache(folder.newFolder(), maxFiles = 1)
        val document = LyricDocument(listOf(LyricLine(1200, "詞", syllables = listOf(
            LyricSyllable(1200, 300, "詞", LyricTimingOrigin.Inferred)))))
        cache.keepImport(song.id, document)
        val first = selection(LyricSource.QQ, Lyrics.parse("[00:01]First"))
        cache.write("one", first, 1000)
        cache.write("two", first, 2000)
        assertEquals(1, listOfNotNull(cache.read("one"), cache.read("two")).size)
        assertEquals(document, cache.imported(song.id))
    }

    @Test
    fun oldFusionCacheIsIgnoredWhileUserImportsRemainAvailable() {
        val root = folder.newFolder()
        val cache = LyricCache(root)
        val track = selection(LyricSource.Netease, Lyrics.parse("[00:01]一行"))
        cache.keepImport(song.id, track.document)
        cache.write("request", track, 1000)
        assertTrue(root.resolve("matches-v3").renameTo(root.resolve("matches-v2")))

        val reopened = LyricCache(root)
        assertNull(reopened.read("request"))
        assertEquals(track.document, reopened.imported(song.id))
    }

    private fun selection(source: LyricSource, rows: List<LyricLine>): LyricSelection {
        val document = LyricDocument(rows)
        return LyricSelection(source, song, document, LyricMatch(104.0, LyricConfidence.Direct),
            LyricQuality.evaluate(document, song.duration))
    }

    private fun plain() = TrackLyrics(lines.mapIndexed { i, text -> formatLyricTime(2_000L + 6_000 * i) + text }.joinToString("\n"),
        "", "", "")

    private fun precise() = plain().copy(timed = lines.mapIndexed { i, text ->
        val at = 2_000L + 6_000 * i
        "[$at,1600]" + text.mapIndexed { pos, char -> "(${at + pos * 220},220,0)$char" }.joinToString("")
    }.joinToString("\n"))

    private class MemoryLyricPreferences : LyricPreferences {
        private val map = mutableMapOf<String, LyricChoice>()
        override var localNetwork = false
        override var folder: String? = null
        override fun choice(trackId: String) = map[trackId] ?: LyricChoice()
        override fun save(trackId: String, choice: LyricChoice) { map[trackId] = choice }
    }
}
