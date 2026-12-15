// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Derive recovery from the request which produced the still-visible error. An unrelated
 * search or scene failure can never redirect a playlist or chart retry to service settings. */
internal fun String?.homeRecovery(): SettingsPage = when (this) {
    "signer-config", "signer-account", "signer-permission", "signer-token-required",
    "signer-token-rejected", "signer-forbidden", "signer-protocol", "signer" -> SettingsPage.PluginService
    "permission-denied", "permission" -> SettingsPage.PluginPermissions
    "auth-required", "verification-required" -> SettingsPage.Overview
    "invalid-response", "rejected" -> SettingsPage.PluginDiagnostics
    else -> SettingsPage.NetworkStatus
}

internal val Throwable?.homeCode get() = (this as? PluginFailure)?.code

internal fun ProviderHomeData.failedStages(): Map<HomeStage, SettingsPage> = buildMap {
    if (primaryFailed) put(HomeStage.Primary, primaryCode.homeRecovery())
    if (daily.error != null) put(HomeStage.Daily, daily.failureCode.homeRecovery())
    if (radars.error != null) put(HomeStage.Radars, radars.failureCode.homeRecovery())
    if (albums.error) put(HomeStage.Albums, albums.failureCode.homeRecovery())
    if (artists.error) put(HomeStage.Artists, artists.failureCode.homeRecovery())
    for ((slot, _, state) in blocks) {
        if (state.error == null) continue
        val stage = when (slot) {
            "playlists" -> HomeStage.Playlists
            "similar" -> HomeStage.Likes
            "songSuggestions" -> HomeStage.CurrentSong
            "dailyCollections" -> HomeStage.DailyCollections
            "trending", "regional" -> HomeStage.Songs
            else -> HomeStage.Primary
        }
        if (get(stage) != SettingsPage.PluginService) put(stage, state.failureCode.homeRecovery())
    }
}

internal data class HomeAction(val page: SettingsPage, val plugin: String?)

/** Reserve at most one settings link per plugin. A scene-only problem belongs on its shelf. */
internal fun homeAction(
    failures: List<Pair<MusicProvider, SettingsPage>>, sceneOwners: Set<String>,
    owner: (MusicProvider) -> String?,
): HomeAction? {
    val choices = failures.mapNotNull { (provider, page) ->
        val plugin = owner(provider)
        when {
            page == SettingsPage.PluginService && plugin != null && plugin in sceneOwners -> null
            page == SettingsPage.NetworkStatus || page == SettingsPage.Overview -> HomeAction(page, null)
            plugin != null -> HomeAction(page, plugin)
            else -> null
        }
    }
    return choices.firstOrNull { it.page != SettingsPage.NetworkStatus } ?: choices.firstOrNull()
}

/** Keep successful siblings and unrelated errors. Only resume the tail of an interrupted
 * request and repeat requests which actually failed on the edited service. */
internal fun ProviderHomeData.afterServiceEdit(revision: ServiceRevision, rest: HomeLoad?): ProviderHomeData {
    val retry = if (revision.affected) failedStages().filterValues { it == SettingsPage.PluginService }.keys else emptySet()
    val stages = buildSet {
        addAll(retry)
        // Atomic feeds can supply playlist and song slots without exposing separate methods.
        if (HomeStage.Playlists in retry || HomeStage.Songs in retry) add(HomeStage.Primary)
        if (rest != null) addAll(HomeStage.entries.drop(rest.next.ordinal).filter { rest.stages == null || it in rest.stages })
    }
    val plan = if (stages.isEmpty()) null else HomeLoad(rest?.force ?: false, rest?.failedOnly ?: true,
        rest?.seed ?: feeds[DiscoveryFeed.SongSuggestions]?.seed, stages = stages)
    return copy(scriptRevision = revision.current, sceneShelf = sceneShelf?.rebind(revision.affected), unfinished = plan)
}
