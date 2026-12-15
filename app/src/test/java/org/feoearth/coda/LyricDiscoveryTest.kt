// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class LyricDiscoveryTest {
    @get:Rule val registry: org.junit.rules.TestRule = RegisteredPlatforms()
    @get:Rule val folder = TemporaryFolder()
    private val song = Track("100", "Song", "Artist", "Record", duration = 28_000)
    private val hit = song.copy(id = "qq:words")
    private val request = LyricRequest(song)
    private val words = listOf("夜色", "歌声", "月亮", "天边", "歌声", "远方")
    private val plain = emptyLyrics.copy(original = words.mapIndexed { i, w ->
        formatLyricTime(1000L + 5000 * i) + w
    }.joinToString("\n"))
    private val full = plain.copy(timed = words.mapIndexed { i, word ->
        val at = 1000L + 5000 * i
        "[$at,720]($at,250,0)${word.first()}(${at + 250},470,0)${word.last()}"
    }.joinToString("\n"))

    private open inner class Gateway : LyricGateway {
        val calls = AtomicInteger()
        var upgraded = true
        override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
            calls.incrementAndGet()
            return if (upgraded && source == LyricSource.QQ) listOf(LyricHit(source, hit)) else emptyList()
        }
        override suspend fun fetch(hit: LyricHit): TrackLyrics {
            calls.incrementAndGet()
            return if (hit.recording == song) plain else full
        }
        override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
    }

    @Test fun aRecentUnreviewedCacheIsAPreviewAndDoesNotBlockRecompetition() = runBlocking {
        val cache = LyricCache(folder.newFolder())
        val old = plain.providerDocument(song.duration)
        cache.write(request.cacheKey, LyricSelection(LyricSource.Netease, song, old,
            LyricMatch(104.0, LyricConfidence.Direct, 0), LyricQuality.evaluate(old, song.duration),
            binding = request.recording.binding), 1_000, setOf(LyricSource.QQ))
        val gateway = Gateway()
        val repo = LyricRepository(gateway, cache, { t, _ -> LocalLyricInputs(t, emptyMap()) }, now = { 1_001 })
        val shown = mutableListOf<LyricSelection>()
        val checked = mutableListOf<LyricSourceCheck>()
        val result = repo.observe(request, false, checked::add, shown::add).selection!!
        assertEquals(listOf(0.0, 1.0), shown.map { it.quality.wordCoverage })
        assertEquals(LyricSource.QQ, result.source)
        assertFalse(checked.any { it.source == LyricSource.QQ && !it.available })
        assertEquals(request.recording.binding, result.binding)
        assertTrue(gateway.calls.get() > 0)
        val count = gateway.calls.get()
        assertEquals(result, repo.resolve(request, false) {}.selection)
        assertEquals(count, gateway.calls.get())
    }

    private fun partial(index: Int) = full.copy(timed = full.timed.lines()
        .filterIndexed { i, _ -> i != index }.joinToString("\n"))

    @Test(timeout = 10_000) fun oldReviewedCompositeIsAPreviewAndCannotSuppressIndependentWords() = runBlocking {
        val root = folder.newFolder()
        val cache = LyricCache(root)
        val doc = full.providerDocument(song.duration)
        val old = LyricSelection(LyricSource.Netease, song, doc, LyricMatch(104.0, LyricConfidence.Direct),
            LyricQuality.evaluate(doc, song.duration), setOf(LyricSource.QQ), binding = request.recording.binding)
        cache.write(request.cacheKey, old, 1_000, reviewed = true)
        val file = root.resolve("matches-v3").listFiles()!!.single()
        val legacy = org.json.JSONObject(file.readText()).put("ranking", 1)
        legacy.remove("bodyFused")
        file.writeText(legacy.toString())
        val preview = cache.read(request.cacheKey)!!
        assertFalse(preview.reusable(1_001, automatic = true))
        assertEquals(doc, preview.selection.document)
        assertTrue(preview.selection.supplementalSources.isEmpty())
        val gateway = object : Gateway() {
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls.incrementAndGet()
                return if (hit.recording == song) partial(2) else full
            }
        }
        val repo = LyricRepository(gateway, cache, { t, _ -> LocalLyricInputs(t, emptyMap()) }, now = { 1_001 })
        val shown = mutableListOf<LyricSelection>()
        val result = repo.resolve(request, false, shown::add).selection!!
        assertEquals(preview.selection, shown.first())
        assertEquals(hit, result.recording)
        assertEquals(doc, result.document)
        assertFalse(result.bodyFused)
        assertTrue(result.supplementalSources.isEmpty())
        val calls = gateway.calls.get()
        assertTrue(calls >= 2)
        assertEquals(result, repo.resolve(request, false) {}.selection)
        assertEquals(calls, gateway.calls.get())
    }

    @Test(timeout = 10_000) fun complementaryEarlySheetsCannotPreemptTheIndependentWinner() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val early = hit.copy(id = "qq:partial")
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (source != LyricSource.QQ) return emptyList()
                ready.await()
                return listOf(LyricHit(source, early), LyricHit(source, hit))
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls.incrementAndGet()
                return when (hit.recording) {
                    song -> partial(2)
                    early -> partial(3)
                    else -> full
                }
            }
        }
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), { t, _ -> LocalLyricInputs(t, emptyMap()) })
        val shown = mutableListOf<LyricSelection>()
        val result = repo.resolve(request, false) { shown += it; ready.complete(Unit) }.selection!!
        assertTrue(shown.first().quality.wordCoverage in 0.5..0.99)
        assertTrue(shown.none { it.bodyFused })
        assertEquals(3, gateway.calls.get())
        assertEquals(hit, result.recording)
        assertEquals(full.providerDocument(song.duration), result.document)
        assertTrue(result.supplementalSources.isEmpty())
    }

    @Test fun exhaustedLowResultIsThrottledThenEligibleForUpgrade() = runBlocking {
        val gateway = Gateway().apply { upgraded = false }
        var now = 10_000L
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), { t, _ -> LocalLyricInputs(t, emptyMap()) },
            now = { now })
        val result = repo.resolve(request, false) {}.selection!!
        assertEquals(LyricSource.Netease, result.source)
        val count = gateway.calls.get()
        gateway.upgraded = true
        now += 10_000
        assertEquals(result, repo.resolve(request, false) {}.selection)
        assertEquals(count, gateway.calls.get())
        now += 100_000
        assertEquals(LyricSource.QQ, repo.resolve(request, false) {}.selection!!.source)
    }

    @Test(timeout = 6_000) fun lateClockResumesTheSameCatalogueAfterRejectingAProvisionalEdition() = runBlocking {
        val first = CompletableDeferred<Unit>()
        assertTrue(LyricQuality.evaluate(full.providerDocument(song.duration), song.duration).high)
        val wrong = hit.copy(id = "qq:different")
        val matches = AtomicInteger()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (source != LyricSource.QQ) return emptyList()
                matches.incrementAndGet()
                return listOf(LyricHit(source, wrong), LyricHit(source, hit))
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls.incrementAndGet()
                return when (hit.recording) {
                    song -> { first.await(); plain }
                    wrong -> full.copy(original = "", timed = full.timed.replace(Regex("[一-鿿]"), "甲"))
                    else -> full
                }
            }
        }
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), { t, _ -> LocalLyricInputs(t, emptyMap()) })
        val winner = repo.resolve(request, false) { if (it.recording == wrong) first.complete(Unit) }.selection!!
        assertEquals(hit, winner.recording)
        assertEquals(words, winner.document.lines.map { it.text })
        assertEquals(1, matches.get())
        assertEquals(3, gateway.calls.get())
    }

    @Test(timeout = 8_000) fun fastCompleteNativeLeavesTimeForQqAndReplacesTheOldReviewedCache() = runBlocking {
        val root = folder.newFolder()
        val cache = LyricCache(root)
        val oldDoc = full.copy(translation = "[00:06]line").providerDocument(song.duration)
        val old = LyricSelection(LyricSource.Netease, song, oldDoc, LyricMatch(104.0, LyricConfidence.Direct, 0),
            LyricQuality.evaluate(oldDoc, song.duration), binding = request.recording.binding)
        cache.write(request.cacheKey, old, 1_000, reviewed = true)
        val file = root.resolve("matches-v3").listFiles()!!.single()
        file.writeText(org.json.JSONObject(file.readText()).put("ranking", 2).toString())
        val started = CompletableDeferred<Unit>()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (source != LyricSource.QQ) return emptyList()
                started.complete(Unit)
                kotlinx.coroutines.delay(1_100)
                return listOf(LyricHit(source, hit))
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls.incrementAndGet()
                if (hit.recording == song) {
                    started.await()
                    return full.copy(translation = "[00:06]line")
                }
                return full
            }
        }
        val repo = LyricRepository(gateway, cache, { t, _ -> LocalLyricInputs(t, emptyMap()) }, now = { 1_001 })
        val shown = mutableListOf<LyricSelection>()
        val winner = repo.resolve(request, false, shown::add).selection!!
        assertEquals(old, shown.first())
        assertEquals(LyricSource.QQ, shown.last().source)
        assertEquals(hit, winner.recording)
        assertEquals("line", winner.document.lines[1].translation)
        assertEquals(winner, repo.resolve(request, false) {}.selection)
        assertEquals(2, gateway.calls.get())
    }

    @Test fun pendingPriorityDoesNotMakeACompletePreviewReusableForAWeek() {
        val cache = LyricCache(folder.newFolder())
        val doc = full.providerDocument(song.duration)
        val current = LyricSelection(LyricSource.Netease, song, doc, LyricMatch(104.0, LyricConfidence.Direct, 0),
            LyricQuality.evaluate(doc, song.duration), binding = request.recording.binding)
        assertTrue(current.canFinishEarly)
        cache.write(request.cacheKey, current, 1_000, reviewed = true, priorityPending = true)
        val preview = cache.read(request.cacheKey)!!
        assertTrue(preview.reusable(90_999, automatic = true))
        assertFalse(preview.reusable(91_000, automatic = true))
        assertTrue(preview.reusable(91_000, automatic = false))
    }

    @Test(timeout = 6_000) fun completeNativeDoesNotCancelACorroboratingTranslationAlreadyInFlight() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val visible = CompletableDeferred<Unit>()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                if (source != LyricSource.QQ) return emptyList()
                started.complete(Unit)
                visible.await()
                return listOf(LyricHit(source, hit))
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls.incrementAndGet()
                if (hit.recording == song) {
                    started.await()
                    return full
                }
                return plain.copy(translation = "[00:06]first refrain\n[00:21]second refrain")
            }
        }
        val repo = LyricRepository(gateway, LyricCache(folder.newFolder()), { t, _ -> LocalLyricInputs(t, emptyMap()) })
        val shown = mutableListOf<LyricSelection>()
        val winner = repo.resolve(request, false) { shown += it; visible.complete(Unit) }.selection!!
        assertEquals(listOf("first refrain", "second refrain"), winner.document.lines.mapNotNull { it.translation })
        assertEquals(full.providerDocument(song.duration).lines.map { it.syllables }, winner.document.lines.map { it.syllables })
        assertEquals(setOf(LyricSource.QQ), winner.supplementalSources)
        assertEquals(2, shown.size)
        assertEquals(2, gateway.calls.get())
    }
}
