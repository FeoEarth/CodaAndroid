// SPDX-License-Identifier: AGPL-3.0-or-later
// Same-provider metadata reconciliation for older Kugou collection results.
package org.feoearth.coda

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal object TrackMatch {
    private val artistSplitRegex = Regex("\\s+/\\s+|[、；;]")
    private val normCache = FastLruCache<String, String>(1024)
    private val artistSetCache = FastLruCache<String, Set<String>>(1024)

    fun find(track: Track, candidates: List<Track>): Track? {
        if (track.duration <= 0 || candidates.isEmpty()) return null
        val title = normalized(track.title)
        if (title.isEmpty()) return null
        val artists = artistNames(track.artist)
        if (artists.isEmpty()) return null
        val window = maxOf(2_000L, track.duration / 30).coerceAtMost(8_000L)
        return candidates.firstOrNull { item ->
            item.duration > 0 && abs(item.duration - track.duration) <= window &&
                normalized(item.title) == title &&
                artistNames(item.artist) == artists
        }
    }

    /**
     * Cross-platform match over an already fetched result list: the strict same-title,
     * same-credit comparison first, then the recording identity used for official downloads.
     * The second pass only looks at results the search already returned, so a better match rate
     * never costs an extra request, and it keeps the same bar as a safe download match.
     */
    fun findCrossPlatform(track: Track, candidates: List<Track>): Track? =
        find(track, candidates) ?: candidates.firstOrNull { PlaybackIdentity.matches(track, it) }

    private fun artistNames(value: String): Set<String> {
        if (value.isEmpty()) return emptySet()
        if (value.length <= 160) {
            return artistSetCache.getOrPut(value) { computeArtistNames(value) }
        }
        return computeArtistNames(value)
    }

    private fun computeArtistNames(value: String): Set<String> =
        artistSplitRegex.split(value).map(::normalized).filter(String::isNotEmpty).toSet()

    private fun normalized(value: String): String {
        if (value.isEmpty()) return ""
        if (value.length <= 160) {
            return normCache.getOrPut(value) { computeNormalized(value) }
        }
        return computeNormalized(value)
    }

    private fun computeNormalized(value: String): String {
        val len = value.length
        var asciiOrCjk = true
        for (i in 0 until len) {
            val code = value[i].code
            if (!(code < 0x80 || code in 0x3400..0x4DBF || code in 0x4E00..0x9FFF)) {
                asciiOrCjk = false
                break
            }
        }
        if (asciiOrCjk) {
            val out = CharArray(len)
            var outLen = 0
            for (i in 0 until len) {
                val c = value[i]
                when {
                    c in 'a'..'z' || c in '0'..'9' -> out[outLen++] = c
                    c in 'A'..'Z' -> out[outLen++] = (c.code + 32).toChar()
                    c.code >= 0x3400 -> out[outLen++] = c
                }
            }
            return if (outLen == 0) "" else String(out, 0, outLen)
        }
        val nfkc = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return buildString(nfkc.length) {
            for (i in 0 until nfkc.length) {
                val ch = nfkc[i]
                if (ch.isLetterOrDigit()) append(ch)
            }
        }
    }
}
