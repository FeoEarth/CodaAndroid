// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.5 SidebarView.swift & AccountSwitcherCard.swift.
package org.feoearth.coda

internal data class TabletPlatformPlaylistSection(
    val provider: MusicProvider,
    val playlists: List<CatalogEntry>,
    val canCreate: Boolean,
)

internal data class TabletSidebarAggregateLibrary(
    val shortcuts: List<PhonePage>,
    val primaryLiked: CatalogEntry?,
    val platformSections: List<TabletPlatformPlaylistSection>,
)

/**
 * Pure display-only identity state for the Pad top identity bar.
 * Cycling the displayed avatar NEVER mutates aggregate scope, platform priority order,
 * or default request context.
 */
internal fun resolvePadDisplayedAccount(
    enabledAccounts: List<SavedMusicAccount>,
    displayedProvider: MusicProvider?,
): SavedMusicAccount? {
    if (enabledAccounts.isEmpty()) return null
    return enabledAccounts.firstOrNull { it.provider == displayedProvider } ?: enabledAccounts.first()
}

internal fun cyclePadDisplayedAccount(
    enabledAccounts: List<SavedMusicAccount>,
    displayedProvider: MusicProvider?,
    delta: Int,
): MusicProvider? {
    if (enabledAccounts.isEmpty()) return null
    if (enabledAccounts.size == 1) return enabledAccounts.first().provider
    val currentIndex = enabledAccounts.indexOfFirst { it.provider == displayedProvider }.coerceAtLeast(0)
    val nextIndex = Math.floorMod(currentIndex + delta, enabledAccounts.size)
    return enabledAccounts[nextIndex].provider
}

internal fun padEnabledPlatformSummary(
    enabledSignedInCount: Int,
    browsingCount: Int,
): String = when {
    enabledSignedInCount > 0 -> "$enabledSignedInCount 个平台"
    browsingCount > 0 -> "$browsingCount 个游客平台"
    else -> "未启用平台"
}

/**
 * Orders a single platform's playlists following Coda 0.1.5 `AggregateMode.playlists(of:)`:
 * Liked songs first, then user-created playlists, then subscribed/saved playlists.
 */
internal fun orderedPlatformPlaylists(
    provider: MusicProvider,
    playlists: List<CatalogEntry>,
): List<CatalogEntry> {
    val filtered = playlists
        .filter { it.provider == provider && it.kind == CatalogKind.Playlists }
        .distinctBy(::sidebarPlaylistKey)
    val separatesSaved = provider.separatesSavedPlaylists
    val liked = filtered.filter(CatalogEntry::likedList)
    val created = filtered.filter { !it.likedList && (!separatesSaved || it.owned) }
    val saved = if (separatesSaved) filtered.filter { !it.likedList && !it.owned } else emptyList()
    return liked + created + saved
}

internal fun tabletSidebarAggregateLibrary(
    providers: List<MusicProvider>,
    playlistsByProvider: Map<MusicProvider, List<CatalogEntry>>,
): TabletSidebarAggregateLibrary {
    val hasLibrary = providers.isNotEmpty()
    val hasCloud = providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud) }
    val hasRecents = providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.RecentPlays) }
    val hasCollections = providers.any { MusicPlatformCapabilities.supports(it, PlatformCapability.Collections) }

    val sections = providers.map { provider ->
        val ordered = orderedPlatformPlaylists(provider, playlistsByProvider[provider].orEmpty())
        TabletPlatformPlaylistSection(
            provider = provider,
            playlists = ordered,
            canCreate = MusicPlatformCapabilities.supports(provider, PlatformCapability.PlaylistCreation),
        )
    }
    val primaryLiked = sections.firstNotNullOfOrNull { section ->
        section.playlists.firstOrNull(CatalogEntry::likedList)
    }

    val hasLiked = primaryLiked != null
    val shortcuts = buildList {
        if (hasLibrary) {
            if (hasLiked) add(PhonePage.LikedSongs)
            add(if (hasRecents) PhonePage.OnlineHistory else PhonePage.History)
            if (hasCollections) add(PhonePage.Collections)
            if (hasCloud) add(PhonePage.Cloud)
            add(PhonePage.Downloads)
        } else {
            add(PhonePage.Downloads)
            add(PhonePage.History)
            if (hasCloud) add(PhonePage.Cloud)
        }
    }

    return TabletSidebarAggregateLibrary(
        shortcuts = shortcuts,
        primaryLiked = primaryLiked,
        platformSections = sections,
    )
}

/** Liked playlists in platform order. Each platform keeps its own list in the shelves below. */
internal fun likedPlaylistsOf(
    providers: List<MusicProvider>,
    playlistsOf: (MusicProvider) -> List<CatalogEntry>,
): List<CatalogEntry> = providers.mapNotNull { provider ->
    playlistsOf(provider).firstOrNull(CatalogEntry::likedList)
}

internal fun likedPlaylists(model: CodaModel): List<CatalogEntry> =
    likedPlaylistsOf(model.musicAccounts.providers, model::profilePlaylists)

internal fun mergeLikedDetails(lists: List<CollectionDetails>): CollectionDetails {
    val times = mutableListOf<Long>().takeIf { lists.all { it.tracks.size == it.addedTimes.size } }
    val tracks = mergeLikedTracks(lists.map { it.tracks }) { source, row ->
        times?.add(lists[source].addedTimes[row])
    }
    return CollectionDetails(tracks, addedTimes = times.orEmpty())
}

/** Round-robin across platforms so one account's likes cannot crowd out the others. */
internal fun mergeLikedTracks(
    lists: List<List<Track>>, included: ((source: Int, row: Int) -> Unit)? = null,
): List<Track> {
    val max = lists.maxOfOrNull { it.size } ?: return emptyList()
    val seen = HashSet<String>()
    val merged = ArrayList<Track>()
    for (rank in 0 until max) {
        for ((source, list) in lists.withIndex()) {
            if (rank >= list.size) continue
            val track = list[rank]
            if (seen.add(track.id)) {
                merged += track
                included?.invoke(source, rank)
            }
        }
    }
    return merged
}

internal fun sidebarTabKey(tab: PhoneTab): String = "tab:${tab.name}"

internal fun sidebarPageKey(page: PhonePage): String = "library:${page.name}"

internal fun sidebarPlaylistKey(entry: CatalogEntry): String =
    "playlist:${entry.provider}:${entry.id}:${entry.remoteKey.orEmpty()}"
