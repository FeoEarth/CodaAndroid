// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject

internal data class ScriptCollectionTracks(
    val tracks: List<Track>, val total: Int?, val complete: Boolean, val addedTimes: List<Long> = emptyList(),
)

/**
 * Format 1 returns the entire songs array in one call. Some extensions return
 * a page instead. Only explicit pagination may trigger another detail request.
 * The raw page length advances the offset even when a track is unavailable.
 */
internal fun readCollectionTracks(
    entry: CatalogEntry, first: Any?, load: (limit: Int, offset: Int) -> Any?,
): ScriptCollectionTracks {
    val key = if (entry.kind == CatalogKind.Albums) "album" else "playlist"
    val tracks = mutableListOf<Track>()
    var addedTimes = mutableListOf<Long>().takeIf { entry.kind == CatalogKind.Playlists && !entry.isChart }
    var response = first
    var offset = 0
    var total: Int? = null
    val seenPages = mutableSetOf<List<String>>()
    var complete = true
    var pages = 0
    while (true) {
        val root = response as? JSONObject
        val card = root?.optJSONObject(key)
        if (card?.string("id")?.let { it != entry.playlistHandle } == true)
            throw PluginFailure("invalid-response", "详情与请求的作品不匹配")
        val songs = root?.opt("songs") ?: root?.opt("tracks") ?: response
        val page = songs as? JSONObject
        if (root !== page) root?.checkOutcome()
        val rows = songs.libraryRows()
        val count = rows.length()
        val more = page?.commentFlag("hasMore") ?: root?.commentFlag("hasMore")
        val next = page?.collectionNumber("nextOffset") ?: root?.collectionNumber("nextOffset")
        val pageTotal = page?.collectionNumber("total", "totalCount") ?: root?.collectionNumber("total", "totalCount")
        val actualOffset = page?.collectionNumber("offset") ?: root?.collectionNumber("offset")
        val batch = rows.scriptTracks(entry.provider)
        if (actualOffset != null && actualOffset != offset || !seenPages.add(batch.map(Track::id))) {
            complete = false
            break
        }
        // A later response may repeat a stale card. Only the page's own
        // reported total may supersede the first response during traversal.
        if (offset == 0) total = card?.scriptTrackCount() ?: root?.scriptTrackCount() ?: entry.knownTrackCount
        if (pageTotal != null) total = pageTotal
        // Some plugins include an explicit per-occurrence addition timestamp.
        // Never infer it from the track ID, release date or page order.
        if (batch.size != count) addedTimes = null
        if (addedTimes != null) for (index in 0 until count) {
            val song = rows.getJSONObject(index)
            val time = playedAtMillis(song.optDouble("addedAt", song.optDouble("addTime")))
            if (time == null) {
                addedTimes = null
                break
            }
            addedTimes?.add(time)
        }
        tracks.addAll(batch)
        if (batch.size != count) complete = false
        val end = offset + count
        val paged = page != null || pageTotal != null
        val continues = more ?: (next != null || paged && (total ?: 0) > end)
        if (!continues) {
            if ((total ?: 0) > end || page != null && more == null && total == null && !page.has("nextOffset"))
                complete = false
            break
        }
        // A count echoed from the card can be just the first batch size.
        if ((total ?: 0) <= end) total = null
        pages++
        if (count == 0 || next != null && next != end || pages >= 500) {
            complete = false
            break
        }
        offset = end
        response = load(count, offset)
    }
    val known = total?.takeIf { it >= tracks.size } ?: tracks.size.takeIf { complete }
    return ScriptCollectionTracks(tracks, known, complete, addedTimes.orEmpty())
}
