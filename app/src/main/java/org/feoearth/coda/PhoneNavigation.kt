package org.feoearth.coda

import java.io.Serializable

internal enum class ArtistSection(val title: String) {
    Songs("热门单曲"), Albums("专辑"), Singles("EP 与单曲"), Similar("相似歌手"),
}

internal data class ArtistSectionDestination(val artist: CatalogEntry, val section: ArtistSection) : Serializable

internal data class SearchResultRoute(val keyword: String, val tab: SearchTab, val source: MusicProvider?) : Serializable

internal data class TabletSidebarRoot(val key: String, val depth: Int) : Serializable {
    private companion object {
        const val serialVersionUID = 1L
    }
}

internal data class PhoneDestination(
    val tab: PhoneTab,
    val page: PhonePage? = null,
    val collection: CatalogEntry? = null,
    val ancestors: List<CatalogEntry>? = null,
    val exploreCategory: String? = null,
    val artistSection: ArtistSectionDestination? = null,
    val sidebarRoot: TabletSidebarRoot? = null,
    val searchResults: SearchResultRoute? = null,
    val downloadRoute: DownloadLibraryRoute? = null,
    /** Platform that owns this secondary page. Null means the page aggregates every enabled platform. */
    val platform: MusicProvider? = null,
    val songSlot: String? = null,
) : Serializable {
    val collections: List<CatalogEntry> get() = ancestors.orEmpty() + listOfNotNull(collection)
    val depth: Int get() = (if (page != null) 1 else 0) + collections.size + (if (artistSection != null) 1 else 0) +
        (if (searchResults != null) 1 else 0) + when (downloadRoute) {
            is DownloadLibraryRoute.Collection -> 2
            null -> 0
            else -> 1
        }
    val isSidebarRoot: Boolean get() = sidebarRoot?.depth == depth
    val visibleArtistSection: ArtistSection? get() = artistSection?.takeIf { collection?.matches(it.artist) == true }?.section
    val pageTitle: String? get() = searchResults?.tab?.title ?: exploreCategory ?: page?.titleFor(platform ?: collection?.provider)
    val pageStateKey: String get() = searchResults?.let { "$tab/search/${it.source}/${it.tab}/${it.keyword}" }
        ?: downloadRoute?.let { "$tab/$page/$platform/$it" }
        ?: songSlot?.let { "$tab/$page/$platform/song/$it" }
        ?: exploreCategory?.let { "$tab/$page/$platform/$it" } ?: "$tab/$page/$platform"
    val collectionStateKey: String? get() = collection?.let { entry ->
        visibleArtistSection?.let { sectionKey(entry, it) } ?: stateKey(entry)
    }
    val collectionStateKeys: List<String> get() = collections.map(::stateKey) +
        listOfNotNull(artistSection?.let { sectionKey(it.artist, it.section) })

    private fun stateKey(entry: CatalogEntry) =
        "$pageStateKey/${entry.provider}/${entry.kind}/${entry.id}/${entry.remoteKey}"

    private fun sectionKey(artist: CatalogEntry, section: ArtistSection) = "${stateKey(artist)}/$section"

    fun openRelated(entry: CatalogEntry): PhoneDestination {
        val trail = collections
        val existing = trail.indexOfLast { it.matches(entry) }
        val prefix = if (existing >= 0) trail.take(existing) else trail
        val section = artistSection?.takeIf { section -> prefix.any { it.matches(section.artist) } }
        return copy(collection = entry, ancestors = prefix.takeIf { it.isNotEmpty() }, artistSection = section)
    }

    // A platform change replaces the leaf, preserving the section we came from.
    fun replaceCollection(entry: CatalogEntry): PhoneDestination =
        copy(collection = null).openRelated(entry)

    fun parent(): PhoneDestination {
        val trail = ancestors.orEmpty()
        val parent = when {
            visibleArtistSection != null -> copy(artistSection = null)
            collection != null -> copy(collection = trail.lastOrNull(), ancestors = trail.dropLast(1).takeIf { it.isNotEmpty() })
            downloadRoute is DownloadLibraryRoute.Collection -> copy(downloadRoute = DownloadLibraryRoute.Category(downloadRoute.category))
            downloadRoute != null -> copy(downloadRoute = null)
            else -> copy(page = null, exploreCategory = null, searchResults = null, platform = null, songSlot = null)
        }
        return if (sidebarRoot != null && parent.depth < sidebarRoot.depth) parent.copy(sidebarRoot = null) else parent
    }

    private companion object {
        const val serialVersionUID = 3032187349112933655L
    }
}

/** True when this route's content or an open collection belongs to [provider]. */
internal fun PhoneDestination.boundTo(provider: MusicProvider): Boolean {
    if (platform == provider) return true
    if (collections.any { it.provider == provider }) return true
    if (searchResults?.source == provider) return true
    return false
}

internal data class PhoneNavigation(
    val tab: PhoneTab = PhoneTab.Home,
    val destinations: Map<PhoneTab, PhoneDestination> = emptyMap(),
) : Serializable {
    val current: PhoneDestination get() = destination(tab)

    fun destination(tab: PhoneTab): PhoneDestination = destinations[tab] ?: PhoneDestination(tab)

    fun select(target: PhoneTab, popToRootOnReselect: Boolean = true): PhoneNavigation = when {
        target != tab -> copy(tab = target)
        popToRootOnReselect -> replace(PhoneDestination(tab))
        else -> this
    }

    fun replace(destination: PhoneDestination): PhoneNavigation {
        val next = if (destination.depth == 0) destinations - destination.tab
            else destinations + (destination.tab to destination)
        return copy(destinations = next)
    }

    fun openSidebar(destination: PhoneDestination, key: String): PhoneNavigation =
        replace(destination.copy(sidebarRoot = TabletSidebarRoot(key, destination.depth))).copy(tab = destination.tab)

    /** Pops routes owned by [provider] and leaves every other tab's stack in place. */
    fun withoutPlatform(provider: MusicProvider): PhoneNavigation {
        fun prune(route: PhoneDestination): PhoneDestination {
            var remaining = route
            while (remaining.boundTo(provider)) {
                if (remaining.page == PhonePage.OnlineHistory && remaining.platform == provider && remaining.collection == null) {
                    return remaining.copy(page = PhonePage.History, platform = null)
                }
                val parent = remaining.parent()
                if (parent == remaining) return PhoneDestination(route.tab)
                remaining = parent
            }
            return remaining
        }
        return copy(destinations = destinations.mapValues { (_, route) -> prune(route) }.filterValues { it.depth > 0 })
    }

    fun remove(entry: CatalogEntry): PhoneNavigation {
        val openedFromSidebar = current.sidebarRoot?.key == sidebarPlaylistKey(entry)
        val pruned = copy(destinations = destinations.mapValues { (_, route) ->
            var remaining = route
            while (remaining.collections.any { it.matches(entry) }) remaining = remaining.parent()
            remaining
        }.filterValues { it.depth > 0 })
        return if (openedFromSidebar) {
            pruned.openSidebar(PhoneDestination(PhoneTab.Home), sidebarTabKey(PhoneTab.Home))
        } else pruned
    }

    private companion object {
        const val serialVersionUID = -6368156566399766404L
    }
}

internal fun CatalogEntry.matches(other: CatalogEntry): Boolean =
    provider == other.provider && kind == other.kind && id == other.id && remoteKey == other.remoteKey

internal val CatalogEntry.hasArtistDiscography: Boolean
    get() = kind == CatalogKind.Artists && provider.scriptPlatform()?.has("catalog@1", "getArtistAlbums") != false
