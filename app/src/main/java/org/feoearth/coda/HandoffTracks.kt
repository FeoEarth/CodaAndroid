// SPDX-License-Identifier: AGPL-3.0-or-later
// Coda 575e364 Track, ProviderSong and PluginModels wire formats.
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.roundToLong

internal fun JSONObject.integer(key: String): Long? = (opt(key) as? Number)?.toString()?.toLongOrNull()

private fun handoffArtwork(value: String?) =
    value?.takeUnless { '?' in it || '#' in it }?.let(::scriptArtwork)

/** Only catalog handles cross the folder boundary. Never export an arbitrary
 * data dictionary, cloud reference, resolved audio URL or credential. */
internal object HandoffTracks {
    private val reserved = setOf("file", "content", "local", "media", "cloud", "http", "https", "collection")
    private fun handle(raw: String?): String? = raw?.takeIf { id ->
        id.isNotBlank() && id.length <= 512 && id.none { it.isISOControl() || it in "/\\?#&=" } &&
            id.substringBefore(':').lowercase() !in reserved
    }

    private fun blocked(song: JSONObject) = !song.isNull("pc") || !song.isNull("kugouCloud") ||
        song.string("_kind", "kind") in setOf("cloud", "local") || song.optBoolean("privateCloud") ||
        !song.isNull("localUri")

    fun read(raw: JSONObject): Track? {
        val id = raw.integer("id") ?: return null
        if (id == 0L || blocked(raw)) return null
        val legacy = decodeLegacySong(raw)
        if (raw.isNull("platformSong")) return legacy.takeIf { id > 0 && it.title.isNotBlank() }
        val song = raw.optJSONObject("platformSong") ?: return null
        val data = song.optJSONObject("pluginData")
        if (blocked(song) || data?.let(::blocked) == true) return null
        val provider = if (song.isNull("source")) MusicProvider.Netease else MusicProvider.decode(song.text("source")) ?: return null
        if (provider.sourceId in reserved) return null
        val ref = when (provider) {
            MusicProvider.Bodian -> song.optJSONObject("bodian")
            MusicProvider.Qishui -> song.optJSONObject("qishui")
            else -> null
        }
        val remote = handle(data?.string("_id") ?: when (provider) {
            MusicProvider.QQ -> song.string("qqMid")
            MusicProvider.Kugou -> song.string("kugouHash")?.lowercase() ?: song.string("kugouAlbumAudioId")
            else -> ref?.string("trackID", "musicID")
        } ?: song.integer("id")?.takeIf { it > 0 }?.toString()) ?: return null
        if (provider == MusicProvider.Netease && remote.toLongOrNull() != id) return null
        val credits = (data?.optJSONArray("_artists") ?: song.optJSONArray("qqArtistReferences")
            ?: ref?.optJSONArray("artists")).objects().mapNotNull {
            val mid = handle(it.string("id"))
            TrackArtist(it.text("name") ?: return@mapNotNull null, mid?.toLongOrNull() ?: 0, mid)
        }.ifEmpty { legacy.artists.filter { it.name.isNotBlank() }.map { it.copy(id = it.id.coerceAtLeast(0)) } }
        val album = handle(data?.optJSONObject("_album")?.string("id") ?: song.string("qqAlbumMID", "kugouAlbumId")
            ?: ref?.string("albumID") ?: legacy.albumId?.toString())
        val details = catalogData(provider, remote, data, song)
        if (provider == MusicProvider.QQ) song.integer("id")?.takeIf { it > 0 }?.let { details.put("qqSongId", it) }
        val duration = legacy.duration.takeIf { it > 0 }
            ?: song.optDouble("duration").takeIf { it in 0.0..172800.0 }?.let { (it * 1000).roundToLong() } ?: 0L
        return legacy.copy(id = sourceTrackId(provider.sourceId, remote), sourceId = provider.sourceId, remoteId = remote,
            title = legacy.title.ifBlank { song.text("name") ?: return null },
            artist = song.text("artists") ?: credits.joinToString(" / ") { it.name }, artists = credits,
            album = legacy.album.ifBlank { song.text("album").orEmpty() }, albumMid = album, albumId = album?.toLongOrNull(),
            duration = duration, artwork = legacy.artwork ?: handoffArtwork(song.string("coverURL")),
            fee = song.optInt("fee", legacy.fee), mediaMid = details.string("qqMediaMid", "kugouAlbumAudioId"),
            providerSongID = details.string("qqSongId", "kugouMixSongID"), opaqueData = details.toString())
    }

    private fun catalogData(provider: MusicProvider, remote: String, data: JSONObject?, flat: JSONObject?): JSONObject {
        val result = JSONObject()
        fun copy(key: String) { handle(data?.string(key) ?: flat?.string(key))?.let { result.put(key, it) } }
        when (provider) {
            MusicProvider.QQ -> {
                result.put("qqMid", remote)
                copy("qqMediaMid")
                copy("qqAlbumMID")
                data?.string("qqSongId")?.toLongOrNull()?.let { result.put("qqSongId", it) }
            }
            MusicProvider.Kugou -> {
                copy("kugouHash")
                copy("kugouAlbumAudioId")
                copy("kugouMixSongID")
                copy("kugouAlbumId")
                if (!result.has("kugouHash") && !result.has("kugouAlbumAudioId")) result.put("kugouHash", remote)
            }
            else -> Unit
        }
        return result
    }

