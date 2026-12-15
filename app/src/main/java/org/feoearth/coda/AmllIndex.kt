// SPDX-License-Identifier: AGPL-3.0-or-later
// AMLL TTML DB (CC0-1.0), format and mirror policy adapted from Coda's AMLLLyricsAPI.swift.
package org.feoearth.coda

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

private val fileName = Regex("[a-zA-Z0-9_-]{1,128}\\.ttml")
private val publicId = Regex("[a-zA-Z0-9_-]{1,80}")
private val folders = linkedMapOf("ncmMusicId" to "ncm-lyrics", "qqMusicId" to "qq-lyrics",
    "appleMusicId" to "am-lyrics", "spotifyId" to "spotify-lyrics")

internal fun validAmllPath(path: String) = path.substringBefore('/') in folders.values + "raw-lyrics" &&
    fileName.matches(path.substringAfter('/', ""))

internal fun Track.amllPaths(): List<String> {
    if (localUri != null || privateCloud || id.startsWith("unresolved:") || id.startsWith("cloud/")) return emptyList()
    val (folder, ids) = when (playbackProvider?.sourceId) {
        "netease" -> "ncm-lyrics" to listOfNotNull(remoteKey.takeIf { (it.toLongOrNull() ?: 0) > 0 })
        "qq" -> {
            val mid = opaqueData?.takeIf { it.length <= 8192 }?.let {
                try { JSONObject(it).opt("qqMid") as? String } catch (_: JSONException) { null }
            }
            "qq-lyrics" to listOfNotNull(mid, remoteKey, providerSongID)
        }
        "spotify" -> "spotify-lyrics" to listOf(remoteKey.removePrefix("spotify:track:"))
        "applemusic", "apple-music", "apple_music" -> "am-lyrics" to listOf(remoteKey)
        else -> return emptyList()
    }
    return ids.distinct().filter(publicId::matches).map { "$folder/$it.ttml" }
}

internal class AmllEntry private constructor(
    val path: String, val paths: List<String>, val raw: String, val names: List<String>,
    val artists: List<String>, val album: String, val isrc: String?,
) {
    val titles = names.flatMap { LyricTitle(it).names() }.toSet()
    val search = LyricTextIdentity.key((names + artists + album).joinToString(" "))
    fun track(file: String = path) = Track("amll:$file", names.first(), artists.joinToString(" / "), album,
        aliases = names.drop(1), isrc = isrc)

    companion object {
        fun parse(line: String): AmllEntry? {
            if (line.length !in 1..32_768) return null
            val json = try { JSONObject(line) } catch (_: JSONException) { return null }
            val raw = (json.opt("rawLyricFile") as? String)?.takeIf(fileName::matches) ?: return null
            val pairs = json.optJSONArray("metadata") ?: return null
            val fields = mutableMapOf<String, List<String>>()
            for (i in 0 until minOf(pairs.length(), 64)) {
                val pair = pairs.optJSONArray(i) ?: continue
                val key = pair.opt(0) as? String ?: continue
                if (key !in folders && key !in setOf("musicName", "artists", "album", "isrc")) continue
                val list = pair.optJSONArray(1) ?: continue
                fields[key] = (0 until minOf(24, list.length())).mapNotNull { j ->
                    (list.opt(j) as? String)?.trim()?.takeIf { it.length in 1..256 && it.none(Char::isISOControl) }
                }
            }
            val paths = folders.flatMap { (field, folder) ->
                fields[field].orEmpty().filter(publicId::matches).map { "$folder/$it.ttml" }
            }
            val names = fields["musicName"]?.takeIf { it.isNotEmpty() } ?: return null
            return AmllEntry(paths.firstOrNull() ?: "raw-lyrics/$raw", paths, raw, names,
                fields["artists"].orEmpty(), fields["album"]?.firstOrNull().orEmpty(),
                fields["isrc"]?.singleOrNull()?.let(LyricMatching::validIsrc))
        }
    }
}

/** Immutable lookups are shared by the player, downloads and manual searches. Only the
 * prefiltered title bucket goes through the recording matcher on a song change. */
internal class AmllIndex private constructor(val entries: List<AmllEntry>) {
    private val byPath = entries.flatMap { entry -> entry.paths.map { it to entry } }.toMap()
    private val byTitle = entries.flatMap { entry -> entry.titles.map { it to entry } }
        .groupBy({ it.first }, { it.second })

    fun direct(track: Track) = track.amllPaths().firstNotNullOfOrNull { path -> byPath[path]?.track(path) }

    fun alternatives(track: Track): List<Track> {
        // The direct submission can be published under several service IDs.
        val own = track.amllPaths().firstNotNullOfOrNull { byPath[it]?.raw }
        return LyricTitle.of(track.title).names(track.aliases)
            .flatMap { byTitle[it].orEmpty() }.distinctBy { it.raw }.mapNotNull { entry ->
                if (entry.raw == own) return@mapNotNull null
                val hit = entry.track()
                LyricMatching.automatic(track, hit, instrumental = false)?.let { hit to it.score }
            }.sortedByDescending { it.second }.take(2).map { it.first }
    }

    fun search(query: String): List<LyricHit> {
        val words = query.take(220).split(Regex("\\s+")).map(LyricTextIdentity::key).filter(String::isNotEmpty)
        if (words.isEmpty()) return emptyList()
        return entries.asSequence().filter { entry -> words.all { it in entry.search } }
            .sortedByDescending { words.first() in it.titles }.take(30)
            .map { LyricHit(LyricSource.Amll, it.track()) }.toList()
    }

    companion object {
        fun parse(bytes: ByteArray): AmllIndex {
            val current = linkedMapOf<String, AmllEntry>()
            bytes.inputStream().bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    val entry = AmllEntry.parse(line) ?: continue
                    if (current.size >= 30_000) throw IOException("AMLL 索引过大")
                    current[entry.path] = entry
                }
            }
            if (current.isEmpty()) throw IOException("AMLL 索引无效")
            return AmllIndex(current.values.toList())
        }
    }
}
