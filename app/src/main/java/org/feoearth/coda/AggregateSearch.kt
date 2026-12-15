// SPDX-License-Identifier: AGPL-3.0-or-later
// Ranking and publication rules adapted from Coda v0.1.5 AggregateSearch.swift.
package org.feoearth.coda

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

internal data class CatalogSearchResult(
    val data: CatalogResults? = null, val error: String? = null, val loadingMore: Boolean = false,
    val failed: Set<MusicProvider> = emptySet(),
    val awaitingLogin: Set<MusicProvider> = emptySet(),
    val songVersions: Map<String, List<Track>> = emptyMap(),
    val collectionVersions: Map<String, List<CatalogEntry>> = emptyMap(),
) {
    val loading get() = data == null && error == null
}

internal val SearchMemberships = setOf("黑胶SVIP", "黑胶VIP", "音乐包", "超级会员", "豪华绿钻", "绿钻", "汽水 VIP")

internal fun CatalogEntry.searchKey() = "${provider.name}:${remoteKey ?: id}"

internal class SearchGroups<T>(
    private val providers: List<MusicProvider>,
    private val identity: (T) -> SearchIdentity?,
    private val prefers: (T) -> Boolean,
    private val mergeWithinProvider: Boolean = false,
) {
    data class Hit<T>(val provider: MusicProvider, val item: T, val rank: Int)
    private data class Group<T>(val hits: MutableList<Hit<T>>, val identity: SearchIdentity?, var shown: Hit<T>)
    private val groups = mutableListOf<Group<T>>()
    private val buckets = mutableMapOf<String, MutableList<Int>>()
    val results get() = groups.map { group ->
        val hits = group.hits.sortedWith(compareBy<Hit<T>> { providers.indexOf(it.provider) }.thenBy { it.rank })
        group.shown.item to (listOf(group.shown) + hits.filter { it !== group.shown }).map { it.item }
    }

    fun append(hits: List<Hit<T>>) {
        val fresh = mutableListOf<Group<T>>()
        val freshBuckets = mutableMapOf<String, MutableList<Int>>()
        for (hit in hits.sortedWith(compareBy<Hit<T>> { it.rank }.thenBy { providers.indexOf(it.provider) })) {
            val key = identity(hit.item)
            fun find(from: List<Group<T>>, index: Map<String, List<Int>>) = key?.let {
                it.buckets.flatMap { bucket -> index[bucket].orEmpty() }.distinct().sorted()
                    .firstOrNull { position -> from[position].identity?.matches(it) == true }
                    ?.let(from::get)?.takeIf { group -> mergeWithinProvider || group.hits.none { item -> item.provider == hit.provider } }
            }
            val existing = find(groups, buckets) ?: find(fresh, freshBuckets)
            if (existing != null) existing.hits += hit else {
                key?.buckets?.forEach { freshBuckets.getOrPut(it, ::mutableListOf).add(fresh.size) }
                fresh += Group(mutableListOf(hit), key, hit)
            }
        }
        fresh.sortByDescending { group ->
            group.hits.groupBy { it.provider }.values.sumOf { versions -> 1.0 / (10 + versions.minOf { it.rank }) }
        }
        for (group in fresh) {
            val order = group.hits.sortedWith(compareBy<Hit<T>> { providers.indexOf(it.provider) }.thenBy { it.rank })
            group.shown = order.firstOrNull { prefers(it.item) } ?: order.first()
            group.identity?.buckets?.forEach { buckets.getOrPut(it, ::mutableListOf).add(groups.size) }
            groups += group
        }
    }
}

