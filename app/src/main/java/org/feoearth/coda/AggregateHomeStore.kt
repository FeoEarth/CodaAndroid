// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.7 AggregateHomeModel.swift & AggregateHomeView.swift.
package org.feoearth.coda

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Stable identity for a continuous-play card, scoped by source and action. */
internal enum class AggregateRadioKind { PersonalFm, GuessYouLike, DefaultScene }

/**
 * Lazy list keys. The first occurrence keeps [id]; a later item with the same id gets a
 * stable `#n` suffix so both cards stay on screen.
 */
internal fun stableLazyKeys(ids: List<String>): List<String> {
    val counts = HashMap<String, Int>(ids.size)
    val used = HashSet<String>(ids.size)
    return ids.map { id ->
        var count = counts[id] ?: 0
        var key = if (count == 0) id else "$id#$count"
        // Remote IDs can themselves contain a generated occurrence suffix.
        while (!used.add(key)) key = "$id#${++count}"
        counts[id] = count + 1
        key
    }
}

internal sealed interface AggregateFeaturedSlot {
    val key: String
    val provider: MusicProvider

    data class Daily(
        override val provider: MusicProvider,
        val title: String,
        val tracks: List<Track>,
        val loading: Boolean,
        val artwork: String?,
    ) : AggregateFeaturedSlot {
        override val key: String = "daily:${provider.name}"
    }

    data class ContinuousRadio(
        override val provider: MusicProvider,
        val title: String,
        val subtitle: String,
        val kind: AggregateRadioKind,
        val artwork: String?,
    ) : AggregateFeaturedSlot {
        override val key: String = "radio:${provider.name}:${kind.name}"
        val qqGuess: Boolean get() = kind == AggregateRadioKind.GuessYouLike
        val defaultScene: Boolean get() = kind == AggregateRadioKind.DefaultScene
    }

    data class Heartbeat(
        override val provider: MusicProvider,
        val artwork: String?,
    ) : AggregateFeaturedSlot {
        override val key: String = "heartbeat:${provider.name}"
    }

    data class Cover(
        override val provider: MusicProvider,
        val entry: CatalogEntry,
        val caption: String,
        val index: Int,
    ) : AggregateFeaturedSlot {
        override val key: String = "cover:${provider.name}:$index"
    }

    /** Same key as the cover that will replace this slot, so the row does not jump. */
    data class Pending(
        override val provider: MusicProvider,
        val index: Int,
    ) : AggregateFeaturedSlot {
        override val key: String = "cover:${provider.name}:$index"
    }
}

/** Registration and current grants determine whether a daily mix is available. */
internal fun MusicProvider.supportsDailySongs(): Boolean = scriptPlatform()?.has("recommendations@1", "getDailySongs") == true

internal fun MusicProvider.supportsPersonalFm(): Boolean = scriptPlatform()?.has("recommendations@1", "getPersonalFm") == true

/** Platforms whose continuous card can actually start playback in this app. */
internal fun MusicProvider.playsAggregateRadio(): Boolean =
    RadioMode.entries.any { it.provider == this }

internal fun aggregateDailyTitle(provider: MusicProvider): String =
    provider.scriptPlatform()?.let { it.metadata("recommendations@1")?.text("dailyTitle") ?: it.metadata("coda.home@1")?.text("dailyTitle") }
        ?: "每日推荐"

/**
 * Artist line from Coda 0.1.5. Names are split on " / ", emptied, and de-duplicated.
 * More than [limit] names keep the first ones and append 「以及其他」.
 */
internal fun aggregateFeatureArtists(tracks: List<Track>, limit: Int = 6): String {
    val names = LinkedHashSet<String>()
    artists@ for (track in tracks) {
        val raw = if (track.artists.isNotEmpty()) track.artists.map(TrackArtist::name) else listOf(track.artist)
        for (name in raw) {
            for (part in name.split(" / ")) {
                val trimmed = part.trim()
                if (trimmed.isNotEmpty()) names += trimmed
                if (names.size > limit) break@artists
            }
        }
    }
    if (names.isEmpty()) return ""
    val listed = names.take(limit)
    return if (names.size > limit) listed.joinToString("、") + "以及其他" else listed.joinToString("、")
}

internal sealed interface AggregateHomeSection {
    val key: String
    val provider: MusicProvider
    val group: Int

