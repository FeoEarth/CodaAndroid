// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** Queries never leave the device. Only the vetted folder/filename from a public
 * index (or a public NetEase id when the index is unavailable) enters a request. */
internal class AmllLyrics(private val storage: AmllStorage) {
    suspend fun search(query: String) = index().search(query)

    private suspend fun index() = storage.index() ?: throw IOException("AMLL 索引暂不可用")

    suspend fun manual(recording: Track): LyricSelection? =
        load(recording, recording, LyricConfidence.Manual)

    suspend fun find(track: Track, offer: suspend (LyricSelection) -> Boolean): List<LyricSelection> {
        val index = storage.index()
        val own = if (index != null) index.direct(track) else {
            val path = track.amllPaths().firstOrNull { it.startsWith("ncm-lyrics/") }
                ?: throw IOException("AMLL 索引暂不可用")
            Track("amll:$path", track.title, track.artist, track.album)
        }
        val found = mutableListOf<LyricSelection>()
        var error: IOException? = null
        suspend fun check(recording: Track, confidence: LyricConfidence): Boolean {
            try {
                val selection = load(track, recording, confidence) ?: return false
                found.add(selection)
                return offer(selection)
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                error = failure
                return false
            }
        }
        if (own != null && check(own, LyricConfidence.Direct)) return found
        for (candidate in index?.alternatives(track).orEmpty()) {
            if (candidate.id != own?.id && check(candidate, LyricConfidence.Metadata)) break
        }
        if (found.isEmpty()) error?.let { throw it }
        return found
    }

    private suspend fun load(track: Track, recording: Track, confidence: LyricConfidence): LyricSelection? {
        if (!recording.id.startsWith("amll:")) return null
        val path = recording.id.removePrefix("amll:")
        return storage.file(path) { text ->
            var fields = emptyMap<String, List<String>>()
            var duration = 0L
            val document = Lyrics.document(TrackLyrics("", "", text, ""), track.duration, false, track) { values, ms ->
                fields = values
                duration = ms ?: 0L
            }
            if (document.lines.isEmpty() || document.instrumental) return@file null
            val titles = fields["musicName"].orEmpty()
            val artists = fields["artists"].orEmpty()
            val actual = recording.copy(
                title = titles.firstOrNull() ?: recording.title,
                aliases = if (titles.isEmpty()) recording.aliases else titles.drop(1),
                artist = if (artists.isEmpty()) recording.artist else artists.joinToString(" / "),
                album = fields["album"]?.firstOrNull() ?: recording.album,
                duration = duration,
                isrc = fields["isrc"]?.singleOrNull() ?: recording.isrc,
            )
            val match = when (confidence) {
                LyricConfidence.Manual -> LyricMatch(104.0, confidence)
                LyricConfidence.Direct -> {
                    // Some old submissions omit names. Missing tags can be filled
                    // from the index, but conflicting editions or singers cannot.
                    val evidence = actual.copy(title = actual.title.ifBlank { track.title },
                        artist = actual.artist.ifBlank { track.artist })
                    val checked = LyricMatching.automatic(track, evidence, instrumental = false) ?: return@file null
                    LyricMatch(104.0, confidence, checked.durationDifference)
                }
                else -> {
                    // Never let a plausible index entry hide a different recording
                    // in the file actually served by a mirror.
                    if (titles.isEmpty() || artists.isEmpty()) return@file null
                    LyricMatching.automatic(track, actual, instrumental = false) ?: return@file null
                }
            }
            val quality = LyricQuality.evaluate(document, track.duration)
            if (quality.timeline < 1 && duration > 0 && track.duration > 0 &&
                document.lines.last().time > track.duration + 2_000 && confidence != LyricConfidence.Manual) return@file null
            val author = fields["ttmlAuthorGithubLogin"]?.distinct()?.filter { it.matches(githubLogin) }
                ?.take(3)?.joinToString("、")?.takeIf { it.isNotBlank() }
            LyricSelection(LyricSource.Amll, actual, document, match, quality, contributor = author)
        }
    }

    private companion object { val githubLogin = Regex("[a-zA-Z0-9-]{1,39}") }
}
