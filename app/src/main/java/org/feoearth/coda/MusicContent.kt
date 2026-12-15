// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val artwork: String? = null,
    val duration: Long = 0,
    val localUri: String? = null,
    val mediaMid: String? = null,
    val providerToken: String? = null,
    val providerSongID: String? = null,
    val albumId: Long? = null,
    val fee: Int = 0,
    val qualityHashes: Map<String, String> = emptyMap(),
    val artists: List<TrackArtist> = emptyList(),
    val albumMid: String? = null,
    val aliases: List<String> = emptyList(),
    val isrc: String? = null,
    val localFilename: String? = null,
    val privateCloud: Boolean = false,
    val cloudAccount: String? = null,
    val localInfo: LocalPlaybackInfo? = null,
    val sourceId: String? = null,
    val remoteId: String? = null,
    val opaqueData: String? = null,
    val shareUrl: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("artist", artist)
        .put("album", album).put("artwork", artwork).put("duration", duration).put("localUri", localUri).put("mediaMid", mediaMid).put("providerToken", providerToken).put("providerSongID", providerSongID)
        .put("albumId", albumId).put("fee", fee).put("albumMid", albumMid).apply {
            put("sourceId", sourceId).put("remoteId", remoteId).put("dataJson", opaqueData).put("shareUrl", shareUrl)
            localInfo?.let { put("localInfo", it.json()) }
            if (privateCloud) put("privateCloud", true).put("cloudAccount", cloudAccount)
            if (aliases.isNotEmpty()) put("aliases", JSONArray(aliases))
            put("isrc", isrc).put("localFilename", localFilename)
            if (qualityHashes.isNotEmpty()) put("qualityHashes", JSONObject(qualityHashes))
            if (artists.isNotEmpty()) put("artistLinks", JSONArray(artists.map {
                JSONObject().put("name", it.name).put("id", it.id).put("mid", it.mid).put("aliases", JSONArray(it.aliases))
            }))
        }

    companion object {
        fun fromJson(json: JSONObject) = Track(
            json.getString("id"), json.displayText("title").orEmpty(), json.displayText("artist").orEmpty(),
            json.displayText("album").orEmpty(), json.stringOrNull("artwork"), json.optLong("duration"),
            json.stringOrNull("localUri"), json.stringOrNull("mediaMid"), json.stringOrNull("providerToken"),
            json.stringOrNull("providerSongID"),
            json.optLong("albumId").takeIf { it > 0 }, json.optInt("fee"),
            json.optJSONObject("qualityHashes")?.let { hashes ->
                hashes.keys().asSequence().mapNotNull { key -> hashes.stringOrNull(key)?.let { key to it } }.toMap()
            }.orEmpty(),
            json.optJSONArray("artistLinks").objects().mapNotNull { item ->
                item.displayText("name")?.let { TrackArtist(it, item.optLong("id"), item.stringOrNull("mid"), item.optJSONArray("aliases").lyricNames()) }
            },
            json.stringOrNull("albumMid"), json.optJSONArray("aliases").lyricNames(),
            json.stringOrNull("isrc"), json.stringOrNull("localFilename"), json.optBoolean("privateCloud"),
            json.stringOrNull("cloudAccount"),
            json.optJSONObject("localInfo")?.let(LocalPlaybackInfo::from),
            json.stringOrNull("sourceId"), json.opt("remoteId") as? String, json.opt("dataJson") as? String, SongLinks.publicUrl(json.opt("shareUrl") as? String),
        )

    }
}

data class TrackArtist(val name: String, val id: Long = 0, val mid: String? = null, val aliases: List<String> = emptyList())

internal fun JSONArray?.lyricNames(): List<String> =
    if (this == null) emptyList() else (0 until minOf(length(), 30)).mapNotNull {
        (opt(it) as? String).safeDisplayText()
    }

internal val Track.libraryProvider: MusicProvider? get() = playbackProvider

private fun JSONObject.stringOrNull(key: String): String? =
    string(key)

internal class TrackUnavailable(message: String = "当前平台未提供这首歌的完整音频") : IOException(message)