    data class ListeningScenes(
        override val provider: MusicProvider,
        val shelf: HomeScenes,
    ) : AggregateHomeSection {
        override val key: String = "scenes:${provider.sourceId}"
        override val group: Int = 0
    }

    data class SongShelf(
        override val provider: MusicProvider,
        val feed: DiscoveryFeed?,
        val title: String,
        val tracks: List<Track>,
        val loading: Boolean,
        val error: String?,
        val page: PhonePage?,
        val slot: String,
    ) : AggregateHomeSection {
        override val key: String = "songs:${provider.name}:$slot"
        override val group: Int = 1
    }

    data class PlaylistShelf(
        override val provider: MusicProvider,
        val feed: DiscoveryFeed?,
        val title: String,
        val entries: List<CatalogEntry>,
        val loading: Boolean,
        val error: String?,
        val page: PhonePage?,
        val isSceneRadio: Boolean = false,
        val slot: String? = null,
    ) : AggregateHomeSection {
        override val key: String = "playlists:${provider.name}:${slot ?: feed?.name ?: title}${if (isSceneRadio) ":radio" else ""}"
        override val group: Int = 2
    }

    data class AlbumShelf(
        override val provider: MusicProvider,
        val entries: List<CatalogEntry>,
        val loading: Boolean,
        val error: Boolean,
    ) : AggregateHomeSection {
        override val key: String = "albums:${provider.name}"
        override val group: Int = 3
    }

    data class ArtistShelf(
        override val provider: MusicProvider,
        val entries: List<CatalogEntry>,
        val loading: Boolean,
        val error: Boolean,
    ) : AggregateHomeSection {
        override val key: String = "artists:${provider.name}"
        override val group: Int = 4
    }
}

internal data class ProviderHomeData(
    val provider: MusicProvider,
    val accountId: String?,
    val generation: Int,
    val daily: DiscoveryState = DiscoveryState(),
    val radars: DiscoveryState = DiscoveryState(),
    val feeds: Map<DiscoveryFeed, DiscoveryState> = emptyMap(),
    val albums: CatalogPageState = CatalogPageState(),
    val artists: CatalogPageState = CatalogPageState(),
    val loadedAt: Long = 0L,
    val attemptedAt: Long = loadedAt,
    val blocks: List<ScriptBlock> = emptyList(),
    val sceneShelf: HomeScenes? = null,
    val previousSeeds: Set<String> = emptySet(),
    val scriptRevision: String? = null,
    val feedAwaitingLogin: Boolean = false,
    val playlistsAwaitingLogin: Boolean = false,
    val primaryFailed: Boolean = false,
    val primaryCode: String? = null,
    val unfinished: HomeLoad? = null,
) {
    val interrupted: Boolean get() = unfinished != null
    val isSignedIn: Boolean get() = accountId != null
    val awaitingLogin: Boolean get() = sceneShelf?.issue == SceneIssue.Login || feedAwaitingLogin || playlistsAwaitingLogin ||
        albums.awaitingLogin || artists.awaitingLogin || blocks.any { it.state.awaitingLogin }
    val failed: Boolean get() = feedFailed || sceneShelf?.failed == true
    val feedFailed: Boolean get() = primaryFailed || albums.error || artists.error ||
        daily.error != null || radars.error != null || blocks.any { it.state.error != null } ||
        feeds.values.any { it.error != null }

    val outcome: PluginOutcome get() = when {
        !failed && awaitingLogin -> PluginOutcome.Pending
        !failed -> PluginOutcome.OK
        blocks.any { it.state.error == null && !it.state.awaitingLogin } ||
            feeds.values.any { it.error == null && !it.awaitingLogin } ||
            sceneShelf?.let { !it.failed && it.modes.isNotEmpty() } == true || !albums.error && albums.entries.isNotEmpty() ||
            !artists.error && artists.entries.isNotEmpty() || daily.error == null && daily.tracks.isNotEmpty() ||
            radars.error == null && radars.entries.isNotEmpty() -> PluginOutcome.Partial
        else -> PluginOutcome.Failed
    }
}

/**
 * Coda 0.1.7 featured row with the additional mixes offered by Android plugins.
 * For each platform in [order], alternates `[mix0, cover0, mix1, cover1, ...]`,
 * then round-robin interleaves across all platforms so every enabled platform gets fair visibility.
 */
