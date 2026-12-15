// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 0.1.5 AggregateExplore.swift.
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
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ExploreCategorySource(
    val provider: MusicProvider,
    val key: String,
)

internal data class ExploreCategorySpec(
    val title: String,
    val sources: List<ExploreCategorySource>,
)

internal data class AggregateExploreCategoryState(
    val entries: List<CatalogEntry> = emptyList(),
    val loading: Boolean = false,
    val error: Boolean = false,
    val hasMore: Boolean = false,
    val loadedAt: Long = 0L,
    val providersKey: List<MusicProvider> = emptyList(),
    val awaitingLogin: Set<MusicProvider> = emptySet(),
)

/**
 * Round-robin interleaves lists of [CatalogEntry] preserving each platform's relative order
 * and deduplicating by `searchKey()`.
 */
internal fun interleaveCatalogEntries(lists: List<List<CatalogEntry>>): List<CatalogEntry> {
    val maxCount = lists.maxOfOrNull { it.size } ?: 0
    if (maxCount == 0) return emptyList()
    val out = ArrayList<CatalogEntry>()
    val seen = HashSet<String>()
    for (rank in 0 until maxCount) {
        for (list in lists) {
            if (rank >= list.size) continue
            val entry = list[rank]
            if (seen.add(entry.searchKey())) out += entry
        }
    }
    return out
}

internal object ExploreCategoryCatalog {
    private val aliases = mapOf(
        "国语" to "华语",
        "电音" to "电子",
        "嘻哈" to "说唱",
        "动漫" to "ACG",
        "老歌" to "怀旧",
        "官方歌单" to "官方",
    )

    fun normalizeTitle(raw: String): String = aliases[raw.trim()] ?: raw.trim()

    fun categoriesFor(
        providers: List<MusicProvider>,
        shelves: Map<MusicProvider, List<ScriptShelf>> = emptyMap(),
    ): List<ExploreCategorySpec> {
        if (providers.isEmpty()) return emptyList()
        val orderMap = providers.withIndex().associate { (i, p) -> p to i }
        val byTitle = LinkedHashMap<String, MutableList<ExploreCategorySource>>()

        fun add(title: String, provider: MusicProvider, key: String) {
            if (provider !in orderMap) return
            val canonical = normalizeTitle(title)
            val list = byTitle.getOrPut(canonical, ::mutableListOf)
            if (list.none { it.provider == provider }) {
                list += ExploreCategorySource(provider, key)
            }
        }

        // 1. Recommended playlists across all enabled platforms that support explore playlists.
        for (p in providers) {
            val script = p.scriptPlatform()
            if (script != null) {
                for (shelf in shelves[p] ?: ScriptDiscovery(script).shelves(false)) add(shelf.title, p, shelf.key)
            }
        }
        return byTitle.map { (title, sources) ->
            ExploreCategorySpec(
                title = title,
                sources = sources.sortedBy { orderMap[it.provider] ?: Int.MAX_VALUE },
            )
        }
    }
}

internal suspend fun fetchProviderCharts(provider: MusicProvider) = provider.requirePlatform().charts()

