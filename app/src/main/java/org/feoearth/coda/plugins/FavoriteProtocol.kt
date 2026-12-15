// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

internal data class FavoriteResult(val success: Boolean, val message: String, val entry: CatalogEntry? = null)

private fun badLibraryResponse(): Nothing = throw PluginFailure("invalid-response", "插件未确认曲库操作")

internal fun JSONObject.checkOutcome(): Boolean {
    if (!isNull("error") && opt("error") != false || opt("result") == false || opt("data") == false)
        badLibraryResponse()
    var confirmed = false
    for (name in listOf("success", "ok")) if (has(name)) {
        if (opt(name) != true) badLibraryResponse()
        confirmed = true
    }
    for (name in listOf("status", "code")) if (has(name)) {
        val value = string(name)?.lowercase() ?: badLibraryResponse()
        if (value !in setOf("ok", "success", "0") && value.toIntOrNull() !in 200..299) badLibraryResponse()
        confirmed = true
    }
    return confirmed || opt("result") == true
}

// Format 1 declares Promise<void> for likes and track changes. A returned failure
// value is not equivalent to a fulfilled void promise, even if JavaScript did not throw.
internal fun checkLibraryMutation(value: Any?) {
    if (value == null || value === JSONObject.NULL || value == true) return
    if (value is JSONObject && value.checkOutcome()) return
    badLibraryResponse()
}

internal fun createdPlaylist(value: Any?, provider: MusicProvider, account: String): CatalogEntry? {
    if (value !is JSONObject) {
        checkLibraryMutation(value)
        return null
    }
    val item = value
    item.checkOutcome()
    if (item.isNull("id")) return null
    val id = item.opt("id")
    if (id !is String && id !is Long && id !is Int) badLibraryResponse()
    val handle = item.string("id") ?: badLibraryResponse()
    if (handle in setOf("0", "null", "undefined", "@liked") || handle.any(Char::isISOControl) ||
        item.has("isOwned") && item.opt("isOwned") != true ||
        item.has("ownerId") && item.string("ownerId") != account ||
        item.optBoolean("isSubscribed") || item.optBoolean("isLiked") || item.optBoolean("isDaily") ||
        item.string("type")?.let { it != "playlist" } == true) badLibraryResponse()
    // Preserve provider data (including opaque directory handles) verbatim for the add call.
    val created = item.scriptEntry(provider, CatalogKind.Playlists)
    if (created.ownerId != null && created.ownerId != account) badLibraryResponse()
    return created.forLibraryAccount(account)
}

internal fun Any?.libraryRows(): JSONArray {
    if (this is JSONObject) checkOutcome()
    return checkedScriptRows()
}

internal data class MembershipSnapshot(
    val ids: Set<String>, val complete: Boolean, val removed: Set<String> = emptySet(),
    val candidates: List<Track> = emptyList(),
) {
    fun contains(id: String): Boolean? = if (id in ids) true else false.takeIf { complete || id in removed }

    fun change(id: String, add: Boolean) = if (add) copy(ids = ids + id, removed = removed - id)
        else copy(ids = ids - id, removed = if (complete) emptySet() else removed + id)
}

internal fun membershipSnapshot(provider: MusicProvider, raw: Any?, entry: CatalogEntry?): MembershipSnapshot {
    val envelope = raw as? JSONObject
    envelope?.checkOutcome()
    val playlist = envelope?.optJSONObject("playlist")
    if (entry != null && playlist?.has("id") == true && playlist.string("id") != entry.playlistHandle)
        badLibraryResponse()
    val songs = envelope?.opt("songs") ?: raw
    val page = songs as? JSONObject
    val rows = songs.libraryRows()
    fun handle(i: Int): String {
        val item = rows.optJSONObject(i) ?: badLibraryResponse()
        val id = item.opt("id")
        if (id !is String && id !is Number) badLibraryResponse()
        return sourceTrackId(provider.sourceId, item.string("id") ?: badLibraryResponse(), item.string("kind") == "cloud")
    }
    val total = listOfNotNull(playlist?.commentCount("trackCount", "songCount"),
        envelope?.commentCount("total"), page?.commentCount("total")).maxOrNull() ?: entry?.knownTrackCount ?: 0
    val complete = envelope?.optBoolean("hasMore") != true && page?.optBoolean("hasMore") != true &&
        rows.length() >= total
    if (entry == null || entry.likedList) {
        val liked = LikedLibrary.sample(rows.length(), ::handle) { rows.getJSONObject(it).scriptTrack(provider) }
        return MembershipSnapshot(liked.ids, complete, candidates = liked.candidates)
    }
    return MembershipSnapshot((0 until rows.length()).mapTo(hashSetOf(), ::handle), complete)
}

internal val CatalogEntry.playlistHandle get() = remoteId ?: remoteKey ?: id.toString()
internal val Track.favoriteHandle get() = sourceTrackId(requireNotNull(playbackProvider).sourceId, remoteKey, privateCloud)
internal val CatalogEntry.editablePlaylist get() =
    kind == CatalogKind.Playlists && owned && !likedList && !isChart && !isRadio && playlistHandle != "@liked"

/** A shared playlist can describe its creator's likes. Only the active
 * account's own list can stand in for a missing getLikedSongs method. */
internal fun CatalogEntry.forLibraryAccount(account: String?, detailOwned: Boolean? = null): CatalogEntry {
    if (!owned && !likedList && ownerId == null) return this
    val data = opaqueData?.let(::JSONObject)
    val valid = account != null && !isChart && !isRadio && data?.commentFlag("isDaily") != true &&
        data?.commentFlag("isSubscribed") != true && (ownerId == null || ownerId == account)
    val mine = valid && (detailOwned ?: (owned || ownerId != null && data?.commentFlag("isOwned") != false))
    return if (mine == owned && (valid || !likedList)) this else copy(owned = mine, likedList = valid && likedList)
}

internal fun ScriptPlatformAdapter.changeTracks(entry: CatalogEntry, track: Track, add: Boolean) {
    require(entry.provider == provider && entry.editablePlaylist && track.playbackProvider == provider)
    checkLibraryMutation(call("mutations@1", "updatePlaylistTracks", entry.scriptItem(),
        JSONArray().put(track.scriptSong()), add))
}