internal data class TrackLyrics(
    val original: String,
    val translation: String,
    val timed: String,
    val romanization: String,
    val instrumental: Boolean = false,
    val additionalTiming: List<String> = emptyList(),
    val timedTranslation: String = "",
    val timedRomanization: String = "",
)

enum class CatalogKind(val label: String) {
    Songs("歌曲"),
    Artists("歌手"),
    Albums("专辑"),
    Playlists("歌单"),
}

data class CatalogEntry(
    val id: Long,
    val title: String,
    val subtitle: String,
    val artwork: String?,
    val kind: CatalogKind,
    val provider: MusicProvider = MusicProvider.of("unknown"),
    val providerSource: Int = 0,
    val remoteKey: String? = null,
    val owned: Boolean = false,
    val likedList: Boolean = false,
    val isChart: Boolean = false,
    val playCount: Long = 0,
    val trackCount: Int = -1,
    val releaseTime: Long = 0,
    val releaseType: String? = null,
    val isRadio: Boolean = false,
    val qishuiRadio: QishuiRadio? = null,
    val remoteId: String? = null,
    val opaqueData: String? = null,
    val creatorName: String? = null,
    val creatorAvatarUrl: String? = null,
    val ownerId: String? = null,
) : java.io.Serializable {
    val knownTrackCount: Int? get() = trackCount.takeIf { it >= 0 }

    // Older serialized cards defaulted missing plugin counts to zero.
    private val hasCountSemantics = true
    private fun readResolve(): Any {
        if (hasCountSemantics || opaqueData == null) return this
        val raw = runCatching { JSONObject(opaqueData) }.getOrNull() ?: return this
        val creator = if (kind == CatalogKind.Playlists) raw.scriptCreator(provider) else null
        return copy(trackCount = if (trackCount == 0) raw.scriptTrackCount() ?: -1 else trackCount,
            creatorName = creator?.name, creatorAvatarUrl = creator?.avatar, ownerId = creator?.id)
    }

    fun displayTrack() = Track("collection:$id", title, subtitle, artwork = artwork)

    private companion object {
        const val serialVersionUID = -6952089461989381340L
    }
}

internal data class CatalogResults(
    val tracks: List<Track> = emptyList(), val entries: List<CatalogEntry> = emptyList(), val nextOffset: Int? = null,
) {
    fun append(page: CatalogResults): CatalogResults {
        val songs = (tracks + page.tracks).distinctBy(Track::id)
        val cards = (entries + page.entries).distinctBy { it.remoteKey ?: it.id.toString() }
        val next = page.nextOffset?.takeIf { it != nextOffset && (songs.size > tracks.size || cards.size > entries.size) }
        return CatalogResults(songs, cards, next)
    }
}
internal const val ARTIST_ALBUM_PAGE_SIZE = 20
internal data class CatalogPage(val entries: List<CatalogEntry>, val next: String? = null)
data class ChartRank(val position: Int, val previous: Int? = null, val growth: Double? = null)
internal data class CollectionDetails(
    val tracks: List<Track> = emptyList(),
    val title: String? = null,
    val subtitle: String? = null,
    val artwork: String? = null,
    val avatar: String? = null,
    val trackCount: Int? = null,
    val albumCount: Int? = null,
    val releaseTime: Long = 0,
    val playCount: Long = 0,
    val ranks: Map<String, ChartRank> = emptyMap(),
    val description: String? = null,
    val albumArtist: CatalogEntry? = null,
    val ownerId: String? = null,
    val owned: Boolean? = null,
    val tracksComplete: Boolean = false,
    // Occurrence-aligned playlist metadata, never part of a recording's identity.
    val addedTimes: List<Long> = emptyList(),
)

internal enum class ListeningPeriod { Recent, Week, Overall }

internal data class ListeningEntry(val track: Track, val count: Int? = null, val playedAtMillis: Long? = null)

internal fun playedAtMillis(timestamp: Double): Long? =
    timestamp.takeIf { it.isFinite() && it > 0 && it < 100_000_000_000_000.0 }
        ?.let { (if (it > 10_000_000_000.0) it else it * 1_000).toLong() }

internal data class ListeningStatistics(
    val level: Int?, val songs: Int?, val follows: Int?, val followers: Int?, val playlists: Int?,
)