internal class AggregateExploreStore(
    private val scope: CoroutineScope,
    private val browsingProviders: () -> List<MusicProvider>,
    private val fetchCharts: suspend (MusicProvider) -> List<CatalogEntry> = ::fetchProviderCharts,
    private val fetchCategoryPage: suspend (MusicProvider, String, String?) -> CatalogPage,
    private val accountId: (MusicProvider) -> String? = { null },
    private val generation: (MusicProvider) -> Int = { 0 },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Identity(val account: String?, val generation: Int, val revision: String)
    private fun identity(provider: MusicProvider) = Identity(accountId(provider), generation(provider), PluginHub.revision(provider))

    private data class ChartEntryState(
        val owner: Identity,
        val entries: List<CatalogEntry> = emptyList(),
        val error: Boolean = false,
        val awaitingLogin: Boolean = false,
        val loadedAt: Long = 0L,
        val failureCode: String? = null,
    )

    private val chartStates = mutableStateMapOf<MusicProvider, ChartEntryState>()
    private val chartGates = mutableMapOf<MusicProvider, AggregateRequestGate>()
    private fun charts(provider: MusicProvider) = chartStates[provider]?.takeIf { it.owner == identity(provider) }
    var loadingChartsProviders by mutableStateOf<Set<MusicProvider>>(emptySet())
        private set

    // A single-platform detail page and the aggregate shelf can have the
    // same label. The source IDs and plugin shelf keys must also match.
    private class Category(val owners: Map<MusicProvider, Identity>) {
        val gate = AggregateRequestGate()
        val cursors = mutableMapOf<MusicProvider, String?>()
        val done = mutableSetOf<MusicProvider>()
        var failed = emptySet<MusicProvider>()
        var state by mutableStateOf(AggregateExploreCategoryState())
    }
    private val categories = mutableStateMapOf<ExploreCategorySpec, Category>()
    // A category detail and the aggregate shelf may share a provider's guest-only restriction.
    private val restrictedSources = mutableStateMapOf<ExploreCategorySource, Identity>()
    val categoriesAwaitingLogin: Boolean get() = restrictedSources.any { (source, owner) ->
        source.provider in activeProviders && identity(source.provider) == owner
    }
    private fun owners(spec: ExploreCategorySpec) = spec.sources.associate { it.provider to identity(it.provider) }

    val activeProviders: List<MusicProvider>
        get() = browsingProviders()

    val chartsLoading: Boolean
        get() = loadingChartsProviders.isNotEmpty()

    val chartsError: Boolean
        get() {
            val supporting = activeProviders.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }
            return supporting.any { chartsFailed(it) } && interleavedCharts.isEmpty()
        }

    fun chartsFor(provider: MusicProvider): List<CatalogEntry> = charts(provider)?.entries.orEmpty()
    fun chartsAwaitingLogin(provider: MusicProvider? = null): Boolean =
        if (provider != null) charts(provider)?.awaitingLogin == true
        else activeProviders.any { charts(it)?.awaitingLogin == true }

    fun chartRecovery(provider: MusicProvider) = charts(provider)?.takeIf { it.error }?.let { it.failureCode.homeRecovery() }
    fun chartsFailed(provider: MusicProvider): Boolean = charts(provider)?.error == true

    val interleavedCharts: List<CatalogEntry>
        get() {
            val supporting = activeProviders.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }
            return interleaveCatalogEntries(supporting.map(::chartsFor))
        }

    private val shelfRequests = mutableMapOf<MusicProvider, Pair<Identity, Long>>()
    private val restrictedShelves = mutableStateMapOf<MusicProvider, Identity>()
    val shelvesAwaitingLogin: Boolean get() = activeProviders.any { restrictedShelves[it] == identity(it) }
    private val shelfJobs = mutableMapOf<MusicProvider, Job>()
    var scriptShelves by mutableStateOf<Map<MusicProvider, List<ScriptShelf>>>(emptyMap())
        private set

    fun categories(): List<ExploreCategorySpec> =
        ExploreCategoryCatalog.categoriesFor(activeProviders, scriptShelves)

    fun categoryState(spec: ExploreCategorySpec): AggregateExploreCategoryState =
        categories[spec]?.takeIf { it.owners == owners(spec) }?.state ?: AggregateExploreCategoryState(loading = true)

    fun serviceChanged(provider: MusicProvider, revision: ServiceRevision) {
        val old = chartStates[provider] ?: return
        val owner = identity(provider)
        if (owner.revision != revision.current || old.owner != owner.copy(revision = revision.previous)) return
        val pending = provider in loadingChartsProviders
        chartGates.remove(provider)?.cancel()
        loadingChartsProviders = loadingChartsProviders - provider
        chartStates[provider] = old.copy(owner = owner)
        if (pending || revision.affected && old.error && old.failureCode.homeRecovery() == SettingsPage.PluginService)
            loadCharts(force = true, target = provider)
    }

    fun retryFailedCharts(provider: MusicProvider? = null) {
        loadCharts(force = true, failedOnly = true, target = provider)
    }

    fun loadCharts(force: Boolean = false, failedOnly: Boolean = false, target: MusicProvider? = null) {
        val supporting = activeProviders.filter { MusicPlatformCapabilities.supports(it, PlatformCapability.Charts) }
        val now = clock()
        for (provider in supporting) {
            if (target != null && provider != target) continue
            val owner = identity(provider)
            val existing = charts(provider)
            val gate = chartGates.getOrPut(provider) { AggregateRequestGate() }
            if (existing?.awaitingLogin == true) continue
            if (failedOnly && existing?.error != true) continue
            if (existing != null && (gate.job?.isActive == true || !force &&
                    now - existing.loadedAt < (if (existing.error) 30_000L else 1_800_000L))) continue
            chartStates[provider] = existing ?: ChartEntryState(owner)
            loadingChartsProviders = loadingChartsProviders + provider
            gate.begin(scope) { token ->
                try {
                    val result = homeRequest { pluginAction(provider.pluginManifest(), PluginStage.Home) {
                        withContext(Dispatchers.IO) { fetchCharts(provider) }
                    } }
                    if (!gate.isCurrent(token) || owner != identity(provider)) return@begin
                    val awaitingLogin = result.exceptionOrNull().guestLoginRequired(owner.account)
                    chartStates[provider] = ChartEntryState(owner, awaitingLogin = awaitingLogin,
                        entries = result.getOrElse { existing?.entries.orEmpty() },
                        error = result.isFailure && !awaitingLogin, loadedAt = clock(), failureCode = result.exceptionOrNull().homeCode)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    if (gate.isCurrent(token) && existing == null) chartStates.remove(provider)
                    throw cancelled
                } finally {
                    if (gate.isCurrent(token)) loadingChartsProviders = loadingChartsProviders - provider
                }
            }
        }
    }

    fun loadShelves(force: Boolean = false) {
        for (p in activeProviders) {
            val adapter = p.scriptPlatform() ?: continue
            if (!adapter.has("explore@1", "getShelves")) continue
            val owner = identity(p)
            if (restrictedShelves[p] == owner) continue
            val last = shelfRequests[p]
            if (last?.first != owner) {
                restrictedShelves.remove(p)
                shelfJobs.remove(p)?.cancel()
                scriptShelves = scriptShelves - p
            } else if (shelfJobs[p]?.isActive == true || !force && clock() < last.second) continue
            shelfRequests[p] = owner to (clock() + 30_000L)
            shelfJobs[p] = scope.launch {
                runRequest { pluginAction(p.pluginManifest(), PluginStage.Home) {
                    withContext(Dispatchers.IO) { ScriptDiscovery(adapter).shelves(true) }
                } }
                    .onFailure {
                        if (identity(p) == owner && it.guestLoginRequired(owner.account)) restrictedShelves[p] = owner
                    }
                    .onSuccess { shelves ->
                        if (identity(p) == owner && shelves.isNotEmpty()) {
                            scriptShelves = scriptShelves + (p to shelves)
                            shelfRequests[p] = owner to (clock() + 3_600_000L)
                        }
                    }
            }
        }
    }

    fun loadCategory(spec: ExploreCategorySpec, more: Boolean = false, force: Boolean = false) {
        val stamp = owners(spec)
        val category = categories[spec]?.takeIf { it.owners == stamp } ?: Category(stamp).also {
            categories.put(spec, it)?.gate?.cancel()
        }
        val existing = category.state
        if (category.gate.job?.isActive == true) return
        if (!force && !more && existing.providersKey.isNotEmpty() &&
            clock() - existing.loadedAt < (if (existing.error) 30_000L else 900_000L)) return

        val restart = force || !more
        if (restart) {
            category.cursors.clear()
            category.done.clear()
        }
        val restricted = spec.sources.filter { restrictedSources[it] == stamp[it.provider] }.mapTo(mutableSetOf()) { it.provider }
        val pending = spec.sources.filter {
            it.provider !in restricted && it.provider !in category.done &&
                (restart || category.failed.isEmpty() || it.provider in category.failed)
        }
        if (pending.isEmpty()) {
            if (restricted.size == spec.sources.size) {
                category.state = existing.copy(awaitingLogin = restricted, error = false, hasMore = false)
            }
            return
        }
        category.state = existing.copy(loading = true, error = false)
        category.gate.begin(scope) { token ->
            val results = coroutineScope {
                pending.map { source ->
                    val cursor = category.cursors[source.provider]
                    async(Dispatchers.IO) {
                        source.provider to runRequest {
                            pluginAction(source.provider.pluginManifest(), PluginStage.Home) {
                                fetchCategoryPage(source.provider, source.key, cursor)
                            }
                        }
                    }
                }.awaitAll()
            }
            if (!category.gate.isCurrent(token) || category.owners != owners(spec)) return@begin
            val replaced = mutableSetOf<MusicProvider>()
            val awaitingLogin = restricted.toMutableSet()
            results.forEachIndexed { index, (provider, result) ->
                val owner = stamp.getValue(provider)
                if (result.exceptionOrNull().guestLoginRequired(owner.account)) {
                    restrictedSources[pending[index]] = owner
                    awaitingLogin += provider
                }
            }
            category.failed = results.filter { it.second.isFailure && it.first !in awaitingLogin }.mapTo(mutableSetOf()) { it.first }
            val batch = results.map { (provider, result) ->
                val page = result.getOrNull()
                when {
                    page == null -> if (restart) existing.entries.filter { it.provider == provider } else emptyList()
                    else -> {
                        if (provider !in category.cursors) replaced += provider
                        if (page.next != null && page.entries.isNotEmpty()) category.cursors[provider] = page.next
                        else category.done += provider
                        page.entries
                    }
                }
            }
            val base = if (restart) existing.entries.filter { it.provider in restricted }
                else existing.entries.filterNot { it.provider in replaced }
            val seen = base.mapTo(HashSet(), CatalogEntry::searchKey)
            category.state = AggregateExploreCategoryState(
                entries = base + interleaveCatalogEntries(batch).filter { seen.add(it.searchKey()) },
                error = category.failed.isNotEmpty(),
                awaitingLogin = awaitingLogin,
                hasMore = spec.sources.any { it.provider !in category.done && it.provider !in awaitingLogin },
                loadedAt = clock(),
                providersKey = spec.sources.map(ExploreCategorySource::provider),
            )
        }
    }

    fun invalidate(provider: MusicProvider? = null) {
        if (provider == null) {
            shelfJobs.values.forEach { it.cancel() }
            shelfJobs.clear()
            restrictedSources.clear()
            restrictedShelves.clear()
            shelfRequests.clear()
            scriptShelves = emptyMap()
            chartGates.values.forEach(AggregateRequestGate::cancel)
            chartGates.clear()
            chartStates.clear()
            loadingChartsProviders = emptySet()
            categories.values.forEach { it.gate.cancel() }
            categories.clear()
        } else {
            shelfJobs.remove(provider)?.cancel()
            restrictedSources.keys.filter { it.provider == provider }.forEach { restrictedSources.remove(it) }
            restrictedShelves.remove(provider)
            shelfRequests.remove(provider)
            scriptShelves = scriptShelves - provider
            chartGates[provider]?.cancel()
            chartStates.remove(provider)
            loadingChartsProviders = loadingChartsProviders - provider
            categories.filterValues { provider in it.owners }.keys.forEach {
                categories.remove(it)?.gate?.cancel()
            }
        }
    }
}
