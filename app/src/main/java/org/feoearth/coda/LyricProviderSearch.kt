// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONException
import java.io.IOException

/** One provider's budget includes all keyword variants, including the native
 * catalogue retry. A hit spends a fetch slot only once, even across queries. */
internal class LyricProviderSearch(private val gateway: LyricGateway) {
    private companion object { const val OPTIONAL_SEARCH_MS = 2_000L }

    private data class ArtistKey(val provider: MusicProvider, val revision: String, val remoteId: String)
    private val artistNames = mutableMapOf<ArtistKey, List<String>>()
    private val aliasLock = Mutex()

    suspend fun manual(track: Track, source: LyricSource, recording: Track) =
        if (source == LyricSource.Amll) (gateway as? ProviderLyricGateway)?.amll?.manual(recording)
        else selection(track, LyricHit(source, recording), LyricMatch(104.0, LyricConfidence.Manual), recording.duration)

    suspend fun find(
        track: Track, source: LyricSource, native: Boolean, reference: LyricSearchReference? = null,
        singleProvider: Boolean = false, onClockMismatch: () -> Unit = {},
        incomplete: (LyricFailure) -> Unit = {}, publish: (LyricSelection) -> Unit = {},
    ): List<LyricSelection> {
        val results = mutableListOf<LyricSelection>()
        val tried = mutableSetOf<String>()
        var lastFailure: Exception? = null
        var clock: LyricSelection? = null
        var hasAlignedWords = false
        suspend fun <T> attempt(phase: String, block: suspend () -> T): T? {
            currentCoroutineContext().ensureActive()
            return try {
                block()
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (error is CancellationException && error !is TimeoutCancellationException) throw error
                if (error !is IOException && error !is JSONException && error !is IllegalArgumentException &&
                    error !is TimeoutCancellationException) throw error
                lyricEvent(source, "$phase.${LyricFailure.from(error).name.lowercase()}", level = LogLevel.WARN)
                lastFailure = error
                null
            }
        }

        var offered = 0
        suspend fun offer(candidate: LyricSelection): Boolean {
            candidate.logDecision("candidate.${++offered}")
            val direct = clock ?: reference?.current
            fun alignment(anchor: LyricSelection) = LyricClock.between(
                LyricRepair.clean(anchor.document).lines, LyricRepair.clean(candidate.document).lines,
            ) { lyricEvent(source, "exclude.$it") }
            var aligned: LyricClock? = null
            if (direct != null && direct.quality.lineCount >= 3 && candidate.match.confidence != LyricConfidence.Direct) {
                aligned = alignment(direct)
                if (aligned == null) {
                    // Still usable as an explicit source even when it cannot join this fusion.
                    onClockMismatch()
                    return false
                }
                if (!singleProvider && candidate.quality.high) hasAlignedWords = true
            }
            results += candidate
            publish(candidate)
            // An explicit source can use its best complete rendition. In automatic
            // mode a weaker catalogue match still needs the recording clock.
            val complete = candidate.canFinishEarly || candidate.quality.high &&
                (direct != null || singleProvider) && candidate.match.confidence == LyricConfidence.Metadata
            if (!complete || candidate.match.confidence == LyricConfidence.Direct) return complete
            val confirmed = if (native || reference == null) direct else reference.confirmed()
            if (confirmed == null) return true
            if (confirmed !== direct) aligned = alignment(confirmed) ?: return false
            // Different word/line cuts alone are not a reason to spend another
            // fetch. Continue only if the confirmed clock exposes a missing part.
            val proof = aligned ?: return false
            return !LyricFusion.hasOmission(candidate, confirmed, proof.reversed())
        }

        if (source == LyricSource.Amll) {
            (gateway as? ProviderLyricGateway)?.amll?.find(track, ::offer)
            return results
        }
        if (native) {
            tried += track.id
            val direct = attempt("native") {
                selection(track, LyricHit(source, track), LyricMatch(104.0, LyricConfidence.Direct, 0))
            }
            if (direct != null) {
                if (offer(direct)) return results
                clock = direct.takeIf { it.quality.lineCount >= 3 }
            } else reference?.settle()
        }
        val terms = LyricMatching.keywords(track)
        var aliases = aliasesFor(track, false)
        var aliasLookup = false
        var remaining = 4
        val queries = (terms.take(2) + terms.lastOrNull().orEmpty()).filter(String::isNotBlank).distinct()
        search@ for (keyword in queries) {
            if (remaining == 0 || lastFailure is MusicRateLimit) break
            // A complete donor may still miss a verse on the native clock. Keep
            // checking alternatives, but bound only subsequent catalogue queries.
            // Let the repository retain published rows and mark timeouts stale.
            suspend fun query() = attempt("search") { gateway.search(source, keyword) }
            val batch = if (hasAlignedWords) withTimeout(OPTIONAL_SEARCH_MS) { query() } else query()
            if (batch == null) {
                if (!singleProvider && lastFailure?.let { LyricFailure.from(it) } == LyricFailure.Rejected) break
                continue
            }
            lyricEvent(source, "search.hits", batch.size.toLong())
            val fresh = batch.distinctBy { it.recording.id }.filter { it.recording.id !in tried }
            if (fresh.isEmpty()) continue
            if (!aliasLookup && fresh.any { LyricMatching.titleMatches(track, it.recording) } &&
                fresh.none { LyricMatching.automatic(track, it.recording, aliases, false) != null }) {
                aliasLookup = true
                aliases = attempt("aliases") { aliasesFor(track, true) } ?: aliases
            }
            val vocal = fresh.mapNotNull { hit ->
                LyricMatching.automatic(track, hit.recording, aliases, instrumental = false)?.let { hit to it }
            }
            // A similarly named track by a different artist is useful only as a
            // last resort for instrumental releases, never ahead of the singer.
            val ranked = vocal.ifEmpty {
                if (results.isNotEmpty()) emptyList() else fresh.mapNotNull { hit ->
                    LyricMatching.automatic(track, hit.recording, aliases, instrumental = true)?.let { hit to it }
                }
            }.sortedByDescending { it.second.score }
            lyricEvent(source, "exclude.identity", (fresh.size - ranked.size).toLong())
            for ((hit, match) in ranked) {
                if (remaining == 0 || lastFailure is MusicRateLimit) break@search
                tried += hit.recording.id
                remaining--
                val selected = attempt("fetch") {
                    selection(track, hit, match, instrumentalOnly = vocal.isEmpty())
                } ?: continue
                if (offer(selected)) break@search
            }
        }
        lastFailure?.let {
            if (results.isEmpty()) throw it
            if (results.none { item -> item.canFinishEarly }) incomplete(LyricFailure.from(it))
        }
        return results
    }

