// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda format 1. See PluginSDK/coda.d.ts and Core/Plugins/PluginModels.swift.
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject

internal fun Any?.scriptItems(): List<JSONObject> = when (this) {
    is JSONArray -> objects()
    is JSONObject -> optJSONArray("items").objects()
    else -> emptyList()
}

// Required SDK reads distinguish a legitimate [] from a failed or malformed
// response. Optional metadata and capabilities still use the lenient decoders.
internal fun Any?.checkedScriptRows(): JSONArray {
    val rows = this as? JSONArray ?: (this as? JSONObject)?.optJSONArray("items")
        ?: throw PluginFailure("invalid-response", "插件未返回列表")
    if (rows.length() != 0 && (0 until rows.length()).none { rows.optJSONObject(it)?.string("id") != null })
        throw PluginFailure("invalid-response", "插件返回的列表缺少标识")
    return rows
}

internal fun Any?.scriptStrings(): List<String> = if (this is JSONArray)
    (0 until length()).mapNotNull { (opt(it) as? String).safeDisplayText() } else emptyList()

internal fun JSONObject.credits(): List<TrackArtist> {
    fun credit(value: Any?) = when (value) {
        is String -> value.safeDisplayText()?.let { TrackArtist(it) }
        is JSONObject -> value.text("name")?.let { TrackArtist(it, value.string("id")?.toLongOrNull() ?: 0L, value.string("id")) }
        else -> null
    }
    return when (val raw = opt("artists") ?: opt("artist")) {
        is JSONArray -> (0 until raw.length()).mapNotNull { credit(raw.opt(it)) }
        else -> listOfNotNull(credit(raw))
    }
}

// Never treat a plugin-provided path or content URI as an Android artwork resource.
internal fun scriptArtwork(raw: String?) = commentAvatar(raw)?.let {
    runCatching { pluginMediaUrl(it).toString() }.getOrNull()
}

internal fun JSONObject.scriptCover(key: String = "coverUrl") = scriptArtwork(string(key))

internal fun JSONObject.scriptTrack(provider: MusicProvider): Track {
    val handle = requireNotNull(string("id"))
    val artists = credits()
    val album = optJSONObject("album")
    val data = optJSONObject("data")
    val cloud = string("kind") == "cloud"
    val hashes = data?.optJSONObject("kugouQualityHashes")
    return Track(
        id = sourceTrackId(provider.sourceId, handle, cloud),
        title = text("title", "name").orEmpty(),
        artist = artists.joinToString(" / ") { it.name },
        artists = artists,
        album = album?.text("name", "title") ?: text("album").orEmpty(),
        albumId = album?.string("id")?.toLongOrNull(),
        albumMid = album?.string("id") ?: data?.string("qqAlbumMID"),
        artwork = scriptCover(),
        duration = optLong("durationMs").coerceAtLeast(0),
        fee = optInt("fee", if (optBoolean("vip")) 1 else 0),
        mediaMid = data?.string("qqMediaMid", "kugouAlbumAudioId"),
        providerToken = data?.string("kugouAlbumId"),
        providerSongID = data?.string("qqSongId", "kugouMixSongID"),
        qualityHashes = hashes?.keys()?.asSequence()?.mapNotNull { k -> hashes.string(k)?.let { k to it } }?.toMap().orEmpty(),
        aliases = opt("aliases").scriptStrings(),
        isrc = string("isrc"),
        privateCloud = cloud,
        cloudAccount = if (cloud) PlaybackStreams.accountScope(provider) else null,
        opaqueData = (data ?: JSONObject()).toString(),
        sourceId = provider.sourceId, remoteId = handle,
        shareUrl = if (cloud) null else SongLinks.declared(this),
    )
}

internal fun Any?.scriptTracks(provider: MusicProvider) = scriptItems().mapNotNull {
    if (it.string("id") == null) null else it.scriptTrack(provider)
}

private fun Track.legacyData(handle: String): JSONObject = JSONObject().apply {
    when (playbackProvider) {
        MusicProvider.QQ -> put("qqMid", handle).put("qqMediaMid", mediaMid)
            .put("qqSongId", providerSongID?.toLongOrNull()).put("qqAlbumMID", albumMid)
        MusicProvider.Kugou -> put("kugouHash", handle).put("kugouAlbumAudioId", mediaMid)
            .put("kugouMixSongID", providerSongID).put("kugouAlbumId", providerToken)
            .put("kugouQualityHashes", JSONObject(qualityHashes))
        else -> Unit
    }
}