internal fun buildAggregateFeaturedSlots(
    order: List<MusicProvider>,
    homes: Map<MusicProvider, ProviderHomeData>,
    accountPlaylists: (MusicProvider) -> List<CatalogEntry> = { emptyList() },
): List<AggregateFeaturedSlot> {
    val perPlatform = order.mapNotNull { provider ->
        val data = homes[provider] ?: return@mapNotNull null
        val mixes = mutableListOf<AggregateFeaturedSlot>()
        if (data.isSignedIn) {
            val art = FeaturedMixCovers(data, accountPlaylists)
            if (provider.supportsDailySongs() && (data.daily.tracks.isNotEmpty() || data.daily.loading)) {
                mixes += AggregateFeaturedSlot.Daily(
                    provider,
                    aggregateDailyTitle(provider),
                    data.daily.tracks,
                    data.daily.loading && data.daily.tracks.isEmpty(),
                    art.daily,
                )
            }
            val adapter = provider.scriptPlatform()
            if (adapter != null) {
                fun radio(title: String, kind: AggregateRadioKind) {
                    mixes += AggregateFeaturedSlot.ContinuousRadio(provider, title, "连续推荐", kind, art.next())
                }
                if (provider.supportsPersonalFm()) radio("私人漫游", AggregateRadioKind.PersonalFm)
                if (adapter.has("recommendations@1", "getRecommendedSongs"))
                    radio("猜你喜欢", AggregateRadioKind.GuessYouLike)
                if (adapter.has("coda.home@1", "getSceneFeed") && data.sceneShelf?.blocked != true &&
                    (data.sceneShelf != null || adapter.metadata("coda.home@1")?.optString("continuousMix") == "scenes"))
                    radio("${provider.label}推荐", AggregateRadioKind.DefaultScene)
                if (adapter.has("recommendations@1", "getIntelligenceList"))
                    mixes += AggregateFeaturedSlot.Heartbeat(provider, art.next())
            }
        }

        val awaitsRadars = data.isSignedIn &&
            data.radars.loading && data.radars.entries.isEmpty()
        val playlistState = data.feeds[DiscoveryFeed.Playlists]
        val awaitsPlaylists = playlistState?.loading == true && !data.interrupted
        val covers = mutableListOf<AggregateFeaturedSlot>()
        if (!awaitsRadars) {
            val seenCoverKeys = HashSet<String>()
            if (data.isSignedIn) {
                for (radar in data.radars.entries.take(3)) {
                    if (seenCoverKeys.add(radar.searchKey())) {
                        covers += AggregateFeaturedSlot.Cover(provider, radar, "专属雷达", covers.size)
                    }
                }
            }
            val playlistPool = playlistState?.entries.orEmpty()
            for (playlist in playlistPool) {
                if (covers.size >= 4) break
                if (mixes.any { it is AggregateFeaturedSlot.Daily && it.title == playlist.title }) continue
                if (seenCoverKeys.add(playlist.searchKey())) {
                    covers += AggregateFeaturedSlot.Cover(provider, playlist, "推荐歌单", covers.size)
                }
            }
        }
        if ((awaitsRadars || awaitsPlaylists) && covers.size < 4) {
            while (covers.size < 4) covers += AggregateFeaturedSlot.Pending(provider, covers.size)
        }

        val interleavedPlatform = mutableListOf<AggregateFeaturedSlot>()
        val maxLen = maxOf(mixes.size, covers.size)
        for (i in 0 until maxLen) {
            if (i < mixes.size) interleavedPlatform += mixes[i]
            if (i < covers.size) interleavedPlatform += covers[i]
        }
        interleavedPlatform.takeIf { it.isNotEmpty() }
    }

    val result = mutableListOf<AggregateFeaturedSlot>()
    val maxSlots = perPlatform.maxOfOrNull { it.size } ?: 0
    for (rank in 0 until maxSlots) {
        for (slots in perPlatform) {
            if (rank < slots.size) result += slots[rank]
        }
    }
    return result
}

/**
 * Pure Coda 0.1.5 5-tier Aggregate Home section builder:
 * Group 0: plugin listening scenes
 * Group 1: Song shelves (deduping shelves with >=50% overlap against daily or earlier shelves on same platform)
 * Group 2: Playlist/radio shelves (excluding playlists already shown in Featured Row)
 * Group 3: New albums
 * Group 4: Top artists
 */