    private suspend fun aliasesFor(track: Track, load: Boolean): Map<Long, List<String>> {
        val provider = track.playbackProvider ?: return emptyMap()
        val revision = PluginHub.revision(provider)
        val artists = track.artists.filter { it.id > 0 }.distinctBy { it.id }.take(3)
        fun key(artist: TrackArtist) = ArtistKey(provider, revision, artist.mid ?: artist.id.toString())
        if (load) aliasLock.withLock {
            for (artist in artists) {
                val key = key(artist)
                if (synchronized(artistNames) { key in artistNames }) continue
                val names = gateway.artistAliases(provider, artist.id, artist.mid)
                synchronized(artistNames) {
                    if (artistNames.size >= 160) artistNames.remove(artistNames.keys.first())
                    artistNames[key] = names
                }
            }
        }
        if (revision != PluginHub.revision(provider)) return emptyMap()
        return synchronized(artistNames) { artists.mapNotNull { artist ->
            artistNames[key(artist)]?.let { artist.id to it }
        }.toMap() }
    }

    private suspend fun selection(
        track: Track, hit: LyricHit, match: LyricMatch, duration: Long = track.duration, instrumentalOnly: Boolean = false,
    ): LyricSelection? {
        lyricEvent(hit.source, "fetch")
        val payload = gateway.fetch(hit)
        val identity = if (match.confidence == LyricConfidence.Manual) hit.recording else track
        val document = payload.providerDocument(duration, identity, hit.source == LyricSource.Lrclib)
        if (!document.hasContent) {
            lyricEvent(hit.source, "empty")
            return null
        }
        if (instrumentalOnly && !document.instrumental) {
            lyricEvent(hit.source, "exclude.artist")
            return null
        }
        val quality = LyricQuality.evaluate(document, duration)
        if (match.confidence == LyricConfidence.Metadata && match.durationDifference != null &&
            match.durationDifference > 3_000 && (quality.timeline < 1.0 || quality.lineCount < 3)) {
            lyricEvent(hit.source, "exclude.duration")
            return null
        }
        return LyricSelection(hit.source, hit.recording.lyricReference(), document, match, quality)
    }
}