internal fun Track.scriptSong(): JSONObject {
    val handle = remoteKey
    val credits = artists.ifEmpty { artist.split(" / ").filter(String::isNotBlank).map { TrackArtist(it) } }
    val albumKey = albumMid ?: albumId?.toString()
    return JSONObject().put("id", handle).put("title", title)
        .put("artists", JSONArray(credits.map { JSONObject().put("name", it.name).put("id", it.mid ?: it.id.takeIf { n -> n > 0 }?.toString()) }))
        .put("album", if (albumKey == null) album else JSONObject().put("id", albumKey).put("name", album))
        .put("durationMs", duration).put("fee", fee).put("coverUrl", scriptArtwork(artwork))
        .put("data", opaqueData?.let(::JSONObject) ?: legacyData(handle))
        .apply { if (privateCloud) put("kind", "cloud") }
}

internal fun Track.foreignSong(): JSONObject = JSONObject()
    .put("source", playbackProvider?.sourceId ?: "local")
    .put("title", title).put("album", album).put("durationMs", duration)
    .put("artists", JSONArray(artists.map { it.name }.ifEmpty { artist.split(" / ") }))
    .apply {
        if (playbackProvider != null && !privateCloud) {
            val song = scriptSong()
            put("id", song.getString("id")).put("songId", providerSongID?.toLongOrNull() ?: id.toLongOrNull())
            put("data", song.getJSONObject("data"))
        }
    }

internal fun JSONObject.scriptEntry(provider: MusicProvider, kind: CatalogKind): CatalogEntry {
    val handle = requireNotNull(string("id"))
    val data = optJSONObject("data")
    val type = string("type")
    val radio = data?.optJSONObject("radio")
    val creator = if (kind == CatalogKind.Playlists) scriptCreator(provider) else null
    val subtitle = if (creator != null) creator.name ?: text("subtitle", "copywriter").withoutPlatformName(provider)
        else text("subtitle", "copywriter", "creatorName")
    return CatalogEntry(
        id = handle.toLongOrNull()?.takeIf { it.toString() == handle } ?: Hashing.sha256Hex(handle).take(15).toLong(16),
        title = text("title", "name").orEmpty(),
        subtitle = subtitle ?: credits().joinToString(" / ") { it.name },
        creatorName = creator?.name, creatorAvatarUrl = creator?.avatar, ownerId = creator?.id,
        artwork = scriptCover(), kind = kind, provider = provider,
        providerSource = data?.optInt("source", data.optInt("type", data.optInt("qqDirectoryID"))) ?: 0,
        remoteKey = handle, owned = commentFlag("isOwned") == true && commentFlag("isSubscribed") != true,
        likedList = commentFlag("isLiked") == true,
        isChart = type == "chart", isRadio = type == "radio",
        playCount = optLong("playCount"), trackCount = scriptTrackCount() ?: -1,
        releaseTime = optLong("releaseDate"), releaseType = text("releaseType"),
        qishuiRadio = radio?.let { QishuiRadio(handle, it.optInt("flowType", 2), it.string("triggerInfo").orEmpty()) },
        remoteId = handle, opaqueData = toString(),
    )
}

internal fun Any?.scriptEntries(provider: MusicProvider, kind: CatalogKind = CatalogKind.Playlists) =
    scriptItems().mapNotNull { if (it.string("id") == null) null else it.scriptEntry(provider, kind) }.distinctBy { it.remoteKey }

internal fun CatalogEntry.scriptItem(): JSONObject {
    val handle = remoteId ?: remoteKey ?: id.toString()
    val raw = opaqueData?.let(::JSONObject) ?: JSONObject()
    raw.put("id", handle).put("coverUrl", scriptArtwork(artwork))
    if (kind == CatalogKind.Artists) return raw.put("name", title)
    raw.put("title", title).put("trackCount", knownTrackCount)
    if (kind == CatalogKind.Albums) return raw.apply { if (!has("artists")) put("artists", subtitle) }
    val data = raw.optJSONObject("data") ?: JSONObject().apply {
        when (provider) {
            MusicProvider.QQ -> put("qqDirectoryID", providerSource).put("isQQRadio", isRadio)
            MusicProvider.Kugou -> put("kugouGlobalCollectionID", remoteKey)
            MusicProvider.Bodian -> put("source", providerSource)
            MusicProvider.Qishui -> put("type", providerSource)
            else -> Unit
        }
    }
    ownerId?.let { raw.put("ownerId", it) }
    creatorName?.let { raw.put("creatorName", it) }
    creatorAvatarUrl?.let { raw.put("creatorAvatarUrl", it) }
    return raw.put("data", data).put("isLiked", likedList)
        .put("type", if (isChart) "chart" else if (isRadio) "radio" else "playlist").apply {
            if (owned && string("ownerId")?.let { it != PluginHub.accountId(provider) } == true) {
                remove("isOwned")
                remove("isSubscribed")
            } else if (owned) put("isOwned", true)
            else if (commentFlag("isOwned") == true) remove("isOwned")
        }
}
