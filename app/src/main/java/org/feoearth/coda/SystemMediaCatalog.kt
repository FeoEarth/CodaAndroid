// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.media3.common.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MAX_RESULTS = 100

internal fun <T> List<T>.mediaPage(page: Int, pageSize: Int): List<T> {
    require(page >= 0 && pageSize > 0)
    val start = (page.toLong() * pageSize).coerceAtMost(size.toLong()).toInt()
    return subList(start, start + minOf(size - start, pageSize, MAX_RESULTS))
}

// Restrict assistant requests to the same active accounts and guest platforms as Android Auto.
// Recheck the revision after network work so results cannot cross an account switch.
internal fun SharedPreferences.mediaAccounts(): Map<MusicProvider, PlaybackAccount> {
    val directory = readPlatformDirectory(this)
    return buildMap {
        for (provider in directory.order) {
            if (provider in directory.disabled) continue
            val revision = PlaybackStreams.accountRevision(provider)
            if (if (revision.id == null) directory.guestEnabled(provider) else revision.credentialFingerprint.isNotEmpty() && expiredMusicAccounts[provider] != revision.id) {
                put(provider, revision)
            }
        }
    }
}

internal fun visible(track: Track, providers: List<MusicProvider>): Boolean =
    !track.privateCloud && (track.localUri != null || track.playbackProvider in providers)

internal fun Library.mediaTracks(providers: List<MusicProvider> = preferences.mediaAccounts().keys.toList()): List<Track> =
    (tracks(Library.FAVORITES).asSequence() + tracks(Library.LOCAL).asSequence())
        .filter { visible(it, providers) }.distinctBy(Track::id).toList()

/** Shared by MediaBrowser, legacy playFromSearch, the voice entry point and Android Auto. */
internal class SystemMediaCatalog(
    private val library: Library,
    private val ready: suspend () -> Unit,
    private val fetch: suspend (MusicProvider, String, CatalogKind, Int?) -> CatalogResults = ::fetchSearchPage,
    private val details: suspend (CatalogEntry) -> CollectionDetails = ::detailsFor,
    private val local: LocalMediaBrowser? = null,
) {
    private val preferences get() = library.preferences

    fun enabled(): Boolean = preferences.getInt(Disclaimer.ACCEPTED_VERSION_KEY, 0) >= Disclaimer.VERSION &&
        preferences.getBoolean(OnboardingProgress.SIGN_IN_COMPLETED_KEY, false)

    fun accounts() = preferences.mediaAccounts()

    suspend fun libraryTracks(): List<Track> = withContext(Dispatchers.IO) {
        if (enabled()) library.mediaTracks() else emptyList()
    }

    suspend fun find(request: MediaQuery): List<Track> = withContext(Dispatchers.IO) {
        if (!enabled() || request.resume) return@withContext emptyList()
        ready()
        val snapshot = accounts()
        val localOrder = snapshot.keys.toList()
        val matches = when {
            request.favorites -> library.tracks(Library.FAVORITES).filter { visible(it, localOrder) }
            request.kind == CatalogKind.Playlists -> emptyList()
            else -> (if (local == null) library.mediaTracks(localOrder) else
                (library.tracks(Library.FAVORITES) + local.songs(request.searchTerm))
                    .filter { visible(it, localOrder) }.distinctBy(Track::id)).filter(request::matches).sortedByDescending {
                it.title.equals(request.title.ifEmpty { request.keyword }, ignoreCase = true)
            }
        }
        if (matches.isNotEmpty() || request.favorites) return@withContext matches.take(MAX_RESULTS).takeIf { snapshot == accounts() }.orEmpty()
        withTimeoutOrNull(9_000) {
            val order = snapshot.keys.toList()
            val results = coroutineScope {
                order.map { provider ->
                    async {
                        try {
                            val page = withTimeoutOrNull(4_500) { fetch(provider, request.searchTerm, request.kind, null) }
                            if (page == null && CodaLogger.enabled()) {
                                CodaLogger.event(LogModule.MEDIA, "search.provider.timeout", LogLevel.WARN)
                            }
                            page
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            logFailure(LogModule.MEDIA, "search.provider", failure, candidate = true)
                            null
                        }
                    }
                }.awaitAll()
            }
            val selected = if (request.kind == CatalogKind.Songs) {
                val groups = SearchGroups<Track>(order, SearchIdentity::song, { true }, mergeWithinProvider = true)
                groups.append(results.flatMapIndexed { index, page ->
                    page?.tracks.orEmpty().take(30).mapIndexed { rank, track -> SearchGroups.Hit(order[index], track, rank) }
                })
                groups.results.filter { (track, _) ->
                    visible(track, order) && request.matches(track)
                }.sortedByDescending { (track, _) -> track.title.equals(request.title.ifEmpty { request.keyword }, true) }
                    .take(MAX_RESULTS).map { (track, versions) ->
                        if (versions.size > 1) playbackVersions.remember(track, versions, aggregate = true)
                        track
                    }
            } else {
                val entry = results.filterNotNull().flatMap { it.entries }.filter {
                    it.kind == request.kind && it.provider in order && it.title.contains(request.keyword, true)
                }.maxByOrNull { it.title.equals(request.keyword, true) } ?: return@withTimeoutOrNull emptyList()
                details(entry).tracks.filter { visible(it, order) && (request.artist.isBlank() ||
                    it.artist.contains(request.artist, true)) }.take(MAX_RESULTS)
            }
            selected.takeIf { snapshot == accounts() }.orEmpty()
        } ?: throw java.net.SocketTimeoutException()
    }
}

internal fun Track.searchItem(): MediaItem {
    val intent = if (playbackVersions.aggregateTracks(this).isEmpty()) PlaybackIntent.Normal else PlaybackIntent.Aggregate
    return QueueSlot(QueueSlot.newId(), this, intent = intent).toMediaItem()
}