internal fun buildAggregateHomeSections(
    order: List<MusicProvider>,
    homes: Map<MusicProvider, ProviderHomeData>,
    featuredCoverKeys: Set<String>,
): List<AggregateHomeSection> {
    val all = mutableListOf<AggregateHomeSection>()

    for (provider in order) {
        val data = homes[provider] ?: continue
        val seenPlaylistKeys = HashSet(featuredCoverKeys)

        fun addPlaylistShelf(feed: DiscoveryFeed?, title: String, state: DiscoveryState?, page: PhonePage?, isSceneRadio: Boolean = false, slot: String? = null) {
            if (state == null) return
            val filtered = state.entries.filter { it.searchKey() !in seenPlaylistKeys }
            if (!state.loading && filtered.isEmpty() && state.error == null) return
            filtered.forEach { seenPlaylistKeys += it.searchKey() }
            all += AggregateHomeSection.PlaylistShelf(provider, feed, title, filtered, state.loading, state.error, page, isSceneRadio, slot)
        }

        data.sceneShelf?.let { all += AggregateHomeSection.ListeningScenes(provider, it) }
        val adapter = provider.scriptPlatform()
        if (adapter != null) {
            for (block in data.blocks) {
                // Failures share one retry action on Home, not one placeholder per missing block.
                if (block.state.tracks.isEmpty() && block.state.entries.isEmpty()) continue
                val feed = when (block.slot) {
                    "similar" -> DiscoveryFeed.LikedSuggestions
                    else -> DiscoveryFeed.entries.firstOrNull { it.name.equals(block.slot, true) }
                }
                val page = when (feed) {
                    DiscoveryFeed.LikedSuggestions -> PhonePage.LikedSuggestions
                    DiscoveryFeed.SongSuggestions -> PhonePage.SongSuggestions
                    DiscoveryFeed.Playlists -> PhonePage.Playlists
                    DiscoveryFeed.NewSongs -> PhonePage.NewSongs
                    DiscoveryFeed.Regional -> PhonePage.Regional
                    DiscoveryFeed.Trending -> PhonePage.Trending
                    else -> null
                }
                if (block.state.tracks.isNotEmpty()) {
                    all += AggregateHomeSection.SongShelf(provider, feed, block.title,
                        block.state.tracks, false, null, page, block.slot)
                } else addPlaylistShelf(feed, block.title, block.state.copy(error = null), page,
                    adapter.has("coda.home@1", "getSceneFeed") && block.slot == "radios", block.slot)
            }
            if (data.albums.entries.isNotEmpty()) all += AggregateHomeSection.AlbumShelf(provider, data.albums.entries, false, false)
            if (data.artists.entries.isNotEmpty()) all += AggregateHomeSection.ArtistShelf(provider, data.artists.entries, false, false)
        }
    }

    return all.sortedWith(compareBy<AggregateHomeSection> { it.group }.thenBy { order.indexOf(it.provider) })
}

