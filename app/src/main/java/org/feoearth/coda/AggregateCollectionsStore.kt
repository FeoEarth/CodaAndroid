// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.5 AggregateCollections.swift.
package org.feoearth.coda

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Cross-platform merged album or artist entry from user collections.
 * [shown] is the lead version (preferring non-blank artwork, then platform priority order).
 */
internal data class CollectedItem(
    val hits: List<CatalogEntry>,
) {
    val id: String = "${hits.first().provider.name}:${hits.first().remoteKey ?: hits.first().id}"
    val shown: CatalogEntry = hits.first()
    val providers: List<MusicProvider> = hits.map(CatalogEntry::provider)

    fun version(of: MusicProvider): CatalogEntry? = hits.firstOrNull { it.provider == of }

    fun displayFor(filter: MusicProvider?): CatalogEntry {
        if (filter == null) return shown
        val exact = version(filter) ?: return shown
        return if (exact.artwork.isNullOrBlank() && !shown.artwork.isNullOrBlank()) {
            exact.copy(artwork = shown.artwork)
        } else {
            exact
        }
    }
}

/**
 * Merges saved albums or artists across enabled platforms following Coda 0.1.5 `CollectedItem.merge`:
 * 1. Round-robin interleaves items by rank across sources ordered by [order].
 * 2. Deduplicates per-provider by `searchKey()`.
 * 3. Merges cross-platform equivalents via [SearchIdentity.collection], comparing only against each
 *    group's first hit (no transitive chaining) and never merging two items from the same provider.
 * 4. Selects lead hit preferring non-blank artwork, then [order].
 */
internal fun mergeCollectedItems(
    sources: List<Pair<MusicProvider, List<CatalogEntry>>>,
    order: List<MusicProvider>,
): List<CollectedItem> {
    val rankOf: (MusicProvider) -> Int = { p -> order.indexOf(p).let { if (it < 0) Int.MAX_VALUE else it } }
    val orderedSources = sources.sortedBy { rankOf(it.first) }
    val maxCount = orderedSources.maxOfOrNull { it.second.size } ?: 0
    if (maxCount == 0) return emptyList()

    data class Group(val hits: MutableList<CatalogEntry>, val identity: SearchIdentity?)

    val groups = mutableListOf<Group>()
    val buckets = mutableMapOf<String, MutableList<Int>>()
    val seenPerProvider = mutableMapOf<MusicProvider, MutableSet<String>>()

    for (rank in 0 until maxCount) {
        for ((provider, entries) in orderedSources) {
            if (rank >= entries.size) continue
            val entry = entries[rank]
            val seen = seenPerProvider.getOrPut(provider, ::mutableSetOf)
            if (!seen.add(entry.searchKey())) continue

            val identity = SearchIdentity.collection(entry)
            val match = identity?.let { id ->
                id.buckets.asSequence()
                    .flatMap { bucket -> buckets[bucket].orEmpty().asSequence() }
                    .distinct()
                    .sorted()
                    .firstOrNull { idx ->
                        val group = groups[idx]
                        group.identity?.matches(id) == true &&
                            group.hits.none { it.provider == provider }
                    }
            }
            if (match != null) {
                groups[match].hits += entry
            } else {
                val idx = groups.size
                identity?.buckets?.forEach { bucket ->
                    buckets.getOrPut(bucket, ::mutableListOf).add(idx)
                }
                groups += Group(mutableListOf(entry), identity)
            }
        }
    }

    return groups.map { group ->
        val sorted = group.hits.sortedBy { rankOf(it.provider) }
        val lead = sorted.firstOrNull { !it.artwork.isNullOrBlank() } ?: sorted.first()
        val ordered = listOf(lead) + sorted.filter { it !== lead }
        CollectedItem(ordered)
    }
}