internal class AggregateSearch(
    private val scope: CoroutineScope,
    private val order: () -> List<MusicProvider>,
    private val playable: (Track) -> Boolean = { it.fee == 0 },
    private val fetch: suspend (MusicProvider, String, CatalogKind, Int?) -> CatalogResults = ::fetchSearchPage,
    private val grace: Long = 2500,
    private val metadata: CollectionMetadata? = null,
    private val publishVersions: (Track, List<Track>) -> Unit = { track, versions -> playbackVersions.remember(track, versions, aggregate = true) },
) {
    private data class Request(val keyword: String, val order: List<MusicProvider>, val source: MusicProvider?) {
        val providers: List<MusicProvider> get() = source?.let(::listOf) ?: order
    }

    private inner class Session(key: Request) {
        val token = Job(scope.coroutineContext[Job])
        val results = mutableStateMapOf<CatalogKind, CatalogSearchResult>()
        val feeds = CatalogKind.entries.associateWith { Feed(key, it, token, results) }
        val cards = listOf(CatalogKind.Playlists, CatalogKind.Albums).associateWith { kind ->
            derivedStateOf {
                val result = results[kind]
                val data = result?.data
                if (metadata == null || result == null || data == null) result else {
                    result.copy(data = data.copy(entries = metadata.resolveAll(data.entries)),
                        collectionVersions = result.collectionVersions.mapValues { metadata.resolveAll(it.value) })
                }
            }
        }
    }

    private var query by mutableStateOf<Pair<String, List<MusicProvider>>?>(null)
    private val sessions = mutableStateMapOf<MusicProvider?, Session>()
    var provider by mutableStateOf<MusicProvider?>(null)
        private set

    fun select(source: MusicProvider?) { provider = source }

    fun serviceChanged(provider: MusicProvider) {
        sessions.values.forEach { session -> session.feeds.values.forEach { it.serviceChanged(provider) } }
    }

    fun clear() {
        sessions.values.forEach { it.token.cancel() }
        sessions.clear()
        query = null
    }

    private fun target(raw: String) = raw.trim() to order()

    fun result(raw: String, kind: CatalogKind, source: MusicProvider? = provider): CatalogSearchResult =
        if (query == target(raw)) sessions[source]?.let { it.cards[kind]?.value ?: it.results[kind] }
            ?: CatalogSearchResult() else CatalogSearchResult()

    fun search(raw: String, kind: CatalogKind?, source: MusicProvider? = provider, submitted: Boolean = true) {
        val next = target(raw)
        if (next.first.isEmpty()) return
        if (query != next) {
            clear()
            query = next
        }
        val active = sessions.getOrPut(source) { Session(Request(next.first, next.second, source)) }
        val action = if (submitted) RuntimeOperation() else null
        for (category in kind?.let(::listOf) ?: CatalogKind.entries) active.feeds.getValue(category).initial(action)
    }

    fun more(raw: String, kind: CatalogKind, retry: Boolean = false, source: MusicProvider? = provider) {
        if (target(raw) == query) sessions[source]?.feeds?.get(kind)?.load(retry)
    }

    fun invalidate(raw: String) {
        if (query != null && query != target(raw)) clear()
    }

    val platforms: List<MusicProvider> get() = order()
    val pageMatches = PlatformPageMatches()

    suspend fun versions(track: Track, providers: List<MusicProvider> = order()): List<Track> {
        if (!track.canMatchPlaybackSource()) return emptyList()
        return lookup(track.playbackProvider, PlaybackIdentity.queries(track), CatalogKind.Songs, providers) { result ->
            result.tracks.filter { PlaybackIdentity.matches(track, it) }.sortedBy { it.fee != 0 }.firstOrNull()
        }.also { playbackVersions.remember(track, it) }
    }

    suspend fun versions(entry: CatalogEntry, providers: List<MusicProvider> = order()): List<CatalogEntry> {
        val identity = SearchIdentity.collection(entry) ?: return emptyList()
        val keyword = if (entry.kind == CatalogKind.Albums) "${entry.title} ${entry.subtitle}".trim() else entry.title
        val bare = if (entry.kind == CatalogKind.Artists)
            entry.title.substringBefore('(').substringBefore('（').substringBefore('[').substringBefore('【').trim()
            else entry.title
        return lookup(entry.provider, listOf(keyword, bare).filter(String::isNotBlank).distinct(), entry.kind, providers) { result ->
            val matching = result.entries.map { metadata?.resolve(it) ?: it }.filter { SearchIdentity.collection(it)?.matches(identity) == true }
            matching.firstOrNull { it.artwork != null } ?: matching.firstOrNull()
        }
    }

    private suspend fun <T> lookup(origin: MusicProvider?, queries: List<String>, kind: CatalogKind,
        providers: List<MusicProvider> = order(), select: (CatalogResults) -> T?): List<T> =
        coroutineScope {
            val attempts = providers.filter { it != origin }.map { platform ->
                async {
                    try {
                        Result.success(queries.firstNotNullOfOrNull { query -> select(fetch(platform, query, kind, null)) })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
            }.awaitAll()
            if (attempts.isNotEmpty() && attempts.all { it.isFailure }) throw requireNotNull(attempts.first().exceptionOrNull())
            attempts.mapNotNull { it.getOrNull() }
        }

    private inner class Feed(
        val key: Request, val kind: CatalogKind, val token: Job, val results: MutableMap<CatalogKind, CatalogSearchResult>,
    ) {
        private val songs = SearchGroups<Track>(key.providers,
            { if (key.source == null) SearchIdentity.song(it) else null }, playable, mergeWithinProvider = true)
        private val cards = SearchGroups<CatalogEntry>(key.providers,
            { if (key.source == null) SearchIdentity.collection(it) else null }, { it.artwork != null })
        private val sources = key.providers.associateWith { SearchSource() }
        private val pendingSongs = mutableListOf<SearchGroups.Hit<Track>>()
        private val pendingCards = mutableListOf<SearchGroups.Hit<CatalogEntry>>()
        private var batchTimer: Job? = null
        private var graceExpired = false
        private var batch = false
        private var page = 0
        private var loaded = false
        private val work = CoroutineScope(scope.coroutineContext + token)

        private val retries = mutableSetOf<MusicProvider>()

        fun serviceChanged(provider: MusicProvider) {
            val source = sources[provider] ?: return
            if (!source.serviceFailure && !source.running) return
            retries += provider
            retryServices()
        }

        private fun retryServices() {
            if (batch || retries.isEmpty()) return
            val ready = retries.filterTo(mutableSetOf()) { sources[it]?.running == false }
            if (ready.isEmpty()) return
            retries.removeAll(ready)
            load(retry = true, action = null, targets = ready)
        }

        fun initial(action: RuntimeOperation?) {
            if (!loaded) load(retry = sources.values.any { it.failed }, action = action)
            else if (action != null && sources.values.any { it.needsAccess })
                load(retry = true, action = action, permissionsOnly = true)
        }

        fun load(retry: Boolean, action: RuntimeOperation? = if (retry) RuntimeOperation() else null,
            permissionsOnly: Boolean = false, targets: Set<MusicProvider>? = null) {
            if (batch) return
            val eligible = sources.filterKeys { targets == null || it in targets }.filterValues {
                !it.running && if (retry) it.failed && (!permissionsOnly || it.needsAccess) else it.more && !it.failed
            }
            if (eligible.isEmpty()) {
                if (sources.isEmpty()) results[kind] = CatalogSearchResult(CatalogResults())
                return
            }
            batch = true
            graceExpired = false
            for (source in eligible.values) { source.failed = false; source.serviceFailure = false; source.needsAccess = false; source.running = true }
            batchTimer?.cancel()
            batchTimer = work.launch {
                delay(grace)
                graceExpired = true
                flushWhenReady()
            }
            // Only the submitted query and explicit retries may ask. Scrolling, version matching
            // and suggestions run without an interactive operation.
            for ((provider, source) in eligible) work.launch(RuntimeAccess.operation.asContextElement(action)) {
                val account = PluginHub.accountId(provider)
                try {
                    val response = pluginAction(provider.pluginManifest(), PluginStage.Search, guest = account == null) {
                        fetch(provider, key.keyword, kind, source.offset)
                    }
                    if (token.isActive && provider !in retries) receive(provider, source, response)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error.guestLoginRequired(account)) {
                        source.awaitingLogin = true
                        source.more = false
                    } else {
                        source.failed = true
                        source.serviceFailure = error.homeCode.homeRecovery() == SettingsPage.PluginService
                        source.needsAccess = action == null && error is PluginFailure && error.code == "permission-denied"
                    }
                } finally {
                    source.running = false
                    if (provider in retries) source.failed = true
                    if (token.isActive) {
                        if (sources.values.none { it.running }) batchTimer?.cancel()
                        flushWhenReady()
                    }
                }
            }
            if (token.isActive && batch) {
                if (loaded) publish(loading = true) else results.remove(kind)
            }
        }

        private fun receive(provider: MusicProvider, source: SearchSource, response: CatalogResults) {
            loaded = true
            val tracks = response.tracks.filter { source.seen.add(it.id) }
            val entries = response.entries.filter { source.seen.add(it.searchKey()) }
            pendingSongs += tracks.mapIndexed { i, item -> SearchGroups.Hit(provider, item, source.rank + i) }
            pendingCards += entries.mapIndexed { i, item -> SearchGroups.Hit(provider, item, source.rank + i) }
            source.rank += response.tracks.size + response.entries.size
            source.more = response.nextOffset?.let { it != source.offset && source.cursors.add(it) } == true
            source.offset = response.nextOffset
        }

        private fun flushWhenReady() {
            if (batch && sources.values.any { it.running } && (!graceExpired || !loaded)) return
            batchTimer?.cancel()
            batch = false
            songs.append(pendingSongs)
            cards.append(pendingCards)
            pendingSongs.clear()
            pendingCards.clear()
            page++
            publish()
            retryServices()
        }

        private fun publish(loading: Boolean = false) {
            val songRows = songs.results
            val cardRows = cards.results
            if (key.source == null) songRows.filter { it.second.size > 1 }.forEach { (track, versions) ->
                publishVersions(track, versions)
            }
            val failed = sources.filterValues { it.failed }.keys
            val pending = sources.filterValues { it.awaitingLogin }.keys
            val next = page.takeIf { sources.values.any { it.more && !it.failed && !it.running } }
            val data = CatalogResults(songRows.map { it.first }, cardRows.map { it.first }, next)
            results[kind] = CatalogSearchResult(data.takeIf { loaded || pending.size == sources.size },
                error = "搜索失败，请重试".takeIf { !loaded && failed.isNotEmpty() },
                loadingMore = loading, failed = failed, awaitingLogin = pending,
                songVersions = songRows.associate { (song, versions) -> song.id to versions },
                collectionVersions = cardRows.associate { (entry, versions) -> entry.searchKey() to versions })
        }
    }

    private class SearchSource {
        var offset: Int? = null
        var rank = 0
        var more = true
        var running = false
        var failed = false
        var awaitingLogin = false
        var needsAccess = false
        var serviceFailure = false
        val cursors = mutableSetOf<Int>()
        val seen = mutableSetOf<String>()
    }
}

internal suspend fun fetchSearchPage(provider: MusicProvider, keyword: String, kind: CatalogKind, offset: Int?) =
    runInterruptible(Dispatchers.IO) {
        provider.requirePlatform().search(keyword, kind, if (kind == CatalogKind.Songs) 30 else 20, offset ?: 0)
    }