internal class AggregateHomeStore(
    private val scope: CoroutineScope,
    private val browsingProviders: () -> List<MusicProvider>,
    private val accountId: (MusicProvider) -> String?,
    private val generation: (MusicProvider) -> Int,
    private val currentTrack: () -> Track?,
    private val likedLibrary: suspend (MusicProvider) -> LikedLibrary?,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val ttlMs: Long = 900_000L,
    private val ready: () -> Boolean = { true },
    sceneCache: HomeSceneCache? = null,
    private val fetchScenes: (ScriptPlatformAdapter) -> List<ListeningScene> = { ScriptDiscovery(it).listeningScenes() },
) {
    val homes = mutableStateMapOf<MusicProvider, ProviderHomeData>()
    private val gates = mutableMapOf<MusicProvider, AggregateRequestGate>()
    private val running = mutableMapOf<MusicProvider, HomeLoad>()
    private val scheduler = HomeRequestScheduler()
    private val scenes = HomeSceneRequests(scope, clock, ttlMs, sceneCache, scheduler)
    // Selection belongs to the provider and lives independently of home refreshes.
    private val selected = mutableStateMapOf<MusicProvider, Pair<HomeRegion, DiscoveryState>>()
    private val regionGates = mutableMapOf<MusicProvider, AggregateRequestGate>()

    fun regionFor(provider: MusicProvider) = selected[provider]?.first ?: HomeRegion.All
    fun regionFeed(provider: MusicProvider) = aggregateRegionFeed(regionFor(provider))

    private val dislikeGate = AggregateRequestGate()
    var loadingProviders by mutableStateOf<Set<MusicProvider>>(emptySet())
        private set

    val isLoading: Boolean get() = loadingProviders.isNotEmpty() || homes.values.any { it.sceneShelf?.refreshing == true }

    fun dataFor(provider: MusicProvider): ProviderHomeData? = homes[provider]

    fun feedFor(provider: MusicProvider, feed: DiscoveryFeed): DiscoveryState =
        (if (feed == DiscoveryFeed.RegionalSelection) selected[provider]?.second else homes[provider]?.feeds?.get(feed))
            ?: DiscoveryState(
            loading = provider in loadingProviders,
            error = if (homes[provider]?.primaryFailed == true) "加载失败" else null,
        )

    fun songBlock(provider: MusicProvider, slot: String?) =
        homes[provider]?.blocks?.firstOrNull { it.slot == slot }

    fun songsFor(provider: MusicProvider, slot: String?) = songBlock(provider, slot)?.state
        ?: DiscoveryState(loading = provider in loadingProviders,
            error = if (homes[provider]?.primaryFailed == true) "加载失败" else null)

    fun dailyFor(provider: MusicProvider): DiscoveryState =
        homes[provider]?.daily ?: DiscoveryState()

    fun loadAll(force: Boolean = false) {
        if (!ready()) return
        val active = browsingProviders()
        val activeSet = active.toSet()

        // Prune removed/disabled/switched providers
        for (p in homes.keys.toList()) {
            val data = homes[p] ?: continue
            if (p !in activeSet || data.accountId != accountId(p) || data.generation != generation(p) ||
                data.scriptRevision != PluginHub.revision(p)) {
                regionGates.remove(p)?.cancel()
                selected.remove(p)
                gates.remove(p)?.cancel()
                running.remove(p)
                scenes.cancel(p)
                homes.remove(p)
                loadingProviders = loadingProviders - p
            }
        }

        for (provider in active) {
            loadProvider(provider, force)
            refreshScenes(provider, force)
        }
    }

    fun serviceChanged(provider: MusicProvider, revision: ServiceRevision) {
        val old = homes[provider] ?: return
        if (old.scriptRevision != revision.previous || old.accountId != accountId(provider) ||
            old.generation != generation(provider)) return
        val rest = running.remove(provider) ?: old.unfinished
        gates.remove(provider)?.cancel()
        scenes.cancel(provider)
        loadingProviders = loadingProviders - provider
        regionGates.remove(provider)?.cancel()
        selected[provider]?.takeIf { it.second.loading }?.let { selected.remove(provider) }
        val pending = old.afterServiceEdit(revision, rest)
        homes[provider] = pending
        // A second edit can overtake this observer. Advance the display snapshot in
        // order, but start network work only with the most recent live adapter.
        if (PluginHub.revision(provider) != revision.current || !ready() || provider !in browsingProviders()) return
        if (pending.sceneShelf?.let { !it.blocked && it.attemptedAt == null } == true)
            refreshScenes(provider, force = false)
        if (pending.unfinished != null) loadProvider(provider, force = false, retry = true)
    }

    fun retryScenes(provider: MusicProvider) {
        if (ready() && provider in browsingProviders() && homes[provider]?.sceneShelf?.mayRetry == true)
            refreshScenes(provider, force = true)
    }

    private fun refreshScenes(provider: MusicProvider, force: Boolean) {
        val home = homes[provider] ?: return
        if (home.sceneShelf == null) return
        val adapter = provider.scriptPlatform() ?: return
        fun current() = home.accountId == accountId(provider) && home.generation == generation(provider) &&
            home.scriptRevision == PluginHub.revision(provider)
        if (!current()) return
        scenes.load(home, force, ::current, publish = { shelf ->
            homes[provider]?.let { homes[provider] = it.copy(sceneShelf = shelf) }
        }, request = { fetchScenes(adapter) })
    }

    fun retryFailed(target: MusicProvider? = null) {
        if (!ready()) return
        for (provider in browsingProviders()) {
            if (target != null && provider != target) continue
            val data = homes[provider] ?: continue
            if (data.feedFailed || data.interrupted) loadProvider(provider, force = false, retry = true)
        }
    }

    fun invalidate(provider: MusicProvider? = null) {
        scenes.cancel(provider)
        if (provider == null) {
            gates.values.forEach(AggregateRequestGate::cancel)
            gates.clear()
            running.clear()
            regionGates.values.forEach(AggregateRequestGate::cancel)
            regionGates.clear()
            selected.clear()
            homes.clear()
            loadingProviders = emptySet()
        } else {
            regionGates.remove(provider)?.cancel()
            selected.remove(provider)
            gates[provider]?.cancel()
            running.remove(provider)
            homes.remove(provider)
            loadingProviders = loadingProviders - provider
        }
        dislikeGate.cancel()
    }

    fun loadRegion(provider: MusicProvider, region: HomeRegion) {
        val existing = homes[provider] ?: return
        val uid = existing.accountId
        val gen = existing.generation
        val regionGate = regionGates.getOrPut(provider) { AggregateRequestGate() }
        if (region == HomeRegion.All) {
            regionGate.cancel()
            selected.remove(provider)
            if (existing.feeds[DiscoveryFeed.Regional]?.error != null || existing.primaryFailed) retryFailed(provider)
            return
        }
        val cached = selected[provider]?.takeIf { it.first == region }?.second ?: DiscoveryState()
        if (cached.awaitingLogin || cached.loading && regionGate.job?.isActive == true) return
        selected[provider] = region to cached.copy(loading = true, error = null)
        regionGate.begin(scope) { token ->
            fun current() = regionGate.isCurrent(token) && accountId(provider) == uid && generation(provider) == gen &&
                PluginHub.revision(provider) == existing.scriptRevision
            try {
                val result = homeRequest {
                    scheduler.request { ScriptDiscovery(provider.requirePlatform()).regional(region.id) }
                }
                if (current()) selected[provider] = region to result.getOrElse {
                    if (it.guestLoginRequired(uid)) cached.copy(error = null, awaitingLogin = true)
                    else cached.copy(error = "加载失败")
                }
            } catch (cancelled: CancellationException) {
                if (current()) selected[provider] = region to cached
                throw cancelled
            }
        }
    }

    fun dislikeDaily(provider: MusicProvider, track: Track) {
        if (!PluginHub.supports(provider, "recommendations@1", "dislikeSong")) return
        val existing = homes[provider] ?: return
        val uid = existing.accountId ?: return
        val gen = existing.generation
        dislikeGate.begin(scope) { token ->
            runRequest { withContext(Dispatchers.IO) {
                ScriptDiscovery(provider.requirePlatform()).dislike(track, true) ?: track
            } }
                .onSuccess { replacement ->
                    if (!dislikeGate.isCurrent(token) || accountId(provider) != uid || generation(provider) != gen) return@onSuccess
                    val latest = homes[provider] ?: return@onSuccess
                    val updated = latest.daily.tracks.map { if (it.id == track.id) replacement else it }.distinctBy(Track::id)
                    homes[provider] = latest.copy(daily = latest.daily.copy(tracks = updated))
                }
        }
    }

    private fun loadProvider(provider: MusicProvider, force: Boolean, retry: Boolean = false) {
        val uid = accountId(provider)
        val gen = generation(provider)
        val adapter = provider.scriptPlatform() ?: return
        val existing = homes[provider]?.takeIf { it.scriptRevision == adapter.revision }
        val now = clock()
        if (!force && !retry && existing != null && !existing.interrupted &&
            existing.accountId == uid &&
            existing.generation == gen &&
            (if (existing.feedFailed) now - existing.attemptedAt < 30_000L
            else existing.loadedAt > 0 && now - existing.loadedAt < ttlMs)
        ) {
            return
        }
        val gate = gates.getOrPut(provider) { AggregateRequestGate() }
        val sameFlight = existing != null && existing.accountId == uid && existing.generation == gen
        if (gate.job?.isActive == true && sameFlight) return
        if (retry && !sameFlight) return
        val failedOnly = !force && sameFlight && existing?.feedFailed == true && (retry || now - existing.loadedAt < ttlMs)

        // Ensure baseline entry exists immediately so UI can render skeletons in platform order.
        val signedIn = uid != null
        val initial = existing?.takeIf { it.accountId == uid && it.generation == gen } ?: ProviderHomeData(
            provider = provider,
            accountId = uid,
            generation = gen,
            scriptRevision = adapter.revision,
            sceneShelf = if (adapter.supportsScenes()) HomeScenes() else null,
            daily = if (signedIn && provider.supportsDailySongs()) {
                DiscoveryState(loading = true)
            } else DiscoveryState(),
            radars = DiscoveryState(loading = signedIn && adapter.has("coda.browse@1", "getRadarPlaylists")),
        )
        val load = initial.unfinished?.takeIf { !force && sameFlight }
            ?: HomeLoad(force, failedOnly, if (failedOnly) initial.feeds[DiscoveryFeed.SongSuggestions]?.seed else currentTrack())
        homes[provider] = if (initial.interrupted) initial.copy(unfinished = null) else initial
        loadingProviders = loadingProviders + provider
        running[provider] = load
        gate.begin(scope) { token ->
            val started = System.nanoTime()
            val manifest = provider.pluginManifest()
            val trace = CodaLogger.child()
            fun current() = gate.isCurrent(token) && accountId(provider) == uid && generation(provider) == gen &&
                PluginHub.revision(provider) == adapter.revision
            var remaining: HomeLoad? = load
            var outcome = PluginOutcome.Cancelled
            try {
                withContext(CodaLogger.context(trace)) {
                    val discovery = ScriptDiscovery(adapter)
                    load.run(::current, fetch = { stage ->
                        val data = homes.getValue(provider)
                        when (stage) {
                            HomeStage.Primary -> scheduler.request { discovery.home(data, load.force, load.failedOnly) }
                            HomeStage.Playlists -> scheduler.request { discovery.playlists(data, load.failedOnly) }
                            HomeStage.Songs -> discovery.fillSongs(data, HomeRegion.All.id, scheduler)
                            HomeStage.Likes -> if (signedIn && discovery.hasLikedSuggestions &&
                                (!load.failedOnly || data.feeds[DiscoveryFeed.LikedSuggestions]?.error != null)) {
                                val likes = homeRequest { likedLibrary(provider) }.getOrNull()
                                if (!current()) throw CancellationException("Home changed")
                                scheduler.request { discovery.suggestFromLikes(data, likes) }
                            } else data
                            else -> scheduler.request { discovery.extra(stage, data, load) }
                        }
                    }, publish = { stage, updated, next ->
                        // Scenes and daily dislikes can settle independently during any slow stage.
                        val live = homes.getValue(provider)
                        val daily = if (stage == HomeStage.Daily) updated.daily else live.daily
                        if (updated !== live) homes[provider] = updated.copy(sceneShelf = live.sceneShelf, daily = daily)
                        remaining = next
                        if (next == null) running.remove(provider) else running[provider] = next
                    })
                    if (!current()) return@withContext
                    // Retrying one slot must not extend the lifetime of unrelated cached content.
                    val finished = clock()
                    val completed = homes.getValue(provider).copy(
                        loadedAt = if (load.failedOnly) initial.loadedAt else finished, attemptedAt = finished,
                    )
                    homes[provider] = completed
                    outcome = completed.outcome
                }
            } catch (cancelled: CancellationException) {
                outcome = PluginOutcome.Cancelled
                if (current()) {
                    // A plugin can cancel independently of the store. Keep completed stages and
                    // permit a later visit or explicit retry to continue without replaying them.
                    val published = homes.getValue(provider)
                    homes[provider] = published.copy(unfinished = remaining, daily = published.daily.copy(loading = false),
                        radars = published.radars.copy(loading = false))
                }
                throw cancelled
            } catch (error: Exception) {
                if (!current()) return@begin
                val data = homes[provider] ?: initial
                val failed = data.copy(primaryFailed = true, primaryCode = error.homeCode, attemptedAt = clock(),
                    daily = data.daily.copy(loading = false), radars = data.radars.copy(loading = false))
                homes[provider] = failed
                outcome = failed.outcome
            } finally {
                pluginResult(manifest, PluginStage.Home, started = started, trace = trace, outcome = outcome)
                if (gate.isCurrent(token)) {
                    running.remove(provider)
                    loadingProviders = loadingProviders - provider
                }
            }
        }
    }
}
