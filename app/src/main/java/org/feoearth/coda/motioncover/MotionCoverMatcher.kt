// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 1e8deb62 MotionCoverMatcher.swift.
package org.feoearth.coda

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl

internal sealed interface MotionMatch {
    data class Video(val albumId: String, val playlist: HttpUrl) : MotionMatch
    data object NoVideo : MotionMatch
    data object Unmatched : MotionMatch
}

internal class MotionCoverMatcher(
    private val searchPage: suspend (String) -> String,
    private val albumPage: suspend (String) -> String,
) {
    suspend fun find(track: Track): MotionMatch {
        val lead = LyricMatching.artists(track).firstOrNull() ?: return MotionMatch.Unmatched
        val release = releaseName(track.album)
        if (release.isEmpty() || lead.name.isBlank() || track.duration <= 0 || track.title.isBlank()) {
            return MotionMatch.Unmatched
        }
        val names = (lead.aliases + lead.name).flatMap(LyricMatching::artistForms).filter(String::isNotEmpty).toSet()
        if (names.isEmpty()) return MotionMatch.Unmatched
        fun creditsLead(credit: String) = LyricMatching.artistForms(credit).any(names::contains) ||
            creditSeparator.split(credit).any { LyricTextIdentity.artist(it) in names }

        val opened = mutableSetOf<String>()
        val albumQuery = "${track.album} ${lead.name}"
        val songQuery = "${LyricTitle.of(track.title).searchTitle} ${lead.name}"
        var hits = AppleMusicPage.search(searchPage(albumQuery))
        for (bySong in listOf(false, true)) {
            if (bySong && songQuery != albumQuery) hits = AppleMusicPage.search(searchPage(songQuery))
            var matched = false
            for (hit in hits) {
                if (hit.song != bySong || hit.artists.none(::creditsLead)) continue
                if (bySong) {
                    if (!LyricMatching.titleMatches(track, Track("", hit.title, ""))) continue
                } else if (releaseName(hit.title) != release) continue
                if (!opened.add(hit.albumId)) continue
                currentCoroutineContext().ensureActive()
                val album = AppleMusicPage.album(albumPage(hit.albumId))
                if (album != null && releaseName(album.title) == release && album.tracks.any { accepts(track, it) }) {
                    matched = true
                    album.playlist?.let { return MotionMatch.Video(album.id, it) }
                }
                if (opened.size >= PAGE_LIMIT) break
            }
            if (matched) return MotionMatch.NoVideo
            if (opened.size >= PAGE_LIMIT) break
        }
        return MotionMatch.Unmatched
    }

    private fun accepts(track: Track, candidate: Track): Boolean {
        // Disable the lyrics-only instrumental exception that allows a different lead singer.
        val match = LyricMatching.automatic(track, candidate, instrumental = false) ?: return false
        if ((match.durationDifference ?: return false) > 3_000) return false
        val own = LyricTitle.of(track.title)
        val other = LyricTitle.of(candidate.title)
        if (own.variantDetails != other.variantDetails) return false
        // An arbitrary shared annotation ("Deluxe", "Part 2") cannot stand in for a song title.
        return if (own.base == other.base) own.annotations == other.annotations
        else other.base in own.names(track.aliases) || own.base in other.names()
    }

    companion object {
        private const val PAGE_LIMIT = 4
        private val format = Regex("""\s+[-–—－]\s+(single|ep)$""", RegexOption.IGNORE_CASE)
        private val creditSeparator = Regex("""[/、,，;&＆]""")

        // Keep the entire edition, including arbitrary subtitles and remaster years.
        private fun releaseName(title: String): String {
            val plain = title.trim().replace(format, "")
            val base = LyricTitle.of(plain).base
            return if (base.isEmpty()) "" else "$base/${LyricTextIdentity.key(plain)}"
        }

        fun albumKey(track: Track): String? {
            val lead = LyricMatching.artists(track).firstOrNull() ?: return null
            val name = LyricTextIdentity.artist(lead.name)
            val title = releaseName(track.album)
            if (name.isEmpty() || title.isEmpty()) return null
            return Hashing.sha256Hex(listOf(track.sourceId ?: track.playbackProvider?.sourceId, track.albumMid,
                track.albumId, title, LyricTextIdentity.key(track.album), name, lead.mid, lead.id).joinToString("\u0000"))
        }
    }
}
