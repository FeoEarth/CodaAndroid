// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val TV_PLAYLIST_PAGE_SIZE = 36

internal data class TvPlaylistPage(
    val provider: MusicProvider,
    val entries: List<CatalogEntry>,
    val loading: Boolean,
    val failed: Boolean,
    val hasMore: Boolean,
)

internal fun DiscoveryState.tvPlaylistPage(provider: MusicProvider, offset: Int): TvPlaylistPage {
    val start = offset.coerceIn(0, entries.size)
    val count = minOf(TV_PLAYLIST_PAGE_SIZE, entries.size - start)
    return TvPlaylistPage(
        provider, entries.subList(start, start + count).toList(), loading, error != null,
        hasMore = entries.size - start > count,
    )
}

internal fun MusicAccounts.supportsTvPlaylists(provider: MusicProvider): Boolean =
    requestContext(provider).accountID != null &&
        (PluginHub.supports(provider, "library@1", "getUserPlaylists") ||
            PluginHub.supports(provider, "library@1", "getLikedSongs"))

/** Use the same account-scoped cache and in-flight reads as the TV's Library tab. */
internal suspend fun loadTvPlaylists(model: CodaModel?, refresh: Boolean, offset: Int): List<TvPlaylistPage> {
    if (model == null) return emptyList()
    return withContext(Dispatchers.Main.immediate) {
        val accounts = model.musicAccounts
        fun sources() = accounts.providers.filter(accounts::supportsTvPlaylists)
        val library = model.scriptLibrary
        if (offset == 0) {
            val jobs = sources().mapNotNull { provider ->
                library.refresh(provider, force = refresh && !library.content(provider).loading, refreshLikes = false)
            }
            // A slow provider must not hold the local library hostage. Its job belongs
            // to the model and keeps running while the browser displays cached results.
            withTimeoutOrNull(4_000L) { jobs.joinAll() }
        }
        // Re-check the account after suspension so a logout cannot publish old playlists.
        sources().map { provider -> library.content(provider).tvPlaylistPage(provider, offset) }
    }
}