internal class AggregateCollectionsStore(
    private val scope: CoroutineScope,
    private val providers: () -> List<MusicProvider>,
    private val order: () -> List<MusicProvider>,
    private val accountId: (MusicProvider) -> String?,
    private val generation: (MusicProvider) -> Int,
    private val fetch: suspend (MusicProvider, CatalogKind) -> List<CatalogEntry>,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val ttlMs: Long = 300_000L,
    private val metadata: CollectionMetadata? = null,
) {
    internal data class ProviderLibrary(
        val accountId: String,
        val generation: Int,
        val albums: List<CatalogEntry> = emptyList(),
        val artists: List<CatalogEntry> = emptyList(),
        val error: String? = null,
        val loadedAt: Long = 0L,
    )

    private val libraries = mutableStateMapOf<MusicProvider, ProviderLibrary>()
    private val gates = mutableMapOf<MusicProvider, AggregateRequestGate>()
    private var mergeJob: Job? = null
    private var mergeRevision = 0L

    var albums by mutableStateOf<List<CollectedItem>>(emptyList())
        private set
    var artists by mutableStateOf<List<CollectedItem>>(emptyList())
        private set
    var loadingProviders by mutableStateOf<Set<MusicProvider>>(emptySet())
        private set

    val isLoading: Boolean get() = loadingProviders.isNotEmpty()

    val failures: List<Pair<MusicProvider, String>>
        get() = providers().mapNotNull { p ->
            libraries[p]?.error?.let { p to it }
        }

    fun albumsFor(filter: MusicProvider?): List<CollectedItem> =
        if (filter == null) albums else albums.filter { filter in it.providers }

    fun artistsFor(filter: MusicProvider?): List<CollectedItem> =
        if (filter == null) artists else artists.filter { filter in it.providers }

    fun refresh(force: Boolean = false) {
        val active = providers().filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Collections) }
        val activeSet = active.toSet()

        // Prune disabled or account-switched providers immediately.
        var pruned = false
        for (p in libraries.keys.toList()) {
            val lib = libraries[p] ?: continue
            if (p !in activeSet || lib.accountId != accountId(p) || lib.generation != generation(p)) {
                gates[p]?.cancel()
                libraries.remove(p)
                loadingProviders = loadingProviders - p
                pruned = true
            }
        }
        if (pruned) scheduleRebuild()

        for (provider in active) {
            loadProvider(provider, force)
        }
    }

    fun invalidate(provider: MusicProvider? = null) {
        if (provider == null) {
            gates.values.forEach(AggregateRequestGate::cancel)
            gates.clear()
            libraries.clear()
            loadingProviders = emptySet()
        } else {
            gates[provider]?.cancel()
            libraries.remove(provider)
            loadingProviders = loadingProviders - provider
        }
        scheduleRebuild()
    }

    fun reorder() {
        scheduleRebuild()
    }

    /**
     * Applies a successful album or artist mutation to the loaded aggregate library.
     * An in-flight fetch for the same provider is cancelled so its older snapshot cannot
     * put the saved item back or remove the one just added.
     */
    fun replaceKind(provider: MusicProvider, kind: CatalogKind, entries: List<CatalogEntry>) {
        if (kind != CatalogKind.Albums && kind != CatalogKind.Artists) return
        val current = libraries[provider] ?: return
        val uid = accountId(provider)
        val gen = generation(provider)
        if (current.accountId != uid || current.generation != gen) return
        gates[provider]?.cancel()
        loadingProviders = loadingProviders - provider
        libraries[provider] = when (kind) {
            CatalogKind.Albums -> current.copy(albums = entries, error = null)
            else -> current.copy(artists = entries, error = null)
        }
        scheduleRebuild()
    }

    private fun loadProvider(provider: MusicProvider, force: Boolean) {
        val uid = accountId(provider) ?: return
        val gen = generation(provider)
        val existing = libraries[provider]
        val now = clock()
        if (!force && existing != null &&
            existing.accountId == uid &&
            existing.generation == gen &&
            now - existing.loadedAt < (if (existing.error == null) ttlMs else minOf(30_000L, ttlMs))
        ) {
            return
        }
        val gate = gates.getOrPut(provider) { AggregateRequestGate() }
        val sameFlight = existing?.accountId == uid && existing.generation == gen
        if (gate.job?.isActive == true && !force && sameFlight) return
        // Reserve the owner's slot immediately, so revisiting the tab while
        // the first request is running joins it instead of starting it again.
        libraries[provider] = existing?.copy(error = null) ?: ProviderLibrary(uid, gen)
        loadingProviders = loadingProviders + provider
        gate.begin(scope) { token ->
            try {
                val (albumsResult, artistsResult) = coroutineScope {
                    val albumsTask = async(Dispatchers.IO) { runRequest { fetch(provider, CatalogKind.Albums) } }
                    val artistsTask = async(Dispatchers.IO) { runRequest { fetch(provider, CatalogKind.Artists) } }
                    albumsTask.await() to artistsTask.await()
                }
                if (!gate.isCurrent(token) || accountId(provider) != uid || generation(provider) != gen) return@begin
                val prev = libraries[provider]?.takeIf { it.accountId == uid && it.generation == gen }
                val nextAlbums = albumsResult.getOrNull() ?: prev?.albums.orEmpty()
                val nextArtists = artistsResult.getOrNull() ?: prev?.artists.orEmpty()
                val error = when {
                    albumsResult.isSuccess && artistsResult.isSuccess -> null
                    albumsResult.isFailure -> formatError(albumsResult.exceptionOrNull())
                    else -> formatError(artistsResult.exceptionOrNull())
                }
                libraries[provider] = ProviderLibrary(
                    accountId = uid,
                    generation = gen,
                    albums = nextAlbums,
                    artists = nextArtists,
                    error = error,
                    loadedAt = clock(),
                )
                scheduleRebuild()
            } finally {
                if (gate.isCurrent(token)) loadingProviders = loadingProviders - provider
            }
        }
    }

    private fun formatError(error: Throwable?): String = when {
        error is PluginFailure -> pluginProblem(error)
        else -> "收藏加载失败，请重试"
    }

    fun detailsChanged(entry: CatalogEntry) {
        if (entry.kind == CatalogKind.Albums && libraries[entry.provider]?.albums?.any { it.matches(entry) } == true)
            scheduleRebuild()
    }

    private fun scheduleRebuild() {
        val currentOrder = order()
        val albumSources = libraries.entries.map { (p, lib) ->
            p to (metadata?.resolveAll(lib.albums) ?: lib.albums)
        }
        val artistSources = libraries.entries.map { (p, lib) -> p to lib.artists }
        if (albumSources.all { it.second.isEmpty() } && artistSources.all { it.second.isEmpty() }) {
            mergeJob?.cancel()
            albums = emptyList()
            artists = emptyList()
            return
        }
        val rev = ++mergeRevision
        mergeJob?.cancel()
        mergeJob = scope.launch {
            val (mergedAlbums, mergedArtists) = withContext(Dispatchers.Default) {
                mergeCollectedItems(albumSources, currentOrder) to mergeCollectedItems(artistSources, currentOrder)
            }
            if (rev == mergeRevision) {
                albums = mergedAlbums
                artists = mergedArtists
            }
        }
    }
}
