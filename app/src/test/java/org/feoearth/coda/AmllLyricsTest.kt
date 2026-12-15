// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AmllLyricsTest {
    @get:Rule val directory = TemporaryFolder()
    private val track = Track("42", "Sample", "Singer", "Record", duration = 20_000)
    private val index = """{"metadata":[["musicName",["Sample"]],["artists",["Singer"]],["album",["Record"]],
        ["ncmMusicId",["42","43"]],["qqMusicId",["00mid"]],["spotifyId",["song"]],["appleMusicId",["23"]]],
        "rawLyricFile":"one.ttml"}""".replace("\n", "")

    private val xml = """<tt xmlns:amll="urn:amll" xmlns:ttm="urn:ttm"><head><metadata>
        <amll:meta key="musicName" value="Sample"/><amll:meta key="artists" value="Singer"/>
        <amll:meta key="ttmlAuthorGithubLogin" value="Editor"/>
        </metadata></head><body dur="00:20.000"><div>""" +
        listOf(1, 5, 10, 16).joinToString("") {
            """<p begin="${it}s" end="${it + 2}s"><span begin="${it}s" end="${it + 1}s">line </span><span begin="${it + 1}s" end="${it + 2}s">$it</span><span ttm:role="x-translation">译文</span></p>"""
        } + "</div></body></tt>"

    @Test fun newestSubmissionAndPlatformNamespacesAreKeptSeparate() {
        val parsed = AmllIndex.parse((index + "\ninvalid\n" + index.replace("one.ttml", "last.ttml")).toByteArray())
        assertEquals("last.ttml", parsed.entries.single().raw)
        for ((id, expected) in mapOf("43" to "ncm-lyrics/43", "qq:00mid" to "qq-lyrics/00mid",
                "spotify:song" to "spotify-lyrics/song", "apple-music:23" to "am-lyrics/23")) {
            assertEquals("amll:$expected.ttml", parsed.direct(track.copy(id = id))?.id)
        }
        assertEquals("amll:qq-lyrics/00mid.ttml", parsed.direct(track.copy(id = "qq:77",
            opaqueData = """{"qqMid":"00mid"}"""))?.id)
        assertNull(parsed.direct(track.copy(id = "qq:42")))
        assertNull(parsed.direct(track.copy(localUri = "content://local")))
        assertNull(parsed.direct(track.copy(privateCloud = true)))
        assertNull(parsed.direct(track.copy(id = "unresolved:netease:42", sourceId = "netease", remoteId = "42")))
        for (path in listOf("ncm-lyrics/../a.ttml", "qq-lyrics/a%2Fb.ttml", "raw-lyrics/a.ttml?b", "evil/a.ttml"))
            assertFalse(validAmllPath(path))
        assertEquals(1, parsed.search("singer sample").size)
        assertTrue(parsed.alternatives(track.copy(title = "Sample (Live)")).isEmpty())
        assertTrue(parsed.alternatives(track.copy(artist = "Someone else")).isEmpty())
    }

    @Test fun dailyCacheCoalescesConcurrentSearchesFallsBackAndThrottlesFailures() = runBlocking {
        var now = System.currentTimeMillis()
        var count = 0
        val storage = AmllStorage(directory.root, { now }) { _, _ ->
            delay(5)
            if (++count > 1) throw IOException()
            index.toByteArray()
        }
        val all = List(4) { async { storage.index() } }.awaitAll()
        assertTrue(all.all { it != null && it === all.first() })
        assertEquals(1, count)
        assertNotNull(AmllStorage(directory.root, { now + 60_000 }) { _, _ -> error("disk cache missed") }.index())
        now += 86_400_000
        assertSame(all.first(), storage.index())
        assertSame(all.first(), storage.index())
        assertEquals(3, count)
        now += 600_000
        assertNotNull(storage.index())
        assertEquals(5, count)
    }

    @Test fun directCrossPlatformManualAndQualitySelectionUseTheSameTtml() = runBlocking {
        val requests = mutableListOf<String>()
        val amll = AmllLyrics(AmllStorage(directory.root) { _, path ->
            requests.add(path)
            if (path.endsWith("jsonl")) index.toByteArray() else xml.toByteArray()
        })
        val direct = amll.find(track) { true }.single()
        assertEquals(LyricConfidence.Direct, direct.match.confidence)
        assertEquals("Editor", direct.contributor)
        assertEquals("译文", direct.document.lines.first().translation)
        assertEquals(2, direct.document.lines.first().syllables.size)
        assertTrue(direct.quality.high)
        val other = track.copy(id = "other:unknown")
        val cross = amll.find(other) { true }.single()
        assertEquals(LyricConfidence.Recording, cross.match.confidence)
        val native = direct.copy(source = LyricSource.QQ, contributor = null)
        for (candidate in listOf(direct, cross)) {
            assertEquals(LyricSource.Amll, LyricCandidates.select(listOf(native, candidate), track.duration).source)
        }
        val repository = LyricRepository(ProviderLyricGateway(amll), LyricCache(directory.newFolder()),
            { item, _ -> LocalLyricInputs(item, emptyMap()) })
        val choice = repository.manualSearch(other, LyricSource.Amll, "Sample Singer").single()
        val request = LyricRequest(other, LyricChoice(choice.source, choice.recording))
        val manual = repository.resolve(request, true) {}.selection
        assertEquals(LyricConfidence.Manual, manual?.match?.confidence)
        assertEquals("Editor", repository.resolve(request, false) {}.selection?.contributor)
        assertTrue(requests.all { it == "metadata/raw-lyrics-index.jsonl" || it == "ncm-lyrics/42.ttml" })
    }

    @Test fun sparseDirectSubmissionDoesNotHideIndependentBetterTimingOrRefetchAliases() = runBlocking {
        val alternate = index.replace("one.ttml", "other.ttml").replace("42", "99")
            .replace("00mid", "other").replace("song", "alt")
        val requests = mutableListOf<String>()
        val amll = AmllLyrics(AmllStorage(directory.root) { _, path ->
            requests.add(path)
            when (path) {
                "metadata/raw-lyrics-index.jsonl" -> "$index\n$alternate".toByteArray()
                "qq-lyrics/00mid.ttml" -> xml.replace(Regex("""<span begin="[^"]+" end="[^"]+">"""), "<span>").toByteArray()
                "ncm-lyrics/99.ttml" -> xml.toByteArray()
                else -> error("duplicate or unexpected request")
            }
        })
        val found = amll.find(track.copy(id = "qq:00mid")) { it.canFinishEarly }
        assertEquals(listOf(0.0, 1.0), found.map { it.quality.wordCoverage })
        assertEquals("amll:ncm-lyrics/99.ttml", LyricCandidates.select(found, track.duration).recording?.id)
        assertEquals(3, requests.size)
    }

    @Test fun rejectsConflictingFilesAndNeverSendsLocalMetadata() = runBlocking {
        val requests = mutableListOf<String>()
        val amll = AmllLyrics(AmllStorage(directory.root) { _, path ->
            requests.add(path)
            if (path.endsWith("jsonl")) index.toByteArray() else xml.replace("Singer", "Other artist").toByteArray()
        })
        assertTrue(amll.find(track) { true }.isEmpty())
        assertTrue(amll.find(track.copy(id = "local:abc", localUri = "content://private")) { true }.isEmpty())
        requests.clear()
        val local = track.copy(id = "local:abc", localUri = "content://private")
        val repository = LyricRepository(ProviderLyricGateway(amll), LyricCache(directory.newFolder()),
            { item, _ -> LocalLyricInputs(item, emptyMap()) })
        assertNull(repository.resolve(LyricRequest(local), false) {}.selection)
        assertTrue(requests.isEmpty())
    }
}
