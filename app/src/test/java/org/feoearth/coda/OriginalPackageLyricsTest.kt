// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The published JS chooses its own endpoint and constructs the SDK DTO.
 * Only the HTTP response is synthetic. Never submit requests to a music service. */
class OriginalPackageLyricsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun install(name: String): File {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        assumeTrue(path != null)
        val catalog = File(requireNotNull(path))
        val entry = JSONObject(catalog.readText()).getJSONArray("plugins").objects().single { it.getString("id") == name }
        val archive = File(catalog.parentFile, "plugins/$name.codaplugin")
        assertEquals(entry.getString("sha256"), Hashing.sha256Hex(archive.readBytes()))
        val packages = PluginPackages(folder.root)
        val staged = archive.inputStream().use { (packages.inspect(it, archive.name) as PluginImport.Bundle).staged }
        return packages.promote(staged, null)
    }

    @Test fun twoPublishedScriptsUpgradeTheSameRecordingWithItsWholeWordTrack() {
        fun sample(file: String) = requireNotNull(javaClass.getResource("/lyrics/transfer/$file")).readText()
        val song = Track("123", "四季旅途", "李小星", "录音室", duration = 259_986)
        fun fetch(name: String, item: Track, body: JSONObject): LyricSelection =
            CodaRuntimeTest().Fixture(install(name)).use { script ->
                script.activate()
                script.route = { _, _ -> JSONObject().put("status", 200)
                    .put("body", Base64.getEncoder().encodeToString(body.toString().toByteArray())) }
                val raw = script.invoke("getLyrics", item.scriptSong(), capability = "lyrics@1") as JSONObject
                val doc = raw.pluginLyrics().providerDocument(song.duration, song)
                val match = if (item == song) LyricMatch(104.0, LyricConfidence.Direct, 0)
                    else requireNotNull(LyricMatching.automatic(song, item, instrumental = false))
                LyricSelection(LyricSource.native(item)!!, item, doc, match, LyricQuality.evaluate(doc, song.duration))
            }
        val plain = fetch("netease", song,
            JSONObject().put("code", 200).put("lrc", JSONObject().put("lyric", sample("studio.lrc"))))
        val content = Base64.getEncoder().encodeToString(sample("studio.lrcx").toByteArray())
        val notes = fetch("bodian", song.copy(id = "bodian:123", duration = 260_000),
            JSONObject().put("code", 200).put("data", JSONObject().put("content", content)))
        assertEquals(0.0, plain.quality.wordCoverage, 0.0)
        val winner = LyricCandidates.select(listOf(plain, notes), song.duration)
        assertEquals(notes.source, winner.source)
        assertEquals(539, winner.quality.measuredUnits)
        assertEquals(66, winner.document.lines.size)
    }

    @Test fun publishedLyricsRouteAndLegacyFallbackDecodeThroughTheSameAndroidAdapter() {
        val directory = install("netease")
        val song = Track("1234", "Song", "Singer", duration = 90_000)
        CodaRuntimeTest().Fixture(directory).use { fixture ->
            fixture.activate()
            val paths = mutableListOf<String>()
            fun fetch(json: String, fallback: Boolean = false): TrackLyrics {
                paths.clear()
                fixture.route = { _, args ->
                    val endpoint = java.net.URI(args.getJSONObject(0).getString("url")).path
                    paths.add(endpoint)
                    val body = if (fallback && endpoint.endsWith("/v1")) """{"code":500}""" else json
                    JSONObject().put("status", 200).put("body", Base64.getEncoder().encodeToString(body.toByteArray()))
                }
                return (fixture.invoke("getLyrics", song.scriptSong(), capability = "lyrics@1") as JSONObject).pluginLyrics()
            }
            val words = fetch("""{"code":200,"lrc":{"lyric":"[00:01.00]晴天"},"yrc":{"lyric":"[1000,600](1000,250,0)晴(1250,350,0)天"},"tlyric":{"lyric":"[00:01]sunny"}}""")
            val line = Lyrics.document(words, song.duration, track = song).lines.single()
            assertEquals("sunny", line.translation)
            assertEquals(listOf(1000L, 1250L), line.syllables.map { it.time })
            assertEquals(listOf("/eapi/song/lyric/v1"), paths)
            val alternate = fetch("""{"code":200,"lrc":{"lyric":"[00:03.250]下一行"}}""", fallback = true)
            assertEquals(listOf("/eapi/song/lyric/v1", "/eapi/song/lyric"), paths)
            assertEquals(3250L, Lyrics.document(alternate, song.duration).lines.single().time)
            assertEquals(emptyLyrics, fetch("""{"code":200,"uncollected":true}"""))
            val music = fetch("""{"code":200,"lrc":{"lyric":"[99:00.00]纯音乐，请欣赏"}}""")
            assertTrue(Lyrics.document(music, song.duration, track = song).instrumental)
        }
    }
}
