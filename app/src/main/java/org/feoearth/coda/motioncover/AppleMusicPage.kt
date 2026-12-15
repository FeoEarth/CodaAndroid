// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 1e8deb62 AppleMusicWebCatalog.swift.
package org.feoearth.coda

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException

internal class MotionPageChanged : IOException()

/** The public storefront embeds either an array of pages or a data wrapper around it. */
internal object AppleMusicPage {
    data class Hit(val albumId: String, val title: String, val artists: List<String>, val song: Boolean)
    data class Album(val id: String, val title: String, val tracks: List<Track>, val playlist: HttpUrl?)

    private val script = Regex("""<script\b[^>]*?\sid\s*=\s*["']serialized-server-data["'][^>]*>""", RegexOption.IGNORE_CASE)

    private fun sections(html: String): List<JSONObject> {
        val start = script.find(html)?.range?.last?.plus(1) ?: throw MotionPageChanged()
        val end = html.indexOf("</script>", start, ignoreCase = true)
        if (end < start) throw MotionPageChanged()
        val root = try {
            JSONTokener(html.substring(start, end)).nextValue()
        } catch (_: JSONException) {
            throw MotionPageChanged()
        }
        val pages = root as? JSONArray ?: (root as? JSONObject)?.optJSONArray("data")
        val sections = pages?.optJSONObject(0)?.optJSONObject("data")?.optJSONArray("sections")
            ?: throw MotionPageChanged()
        return sections.objects().also { if (it.size != sections.length()) throw MotionPageChanged() }
    }

    private fun JSONObject.items() = optJSONArray("items").objects()
    private fun JSONObject.text(key: String) = (opt(key) as? String)?.trim()?.takeIf(String::isNotEmpty)
    private fun JSONObject.links(key: String) = optJSONArray(key).objects().mapNotNull { it.text("title") }
    private fun String.validId() = takeIf { it.toLongOrNull() != null && it.all { char -> char in '0'..'9' } }
    private fun JSONObject.storeId() = optJSONObject("identifiers")?.opt("storeAdamID")?.toString()?.validId()

    fun search(html: String): List<Hit> {
        if (html.isEmpty()) return emptyList()
        val hits = mutableListOf<Hit>()
        val seen = mutableSetOf<String>()
        for (section in sections(html)) for (item in section.items()) {
            val descriptor = item.optJSONObject("contentDescriptor") ?: continue
            val id = descriptor.storeId() ?: continue
            val kind = descriptor.text("kind")
            val albumId = when (kind) {
                "album" -> id
                "song" -> {
                    val path = descriptor.text("url")?.toHttpUrlOrNull()?.pathSegments ?: continue
                    if ("album" !in path) continue
                    path.lastOrNull { it.isNotEmpty() }?.validId() ?: continue
                }
                else -> continue
            }
            val title = item.text("title") ?: item.links("titleLinks").firstOrNull() ?: continue
            val artists = item.links("subtitleLinks")
            // Mixed top results may omit the artist links, followed by a useful typed row.
            if (artists.isNotEmpty() && seen.add("$kind:$id")) hits += Hit(albumId, title, artists, kind == "song")
        }
        return hits
    }

    fun album(html: String): Album? {
        if (html.isEmpty()) return null
        val sections = sections(html)
        val header = sections.firstOrNull { it.optString("id").startsWith("album-detail-header") }
            ?.items()?.firstOrNull() ?: throw MotionPageChanged()
        val id = header.optJSONObject("contentDescriptor")?.storeId() ?: throw MotionPageChanged()
        val album = header.text("title") ?: throw MotionPageChanged()
        val artists = header.links("subtitleLinks")
        val lists = sections.filter { it.optString("id").startsWith("track-list - ") }
        if (lists.isEmpty()) throw MotionPageChanged()
        val tracks = lists.flatMap { it.items() }.mapNotNull { item ->
            val title = item.text("title") ?: return@mapNotNull null
            val credits = item.text("artistName")?.let { listOf(it) } ?: artists
            Track("apple:$id", title, credits.joinToString(" / "), album,
                duration = item.optLong("duration"), artists = credits.map(::TrackArtist))
        }
        if (tracks.isEmpty()) throw MotionPageChanged()
        return Album(id, album, tracks, header.video("tallVideoArtwork", "motionDetailTall")
            ?: header.video("videoArtwork", "motionDetailSquare"))
    }

    private fun JSONObject.video(artwork: String, crop: String) =
        optJSONObject(artwork)?.optJSONObject("dictionary")?.optJSONObject(crop)?.text("video")
            ?.toHttpUrlOrNull()?.takeIf { it.isHttps }
}
