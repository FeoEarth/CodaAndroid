package org.feoearth.coda

/** Multi-account enablement, guest browsing, platform priority order, and default request context. */
internal data class PlatformDirectory(
    val order: List<MusicProvider> = MusicProvider.entries,
    val disabled: Set<MusicProvider> = emptySet(),
    val guests: Set<MusicProvider> = emptySet(),
) {
    // Guest and signed-in cards share the same ordering. Multiple accounts count once.
    val canReorder: Boolean get() = order.size >= 2 && order.any { it != order.first() }

    fun loginTarget(saved: List<SavedMusicAccount>): MusicProvider? {
        var first: MusicProvider? = null
        for (provider in order) {
            if (!MusicPlatformCapabilities.supports(provider, PlatformCapability.Login)) continue
            if (first == null) first = provider
            if (saved.none { it.provider == provider }) return provider
        }
        return first
    }

    val searchProviders: List<MusicProvider> get() = order.filter { it !in disabled && MusicPlatformCapabilities.supports(it, PlatformCapability.Search) }

    fun activeAccounts(accounts: List<SavedMusicAccount>) = order.mapNotNull { provider ->
        accounts.firstOrNull { it.provider == provider && it.active && provider !in disabled }
    }

    fun providers(accounts: List<SavedMusicAccount>): List<MusicProvider> =
        activeAccounts(accounts).map(SavedMusicAccount::provider)

    fun browsingProviders(accounts: List<SavedMusicAccount>): List<MusicProvider> {
        val signedIn = activeAccounts(accounts).mapTo(mutableSetOf(), SavedMusicAccount::provider)
        return order.filter { it !in disabled && (it in signedIn || it in guests) }
    }

    fun hasLibrary(accounts: List<SavedMusicAccount>): Boolean = providers(accounts).isNotEmpty()

    fun hasCloud(accounts: List<SavedMusicAccount>): Boolean =
        providers(accounts).any { MusicPlatformCapabilities.supports(it, PlatformCapability.Cloud) }

    fun hasRecents(accounts: List<SavedMusicAccount>): Boolean =
        providers(accounts).any { MusicPlatformCapabilities.supports(it, PlatformCapability.RecentPlays) }

    fun defaultRequest(accounts: List<SavedMusicAccount>): MusicRequestContext {
        val account = activeAccounts(accounts).firstOrNull()
        return if (account != null) MusicRequestContext(account.provider, account.id)
        else MusicRequestContext(order.firstOrNull { it in guests && it !in disabled } ?: order.firstOrNull { it !in disabled } ?: MusicProvider.of("local"), null)
    }

    fun enabled(account: SavedMusicAccount) = account.active && account.provider !in disabled
    fun guestEnabled(provider: MusicProvider) = provider in guests && provider !in disabled

    fun setEnabled(provider: MusicProvider, enabled: Boolean) =
        copy(disabled = if (enabled) disabled - provider else disabled + provider)

    fun toggleGuest(provider: MusicProvider): PlatformDirectory = if (guestEnabled(provider)) copy(guests = guests - provider)
        else copy(guests = guests + provider, disabled = disabled - provider)

    fun move(provider: MusicProvider, offset: Int): PlatformDirectory {
        val index = order.indexOf(provider)
        if (index < 0) return this
        val target = (index + offset).coerceIn(order.indices)
        return copy(order = order.toMutableList().apply { removeAt(index); add(target, provider) })
    }

    fun setOrder(newOrder: List<MusicProvider>): PlatformDirectory =
        copy(order = normalize(newOrder.map(MusicProvider::name)))

    companion object {
        fun normalize(saved: List<String>): List<MusicProvider> {
            val visible = MusicProvider.entries
            return (saved.mapNotNull(MusicProvider::decode).filter { it in visible } + visible).distinct()
        }
    }
}

internal data class MusicRequestContext(val provider: MusicProvider, val accountID: String?)

internal fun disabledProviderHandler(
    resetProviderViews: (MusicProvider) -> Unit,
    refreshDownloadScopes: () -> Unit,
): (MusicProvider) -> Unit = { provider ->
    resetProviderViews(provider)
    refreshDownloadScopes()
}

internal enum class PlatformCapability {
    Login, UserPlaylists, PlaylistCreation, Collections, PlayRanking, Search, Suggestions, Charts, Playback, Lyrics, Comments, Cloud, RecentPlays
}

/** Capabilities of the Android adapters. Search endpoints stay independent of account activation. */
internal object MusicPlatformCapabilities {
    fun supports(provider: MusicProvider, capability: PlatformCapability): Boolean =
        PlatformRegistry.adapter(provider).supports(capability)

}

internal val MusicProvider.hasOnlineHistory: Boolean
    get() = MusicPlatformCapabilities.supports(this, PlatformCapability.RecentPlays)
