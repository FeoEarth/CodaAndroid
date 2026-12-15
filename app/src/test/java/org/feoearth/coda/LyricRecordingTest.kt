// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class LyricRecordingTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    @get:Rule val folder = TemporaryFolder()
    private val track = Track("302", "一首歌", "歌手", "专辑", duration = 30_000, providerSongID = "foreign", mediaMid = "hash")
    private val qq = track.copy(id = "qq:real", providerSongID = "552", mediaMid = "real")
    private val words = listOf("走过这条街", "抬头望夜空", "满天的星斗", "还有一盏灯", "陪我到天亮")

    private fun quality(resource: String, actual: Track) = PlaybackQualityState(resource, track.id, PlaybackOrigin(actual))

    @Test fun recordingGateRejectsEditionsAndVenuesEvenWhenTheBaseNameMatches() {
        val live = track.copy(title = "一首歌 (上海 Live)")
        assertNull(LyricMatching.automatic(live, qq))
        assertNull(LyricMatching.automatic(live, qq.copy(title = "一首歌 (北京 Live)")))
        assertNull(LyricMatching.automatic(track, qq.copy(title = "一首歌 (2024 Remastered)")))
        assertNull(LyricMatching.automatic(track.copy(title = "一首歌 (2022 Remastered)"),
            qq.copy(title = "一首歌 (2024 Remastered)")))
        assertNotNull(LyricMatching.automatic(track, qq))
        assertFalse(LyricRecording(live).accepts(selected(track).copy(binding = LyricRecording(track).binding)))
    }

    @Test fun queuePlatformAndLxMustResolveToActualCatalogWithoutLeakingForeignIdentifiers() {
        val state = quality("id", qq)
        val native = LyricRecording.from(track, "id", state)!!
        assertEquals(qq, native.actual)
        assertNull(LyricRecording.from(track, "id2", state))
        assertNull(LyricRecording.from(track, "id", state.copy(trackId = "old")))
        val facts = PlaybackResourceFacts(MusicProvider.QQ, "lx", null, null, null, null,
            matchedTrackId = qq.id, durationMs = 31_200, durationEvidence = AudioHeader.DurationEvidence.Actual,
            resourceIdentity = "https://example.invalid/signed")
        val lx = LyricRecording.from(track, "lx-id", quality("lx-id", track).copy(resource = facts))!!
        assertEquals(LyricSource.QQ, LyricSource.native(lx.actual))
        assertEquals(qq.id, lx.actual.id)
        assertEquals(31200L, lx.actual.duration)
        assertNull(lx.actual.providerSongID)
        assertNull(lx.actual.mediaMid)
        val request = LyricRequest(track, recording = lx)
        assertFalse(request.cacheKey.contains("signed"))
        assertNotEquals(LyricRequest(track, recording = native).cacheKey, request.cacheKey)
        assertNotEquals(LyricRequest(track).cacheKey, request.cacheKey)
        assertNotEquals(LyricRequest(track.copy(localUri = "content://test")).cacheKey,
            LyricRequest(track.copy(localUri = "content://test"), localNetwork = true).cacheKey)
    }

    @Test fun anotherRecordingCannotReadNativeOfflineLyricsOrManualOffsetKey() = runBlocking {
        val identity = LyricRecording(track, qq)
        val legacy = selected(track)
        val saved = legacy.copy(binding = track.id)
        assertFalse(identity.accepts(legacy))
        assertFalse(identity.accepts(saved))
        val offline = LyricRepository(Gateway(), LyricCache(folder.newFolder()), ::local,
            connected = { false }, offlineLyrics = { saved })
        val result = offline.resolve(LyricRequest(track, recording = identity), false) { fail("stale offline lyrics") }
        assertNull(result.selection)
        assertNotEquals(track.id, identity.storageId)
    }

    @Test(timeout = 5000) fun pendingSourceSwitchCannotPublishLateLyricsAndRollbackRestoresBinding() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val resolver = object : LyricResolver {
            override suspend fun resolve(request: LyricRequest, refresh: Boolean, update: (LyricSelection) -> Unit): LyricResolution {
                val actual = request.recording.actual
                if (actual == track && !entered.isCompleted) withContext(NonCancellable) {
                    entered.complete(Unit)
                    finish.await()
                    update(selected(actual))
                }
                return LyricResolution(selected(actual))
            }
            override suspend fun manualSearch(track: Track, source: LyricSource, query: String) = emptyList<LyricHit>()
        }
        val store = LyricsStore(this, resolver, Preferences())
        store.bind(track, "first", quality("first", track))
        entered.await()
        store.bind(track, "second", quality("first", track))
        assertEquals(LyricStatus.Loading, store.state.status)
        assertNull(store.state.document)
        store.bind(track, "second", quality("second", qq))
        yield()
        finish.complete(Unit)
        yield()
        assertEquals(track.id, store.state.trackId)
        assertEquals(qq, store.state.selection?.recording)
        assertFalse(store.bind(track, "second", quality("first", track)))
        store.bind(track, "restored", quality("restored", track))
        yield()
        assertEquals(track, store.state.selection?.recording)
    }

    @Test(timeout = 5000) fun duplicateRequestReplaysAndCancellingFirstReaderDoesNotCancelSecond() = runBlocking {
        val calls = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = object : Gateway() {
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                assertEquals(qq.id, hit.recording.id)
                calls.incrementAndGet()
                entered.complete(Unit)
                release.await()
                return precise()
            }
        }
        val request = LyricRequest(track, recording = LyricRecording(track, qq))
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), ::local)
        val first = async { repo.resolve(request, false) {} }
        entered.await()
        val updates = mutableListOf<LyricSelection>()
        val other = async(start = CoroutineStart.UNDISPATCHED) { repo.resolve(request, false) { updates += it } }
        first.cancelAndJoin()
        release.complete(Unit)
        val result = other.await().selection!!
        assertEquals(1, calls.get())
        assertEquals(result, updates.single())
        assertEquals(qq.id, result.recording?.id)
        assertEquals(result, repo.resolve(request, false) {}.selection)
        assertEquals(1, calls.get())
    }

    @Test(timeout = 7000) fun lateNativeClockConfirmsTheProgressiveWinnerWithoutMovingItsNotes() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val first = CompletableDeferred<LyricSelection>()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String) =
                if (source == LyricSource.QQ) listOf(LyricHit(source, qq)) else emptyList()

            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                if (hit.source == LyricSource.QQ) return precise()
                release.await()
                return TrackLyrics(words.mapIndexed { i, word -> formatLyricTime(1200L + i * 5500) + word }
                    .joinToString("\n"), "", "", "")
            }
        }
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), ::local)
        val job = async { repo.resolve(LyricRequest(track), false) { first.complete(it) } }
        val fast = withTimeout(3000) { first.await() }
        assertEquals(LyricSource.QQ, fast.source)
        assertEquals(1000L, fast.document.lines.first().time)
        release.complete(Unit)
        val final = job.await().selection!!
        assertEquals(fast.document, final.document)
        assertEquals(1000L, final.document.lines.first().time)
        assertEquals(1000L, final.document.lines.first().syllables.first().time)
        assertTrue(final.document.lines.first().syllables.all { it.timing == LyricTimingOrigin.Original })
        assertTrue(final.supplementalSources.isEmpty())
    }

    @Test(timeout = 8000) fun stalledFollowUpCannotHoldAnAlignedPartialFusionForTheProviderTimeout() = runBlocking {
        val nativePublished = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val queries = AtomicInteger()
        val native = words + "留下最后一句"
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (source != LyricSource.QQ) return emptyList()
                nativePublished.await()
                if (queries.incrementAndGet() == 1) return listOf(LyricHit(source, qq))
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            }

            override suspend fun fetch(hit: LyricHit) = if (hit.source == LyricSource.QQ) precise() else
                TrackLyrics(native.mapIndexed { i, word -> formatLyricTime(1000L + i * 5500) + word }
                    .joinToString("\n"), "", "", "")
        }
        val cache = LyricCache(folder.newFolder())
        val request = LyricRequest(track)
        val repo = LyricRepository(gateway, cache, ::local)
        val result = repo.resolve(request, false) { nativePublished.complete(Unit) }
        val fused = requireNotNull(result.selection)
        assertEquals(native, fused.document.lines.map { it.text })
        assertTrue(fused.quality.wordCoverage > 0 && !fused.canFinishEarly)
        assertTrue(cancelled.isCompleted)
        assertEquals(2, queries.get())
        assertEquals(0L, cache.read(request.cacheKey)!!.savedAt)
    }

    @Test fun automaticSearchDoesNotRetryARejectedCatalogueWithOtherKeywords() = runBlocking {
        var calls = 0
        val search = LyricProviderSearch(object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                calls++
                throw LyricException(LyricFailure.Rejected)
            }
        })
        val failure = runCatching { search.find(track, LyricSource.QQ, native = false) }.exceptionOrNull()
        assertEquals(LyricFailure.Rejected, (failure as LyricException).failure)
        assertEquals(1, calls)
    }

    @Test(timeout = 6000) fun initialEmptyOrFailedLookupRetriesInPlace() = runBlocking {
        val calls = AtomicInteger()
        val gateway = object : Gateway() {
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                if (calls.incrementAndGet() == 1) throw IOException("transient")
                return precise()
            }
        }
        val store = LyricsStore(this, LyricRepository(gateway, LyricCache(folder.newFolder()), ::local), Preferences())
        store.setTrack(track)
        withTimeout(4500) { while (store.state.status == LyricStatus.Loading) delay(10) }
        assertEquals(LyricStatus.Ready, store.state.status)
        assertEquals(2, calls.get())
        assertEquals(words, store.state.document?.lines?.map { it.text })
    }

    @Test(timeout = 5000) fun failedReadLeavesOtherRecordingsAndSameKeyRetriesAlive() = runBlocking {
        val flights = LyricFlights()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val other = async {
            flights.resolve("other", {}) {
                entered.complete(Unit)
                release.await()
                LyricResolution(selected(qq))
            }
        }
        entered.await()
        val failure = runCatching {
            flights.resolve("track", {}) { throw IOException("unreadable sidecar") }
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        release.complete(Unit)
        assertEquals(qq, other.await().selection?.recording)
        val retry = flights.resolve("track", {}) { LyricResolution(selected(track)) }
        assertEquals(track, retry.selection?.recording)
    }

    @Test(timeout = 7000) fun providerConcurrencyIsBoundedWhileEarlierProvidersStall() = runBlocking {
        val count = AtomicInteger()
        val peak = AtomicInteger()
        val full = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                val current = count.incrementAndGet()
                peak.updateAndGet { maxOf(it, current) }
                if (current == 3) full.complete(Unit)
                try { release.await() } finally { count.decrementAndGet() }
                return emptyList()
            }
        }
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), ::local)
        val task = async { repo.resolve(LyricRequest(track), false) {} }
        withTimeout(4000) { full.await() }
        delay(240)
        release.complete(Unit)
        assertNull(task.await().selection)
        assertEquals(3, peak.get())
    }

    private fun precise() = TrackLyrics("", "", words.mapIndexed { i, word ->
        val start = 1000L + i * 5500
        "[$start,1500]" + word.mapIndexed { n, c -> "(${start + n * 300},300,0)$c" }.joinToString("")
    }.joinToString("\n"), "")

    private fun selected(song: Track): LyricSelection {
        val doc = Lyrics.document(precise())
        return LyricSelection(LyricSource.native(song)!!, song, doc, LyricMatch(104.0, LyricConfidence.Direct),
            LyricQuality.evaluate(doc, song.duration))
    }

    private fun local(song: Track, folder: String?) = LocalLyricInputs(song, emptyMap())

    private open class Gateway : LyricGateway {
        override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> = emptyList()
        override suspend fun fetch(hit: LyricHit) = TrackLyrics("", "", "", "")
        override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
    }

    private class Preferences : LyricPreferences {
        override var localNetwork = false
        override var folder: String? = null
        override fun choice(trackId: String) = LyricChoice()
        override fun save(trackId: String, choice: LyricChoice) = Unit
    }
}
