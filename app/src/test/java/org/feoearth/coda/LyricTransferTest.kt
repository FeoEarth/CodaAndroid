// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections

/** Anonymized timings sampled from 陈奕迅《爱情转移》. Text, names, identifiers
 * and production credits are replaced. Phrase boundaries, repetitions and the
 * soundtrack's single changed character are preserved. No network is required. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class, sdk = [35])
class LyricTransferTest {
    @get:org.junit.Rule
    val registry: org.junit.rules.TestRule = org.feoearth.coda.RegisteredPlatforms()

    @get:Rule val folder = TemporaryFolder()
    private val song = Track("123", "四季旅途", "李小星", "录音室", duration = 259_986)
    private val bodian = song.copy(id = "bodian:1", duration = 260_000)
    private val qq = song.copy(id = "qq:soundtrack", album = "电影", duration = 255_000)
    private fun fixture(name: String) = requireNotNull(javaClass.getResource("/lyrics/transfer/$name")).readText()
    private val lrc by lazy { TrackLyrics(fixture("studio.lrc"), "", "", "") }
    private val detailed by lazy { TimedLyricFormats.decodeLyrics(fixture("studio.lrcx")) }
    private val soundtrack by lazy { TrackLyrics("", "", fixture("soundtrack.qrc.txt"), "") }

    private fun selection(track: Track, payload: TrackLyrics): LyricSelection {
        val doc = Lyrics.document(payload, song.duration, track = song)
        val match = if (track == song) LyricMatch(104.0, LyricConfidence.Direct, 0)
            else requireNotNull(LyricMatching.automatic(song, track, instrumental = false))
        return LyricSelection(LyricSource.native(track)!!, track, doc, match, LyricQuality.evaluate(doc, song.duration))
    }

    @Test fun studioRetainsItsWholeWordsAndLayoutThroughFusionCacheAndInk() {
        val direct = selection(song, lrc)
        val words = selection(bodian, detailed)
        assertEquals(45, direct.document.lines.size)
        assertEquals(66, words.document.lines.size)
        assertEquals(22_957L, words.document.lines.first().time)
        assertEquals(539, words.document.lines.sumOf { it.syllables.sumOf(LyricSyllable::spokenUnits) })
        val merged = LyricCandidates.select(listOf(direct, words), song.duration)
        assertEquals(merged, LyricCandidates.select(listOf(words, direct), song.duration))
        assertEquals(LyricSource.Bodian, merged.source)
        assertTrue(merged.supplementalSources.isEmpty())
        assertEquals(words.document, merged.document)
        assertEquals("逐字歌词", merged.document.type)
        assertTrue(merged.canFinishEarly)
        assertEquals(1.0, merged.quality.wordCoverage, 0.0)
        assertEquals(words.document.lines.map { it.text }, merged.document.lines.map { it.text })
        val restored = LyricCodec.decodeSelection(JSONObject(LyricCodec.encodeSelection(merged).toString()))
        assertEquals(merged, restored)
        val rows = lyricDisplayRows(restored.document.lines).filterNot(LyricLine::isInterlude)
        val glyphs = rows.flatMap { LyricInkTiming(it, true).glyphs }
        assertEquals(539, glyphs.size)
        val notes = words.document.lines.flatMap { it.syllables }.filter { it.spokenUnits > 0 }
        assertEquals(listOf(0L), notes.zip(glyphs).map { (note, glyph) ->
            Math.round(glyph.startsAt * 1000) - note.time
        }.distinct())
        assertEquals(notes.map { it.duration }, glyphs.map { Math.round((it.endsAt - it.startsAt) * 1000) })
        val bt = BluetoothLyricTimeline(restored.document)
        assertNull(bt.frame(song.id, 1000, 1f, 0, BluetoothLyricProfile()).overlay)
        assertEquals(rows.first().text, bt.frame(song.id, 23_000, 1f, 0, BluetoothLyricProfile()).overlay?.first)
    }

    @Test fun albumLengthAloneDoesNotValidateOrExcludeAnEdition() {
        val direct = selection(song, lrc)
        val movie = selection(qq, soundtrack)
        assertEquals(4986L, movie.match.durationDifference)
        assertEquals(LyricConfidence.Metadata, movie.match.confidence)
        assertTrue(LyricFusion.agrees(direct.document, movie.document))
        val confirmed = LyricCandidates.select(listOf(direct, movie), song.duration)
        assertEquals(LyricSource.QQ, confirmed.source)
        assertEquals(66, confirmed.document.lines.size)
        assertTrue(confirmed.canFinishEarly)
        val collection = selection(bodian.copy(id = "bodian:2", album = "精选", duration = 262_000),
            TimedLyricFormats.decodeLyrics(fixture("collection.lrcx")))
        assertEquals(51, collection.document.lines.size)
        assertFalse(LyricFusion.agrees(direct.document, collection.document))
        assertEquals(direct, LyricCandidates.select(listOf(direct, collection), song.duration))
        val id = "US-A12-23-45678"
        assertEquals(LyricConfidence.Recording, LyricMatching.automatic(song.copy(isrc = id),
            qq.copy(isrc = "usa122345678", duration = 246_000))?.confidence)
        assertNull(LyricMatching.automatic(song.copy(isrc = id), qq.copy(isrc = "USA122345679")))
        assertNull(LyricMatching.automatic(song, qq.copy(title = "四季旅途 (现场)")))
        assertNull(LyricMatching.automatic(song, bodian.copy(album = "巡回演唱会")))
        assertNotNull(LyricMatching.automatic(song, qq.copy(artist = "李小星（River Park）"), instrumental = false))
        assertNotNull(LyricMatching.automatic(song.copy(artist = "River Park"), qq.copy(artist = "李小星（River Park）"),
            instrumental = false))
    }

    @Test fun singleProviderContinuesAfterAnEmptyHitAndManualSelectionIsExact() = runBlocking {
        val empty = qq.copy(id = "qq:empty")
        val attempts = mutableListOf<String>()
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                assertEquals(LyricSource.QQ, source)
                return if (attempts.isEmpty()) listOf(LyricHit(source, empty))
                    else listOf(LyricHit(source, empty), LyricHit(source, qq))
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                attempts += hit.recording.id
                return if (hit.recording == empty) emptyLyrics else soundtrack
            }
        }
        val repo = repository(gateway)
        val result = repo.resolve(LyricRequest(song, LyricChoice(LyricSource.QQ)), false) {}.selection!!
        assertEquals(listOf(empty.id, qq.id), attempts)
        assertTrue(result.supplementalSources.isEmpty())
        val manual = repo.resolve(LyricRequest(song, LyricChoice(LyricSource.QQ, empty)), false) {}
        assertNull(manual.selection)
        assertFalse(manual.failed)
        assertEquals(listOf(empty.id, qq.id, empty.id), attempts)
    }

    @Test fun almostCompleteNativeIsRevalidatedAndAWeakerRefreshCannotOverwriteIt() = runBlocking {
        val partial = detailed.copy(timed = detailed.timed.lines().filterIndexed { i, _ -> i != 8 }.joinToString("\n"))
        val first = selection(song, partial)
        assertTrue(first.quality.wordCoverage in .86.. .99999)
        assertFalse(first.canFinishEarly)
        assertFalse(CachedLyrics(first, 1000).fresh(1_000 + 16 * 60_000))
        val calls = Collections.synchronizedList(mutableListOf<String>())
        var good = true
        val gateway = object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> =
                if (source == LyricSource.Bodian && good) listOf(LyricHit(source, bodian)) else emptyList()
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                calls += hit.recording.id
                return if (hit.recording == song) partial else detailed
            }
        }
        val repo = repository(gateway)
        val request = LyricRequest(song)
        val full = repo.resolve(request, false) {}.selection!!
        assertTrue(full.canFinishEarly)
        assertEquals(listOf(song.id, bodian.id), calls)
        good = false
        assertEquals(full.document, repo.resolve(request, false) {}.selection!!.document)
        assertEquals(2, calls.size)
        val refreshed = repo.resolve(request, true) {}.selection!!
        assertEquals(1.0, refreshed.quality.wordCoverage, 0.0)
        assertEquals(full.document.lines.map { it.syllables }, refreshed.document.lines.map { it.syllables })
    }

    @Test fun standaloneHeaderRequiresARealIdentityPairAndDoesNotEatTheRefrain() {
        val doc = Lyrics.document(TrackLyrics("""
            [00:00]四季旅途
            [00:01]李小星 (River Park)
            [00:02]作词：某人
            [00:08]四季旅途
            [00:12]四季旅途 - 一路上
            [00:15]李小星
        """.trimIndent(), "", "", ""), song.duration, track = song)
        assertEquals(listOf("四季旅途", "四季旅途 - 一路上", "李小星"), doc.lines.map { it.text })
    }

    @Test fun aSeparatedEnglishAliasNeedsTheActualSingerAndAHeaderBlock() {
        val identity = song.copy(artists = listOf(TrackArtist(song.artist, aliases = listOf("River Park"))))
        val doc = Lyrics.document(TrackLyrics("""
            [00:00]四季旅途
            [00:01]李小星
            [00:02]River Park
            [00:03]编曲：某人
            [00:07]River Park
            [00:09]四季旅途
        """.trimIndent(), "", "", ""), song.duration, track = identity)
        assertEquals(listOf("River Park", "四季旅途"), doc.lines.map { it.text })
    }

    @Test fun completeSingleProviderStopsAfterOneUsableHit() = runBlocking {
        var searches = 0
        var fetches = 0
        val repo = repository(object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String): List<LyricHit> {
                searches++
                return listOf(qq, qq.copy(id = "qq:b", duration = 254_000)).map { LyricHit(source, it) }
            }
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                fetches++
                return soundtrack
            }
        })
        val request = LyricRequest(song, LyricChoice(LyricSource.QQ))
        repeat(2) {
            val result = repo.resolve(request, false) {}.selection!!
            assertTrue(result.quality.high)
            assertFalse(result.canFinishEarly) // wider match uncorroborated by a recording clock
        }
        assertEquals(1, searches)
        assertEquals(1, fetches)
    }

    @Test fun weakerAlternativesCannotExtendTheLifetimeOfAStaleWinner() = runBlocking {
        val request = LyricRequest(song)
        val cache = LyricCache(folder.newFolder())
        val winner = LyricCandidates.select(listOf(selection(song, lrc), selection(bodian, detailed)), song.duration)
            .copy(binding = request.recording.binding)
        cache.write(request.cacheKey, winner, 1234L)
        val repo = LyricRepository(object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String) = emptyList<LyricHit>()
            override suspend fun fetch(hit: LyricHit) = lrc
        }, cache, { t, _ -> LocalLyricInputs(t, emptyMap()) }, now = { 10 * 86_400_000L },
            onResolved = { _, _ -> fail("A stale result was saved as fresh") })
        assertEquals(winner, repo.resolve(request, false) {}.selection)
        assertEquals(1234L, cache.read(request.cacheKey)!!.savedAt)
    }

    @Test fun parserTwoOfflineRowsAreServedOfflineAndReplacedOnReconnectWithoutChangingImports() = runBlocking {
        val request = LyricRequest(song)
        val root = folder.newFolder()
        val offline = OfflineMetadataStore(root)
        val cache = LyricCache(folder.newFolder())
        val old = selection(song, lrc).copy(binding = request.recording.binding)
        offline.saveLyrics(song.id, old)
        cache.keepImport(song.id, old.document)
        val file = root.resolve("lyrics").listFiles()!!.single()
        file.writeText(JSONObject(file.readText()).apply { getJSONObject("lyrics").put("parser", 2) }.toString())
        assertTrue(offline.needsLyrics(song.id, request.recording))
        var connected = false
        val repo = LyricRepository(object : Gateway() {
            override suspend fun search(source: LyricSource, keyword: String) = emptyList<LyricHit>()
            override suspend fun fetch(hit: LyricHit): TrackLyrics {
                assertTrue(connected)
                return detailed
            }
        }, cache, { t, _ -> LocalLyricInputs(t, emptyMap()) }, connected = { connected },
            offlineLyrics = offline::readLyrics, onResolved = { t, result -> offline.saveLyrics(t.id, result) })
        val stale = repo.resolve(request, false) {}
        assertTrue(stale.selection!!.outdated)
        assertTrue(stale.revalidateOnReconnect)
        connected = true
        val current = repo.resolve(request, false) {}.selection!!
        assertTrue(current.canFinishEarly)
        assertFalse(offline.needsLyrics(song.id, request.recording))
        assertEquals(current, offline.readLyrics(song.id))
        assertEquals(old.document, cache.imported(song.id))
    }

    private fun repository(gateway: Gateway) = LyricRepository(gateway, LyricCache(folder.newFolder()),
        { t, _ -> LocalLyricInputs(t, emptyMap()) })

    private abstract class Gateway : LyricGateway {
        override suspend fun artistAliases(provider: MusicProvider, id: Long, remoteId: String?) = emptyList<String>()
    }
}