    fun encode(track: Track): JSONObject {
        val provider = track.playbackProvider ?: unavailable()
        val remote = handle(track.remoteKey) ?: unavailable()
        val data = track.opaqueData?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (track.title.isBlank() || track.privateCloud || track.cloudAccount != null || track.localUri != null ||
            track.localInfo != null || track.id.startsWith("cloud/") || data?.let(::blocked) == true ||
            provider.sourceId in reserved || provider == MusicProvider.Netease && (remote.toLongOrNull() ?: 0L) <= 0)
            unavailable()
        val cover = handoffArtwork(track.artwork)
        val artists = track.artists.ifEmpty { track.artist.split(" / ").filter(String::isNotBlank).map { TrackArtist(it) } }
        val credits = JSONArray()
        val refs = JSONArray()
        for (artist in artists) {
            val key = handle(artist.mid) ?: artist.id.takeIf { it > 0 }?.toString()
            credits.put(JSONObject().put("id", key?.let { codaIdentifier(provider, "artist", it) } ?: 0).put("name", artist.name))
            refs.put(JSONObject().put("id", key).put("name", artist.name))
        }
        val album = handle(track.albumMid) ?: track.albumId?.takeIf { it > 0 }?.toString()
        val raw = JSONObject().put("id", codaIdentifier(provider, "song", remote)).put("name", track.title)
            .put("ar", credits).put("al", JSONObject().put("name", track.album).put("picUrl", cover)
                .put("id", album?.let { codaIdentifier(provider, "album", it) } ?: 0))
            .put("dt", track.duration.coerceAtLeast(0)).put("fee", track.fee).put("alia", JSONArray(track.aliases.take(30)))
        if (provider == MusicProvider.Netease && track.sourceId == null) return raw

        val fields = catalogData(provider, remote, data, null)
        val song = JSONObject().put("source", provider.sourceId).put("id", remote.toLongOrNull() ?: 0)
            .put("name", track.title).put("artists", track.artist).put("album", track.album).put("coverURL", cover)
            .put("duration", track.duration.coerceAtLeast(0) / 1000.0).put("fee", track.fee)
        // Swift decodes its legacy platform IDs using flat reference keys,
        // even when a recent plugin originally returned a pluginData object.
        when (provider) {
            MusicProvider.QQ -> {
                (fields.string("qqSongId") ?: track.providerSongID)?.toLongOrNull()?.let { song.put("id", it) }
                if (!fields.has("qqMediaMid")) fields.put("qqMediaMid", handle(track.mediaMid))
                if (!fields.has("qqAlbumMID")) fields.put("qqAlbumMID", album)
            }
            MusicProvider.Kugou -> {
                if (!fields.has("kugouAlbumAudioId")) fields.put("kugouAlbumAudioId", handle(track.mediaMid))
                if (!fields.has("kugouMixSongID")) fields.put("kugouMixSongID", handle(track.providerSongID))
            }
            MusicProvider.Qishui -> song.put("qishui", JSONObject().put("trackID", remote).put("albumID", album))
            MusicProvider.Bodian -> song.put("bodian", JSONObject().put("musicID", remote).put("albumID", album))
            else -> Unit
        }
        for (key in fields.keys()) song.put(key, fields.get(key))
        fields.put("_id", remote).put("_artists", refs)
        if (album != null) fields.put("_album", JSONObject().put("id", album).put("name", track.album))
        return raw.put("platformSong", song.put("pluginData", fields))
    }

    private fun unavailable(): Nothing = throw IOException("歌曲缺少可跨设备使用的公开标识")
}

// Original shared-folder v1 records used this shape. Decode locally without fetching track details.
private fun decodeLegacySong(song: JSONObject): Track {
    val artists = song.optJSONArray("ar") ?: song.optJSONArray("artists")
    val album = song.optJSONObject("al") ?: song.optJSONObject("album")
    val artwork = handoffArtwork(album?.string("picUrl"))
    return Track(
        song.getLong("id").toString(),
        song.displayText("name").orEmpty(),
        (0 until (artists?.length() ?: 0)).mapNotNull {
            artists?.optJSONObject(it)?.displayText("name")
        }.joinToString(" / "),
        album?.displayText("name").orEmpty(),
        artwork,
        song.optLong("dt", song.optLong("duration")),
        albumId = album?.optLong("id")?.takeIf { it > 0 },
        fee = song.optInt("fee"),
        artists = artists.objects().mapNotNull { item ->
            item.displayText("name")?.let { TrackArtist(it, item.optLong("id"), aliases = item.lyricAliases()) }
        },
        aliases = song.lyricAliases(),
        isrc = song.string("isrc") ?: song.string("ISRC"),
    )
}

private fun JSONObject.lyricAliases() = (listOf("alia", "alias", "transNames", "tns").flatMap {
    optJSONArray(it).lyricNames()
} + listOfNotNull(displayText("transName"), displayText("trans"))).distinct()
