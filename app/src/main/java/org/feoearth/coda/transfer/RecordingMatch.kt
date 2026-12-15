// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda.transfer

import org.feoearth.coda.*
import kotlin.math.abs

/** Only catalog metadata crosses the transfer boundary. Never store provider tokens or media URLs. */
internal fun Track.catalogCopy() = Track(
    id, title, artist, album, duration = duration, providerSongID = providerSongID.takeIf { playbackProvider == MusicProvider.QQ },
    artists = artists.map { TrackArtist(it.name, aliases = it.aliases) }, aliases = aliases, isrc = isrc,
    sourceId = sourceId, remoteId = remoteId,
)

internal fun Track.recordingKey(): String = Hashing.sha256Hex(catalogCopy().toJson().toString())

internal fun Track.validTarget(provider: MusicProvider): Boolean {
    if (privateCloud || localUri != null || playbackProvider != provider || title.isBlank()) return false
    return matchesScriptIdentity(provider)
}

internal fun Track.matchesScriptIdentity(provider: MusicProvider): Boolean =
    sourceId == provider.sourceId && !remoteId.isNullOrBlank() && id == sourceTrackId(provider.sourceId, remoteId)

internal enum class Confidence(val label: String) {
    Isrc("高 · ISRC 一致"), Recording("高 · 录音信息一致"), Possible("中 · 需核对版本"), Low("低 · 信息不符或不足"),
}

internal data class Suggestion(val track: Track, val confidence: Confidence)

internal data class Resolution(
    val suggestions: List<Suggestion> = emptyList(),
    val manual: Track? = null,
    val skip: Boolean = false,
) {
    // Never break an ambiguous tie with search rank.
    val automatic = suggestions.firstOrNull()?.takeIf { first ->
        first.confidence in setOf(Confidence.Isrc, Confidence.Recording) &&
            suggestions.getOrNull(1)?.confidence != first.confidence
    }
    val choice get() = if (skip) null else manual ?: automatic?.track
    val label get() = when {
        skip -> "已手动跳过"
        manual != null -> "手动指定"
        automatic != null -> automatic.confidence.label
        suggestions.isEmpty() -> "未找到匹配"
        suggestions.first().confidence <= Confidence.Recording -> "多个录音候选"
        else -> suggestions.first().confidence.label
    }
}

internal object RecordingMatcher {
    private fun credits(track: Track) = LyricMatching.artists(track)
        .map { LyricTextIdentity.artist(it.name) }.filter(String::isNotEmpty).toSet()

    fun confidence(source: Track, target: Track): Confidence {
        val left = LyricMatching.validIsrc(source.isrc)
        val right = LyricMatching.validIsrc(target.isrc)
        if (left != null && right != null && left != right) return Confidence.Low
        val match = LyricMatching.match(source, target) ?: return Confidence.Low
        if (PlaybackIdentity.matches(source, target)) {
            if (left != null && left == right) return Confidence.Isrc
            if (match.confidence == LyricConfidence.Recording && credits(source) == credits(target) &&
                LyricTextIdentity.key(source.album) == LyricTextIdentity.key(target.album) &&
                LyricTitle.of(source.title).annotations == LyricTitle.of(target.title).annotations) {
                return Confidence.Recording
            }
        }
        return Confidence.Possible
    }

    fun rank(source: Track, hits: List<Track>, provider: MusicProvider): List<Suggestion> =
        hits.asSequence().filter { it.validTarget(provider) }.distinctBy(Track::id)
            .map { Suggestion(it.catalogCopy(), confidence(source, it)) }
            .sortedWith(compareBy<Suggestion> { it.confidence }.thenBy { abs(it.track.duration - source.duration) })
            .take(6).toList()
}

/** Index by platform identity first. Also detect reissues under a second ID in the same catalog. */
internal class RecordingIndex(tracks: List<Track> = emptyList()) {
    private val ids = mutableSetOf<String>()
    private val numeric = mutableSetOf<String>()
    private val byTitle = mutableMapOf<String, MutableList<Track>>()

    init { tracks.forEach(::add) }

    fun add(track: Track) {
        ids += track.id
        if (track.playbackProvider == MusicProvider.QQ) track.providerSongID?.let { numeric += it }
        byTitle.getOrPut(LyricTitle.of(track.title).base) { mutableListOf() } += track
    }

    fun titled(track: Track): List<Track> = byTitle[LyricTitle.of(track.title).base].orEmpty()

    operator fun contains(track: Track): Boolean =
        track.id in ids || track.playbackProvider == MusicProvider.QQ && track.providerSongID in numeric ||
            titled(track).any { PlaybackIdentity.sameRecording(it, track) }
}
