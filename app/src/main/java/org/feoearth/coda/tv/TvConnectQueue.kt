// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

internal const val TV_QUEUE_PAGE_SIZE = 60

/** The live snapshot stays bounded. Browser pages and searches retain the actual queue indices. */
internal fun PlaybackQueue.tvRows(indices: Iterable<Int>): JSONArray = JSONArray().apply {
    for (index in indices) {
        val slot = slots[index]
        put(JSONObject()
            .put("id", slot.id)
            .put("index", index)
            .put("current", slot.id == currentId)
            .put("title", slot.track.title)
            .put("artist", slot.track.artist)
            .put("artwork", slot.track.artwork ?: "")
            .put("durationMs", slot.measuredDuration ?: slot.track.duration))
    }
}

internal fun PlaybackQueue.tvPage(offset: Int, search: String): JSONObject {
    val query = search.trim().take(128)
    val indices = ArrayList<Int>(TV_QUEUE_PAGE_SIZE)
    var matches = 0
    for ((index, slot) in slots.withIndex()) {
        if (query.isNotEmpty() && !slot.track.title.contains(query, ignoreCase = true) &&
            !slot.track.artist.contains(query, ignoreCase = true)) continue
        if (matches >= offset && indices.size < TV_QUEUE_PAGE_SIZE) indices.add(index)
        matches++
    }
    return JSONObject().put("queue", tvRows(indices)).put("total", matches)
        .put("size", slots.size).put("generation", generation)
}
