// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class PlaybackSourceQueryRequest(
    val platforms: Boolean,
    val detail: PlaybackSelection? = null,
    val detailed: Boolean = false,
    val requestQuality: AudioQuality? = null,
    val queryGeneration: Long,
)

internal fun interface PlaybackSourceQueryPort {
    suspend fun query(request: PlaybackSourceQueryRequest): PlaybackSourceQueryResponse?
}

internal data class PlaybackSourceQuerySnapshot(val tree: PlaybackSourceQueryTree? = null)

/** A query scope belongs to one track and one snapshot of plug-ins, accounts and grants. */
internal class PlaybackSourceQueryCoordinator(
    track: Track,
    private val generation: PlaybackSourceGeneration,
    private val queryGeneration: Long,
    private val port: PlaybackSourceQueryPort,
) {
    init { require(track.id == generation.trackId) { "Query generation must belong to its track" } }

    private val lock = Any()
    private val limit = Semaphore(3)
    private var current = PlaybackSourceQuerySnapshot()

    private fun snapshot(): PlaybackSourceQuerySnapshot = synchronized(lock) { current }

    private fun update(
        publish: (PlaybackSourceQuerySnapshot) -> Unit,
        transform: (PlaybackSourceQuerySnapshot) -> PlaybackSourceQuerySnapshot,
    ) {
        synchronized(lock) {
            current = transform(current)
            publish(current)
        }
    }

    suspend fun queryInitial(
        initial: List<PlaybackSourceOption>,
        retained: List<PlaybackSourceOption> = emptyList(),
        publish: (PlaybackSourceQuerySnapshot) -> Unit,
    ): PlaybackSourceQuerySnapshot {
        val inventory = initial.map { row ->
            if (row.isCustomTier() && row.state == PlaybackSourceState.Loading)
                row.copy(state = PlaybackSourceState.Unqueried, error = null) else row
        }
        val seedOptions = retained + inventory
        val platformOrder = seedOptions.mapNotNull(::selectionPlatform).distinct()
        update(publish) {
            PlaybackSourceQuerySnapshot(
                tree = PlaybackSourceQueryTree.seed(generation, seedOptions, platformOrder),
            )
        }
        coroutineScope {
            inventory.filter { it.state == PlaybackSourceState.Loading }.forEach { row ->
                val provider = selectionPlatform(row) ?: return@forEach
                val source = selectionSourceId(row.selection)
                launch {
                    val response = try {
                        limit.withPermit {
                            kotlinx.coroutines.withTimeoutOrNull(16_000) {
                                port.query(PlaybackSourceQueryRequest(false, row.selection, true,
                                    row.requestedQuality, queryGeneration))
                            }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    val replacement = when {
                        response == null -> listOf(row.copy(error = "查询失败，轻点重试", state = PlaybackSourceState.Failed))
                        response.options.isEmpty() -> listOf(row.copy(error = "无匹配的可用音源", state = PlaybackSourceState.NoMatch))
                        else -> response.options
                    }
                    update(publish) { state ->
                        state.copy(tree = state.tree?.mergeRows(generation, source, provider, replacement))
                    }
                }
            }
        }
        return snapshot()
    }

    /** A standalone plug-in may also charge for metadata. This path requires an explicit tap. */
    suspend fun queryClaims(provider: MusicProvider, publish: (PlaybackSourceQuerySnapshot) -> Unit): Boolean {
        val selection = PlaybackSelection.Platform(provider)
        val source = selectionSourceId(selection)
        val claims = limit.withPermit {
            kotlinx.coroutines.withTimeoutOrNull(16_000) {
                port.query(PlaybackSourceQueryRequest(false, selection, detailed = true, queryGeneration = queryGeneration))
            }
        }?.options.orEmpty()
        if (claims.isEmpty()) return false
        update(publish) { state ->
            val tree = state.tree ?: return@update state
            val verified = tree.platform(source, provider)?.rows.orEmpty().map { it.option }
                .filter { it.state == PlaybackSourceState.Available }
            val additions = claims.filter { candidate -> verified.none { it.sameTier(candidate) } }
            state.copy(tree = tree.replacePlatform(generation, source, provider, verified + additions))
        }
        return true
    }

    /** Claim the row before suspending. Repeated taps and a concurrent batch share one claim. */
    suspend fun queryTier(row: PlaybackSourceOption, publish: (PlaybackSourceQuerySnapshot) -> Unit): PlaybackSourceOption? {
        val provider = selectionPlatform(row) ?: return null
        val source = selectionSourceId(row.selection)
        fun replace(state: PlaybackSourceQuerySnapshot, value: PlaybackSourceOption): PlaybackSourceQuerySnapshot {
            val tree = state.tree ?: return state
            val others = tree.platform(source, provider)?.rows.orEmpty()
                .map { it.option }.filterNot(row::sameTier)
            return state.copy(tree = tree.replacePlatform(generation, source, provider, others + value))
        }
        synchronized(lock) {
            val latest = current.tree?.platform(source, provider)?.rows?.firstOrNull { row.sameTier(it.option) }?.option
            if (latest == null || !latest.canQuery || latest != row) return latest
            current = replace(current, row.copy(state = PlaybackSourceState.Loading, error = null))
            publish(current)
        }
        var result = row
        try {
            result = limit.withPermit {
                querySingleTier(row) {
                    val response = port.query(PlaybackSourceQueryRequest(false, row.selection, detailed = false,
                        requestQuality = row.requestedQuality, queryGeneration = queryGeneration))
                        ?: throw TrackUnavailable("未收到音源结果")
                    response.options.firstOrNull { selectionSourceId(it.selection) == source &&
                        selectionPlatform(it) == provider && ((row.selection as? PlaybackSelection.Script)?.token == null ||
                        row.sameTier(it)) }
                }
            }
            return result
        } finally {
            update(publish) { replace(it, result) }
        }
    }

    /** Ask highest first within each platform. A verified recording ends that platform's work. */
    suspend fun queryRemaining(
        excluded: Set<String> = emptySet(), customOnly: Boolean = true,
        playing: () -> PlaybackResourceFacts? = { null },
        publish: (PlaybackSourceQuerySnapshot) -> Unit,
    ) = coroutineScope {
        snapshot().tree?.sources.orEmpty().flatMap { it.platforms }.forEach { group ->
            if (group.sourceId in excluded || customOnly && group.rows.none { it.option.isCustomTier() }) return@forEach
            launch {
                for (initial in group.rows) {
                    val row = snapshot().tree?.platform(group.sourceId, group.platform)?.rows
                        ?.firstOrNull { initial.option.sameTier(it.option) }?.option ?: continue
                    // Decoder evidence can arrive while the sheet or a different platform is loading.
                    val current = playing()
                    if (current?.verifiedQuality != null && !current.preview && row.matchesCurrentPlayback(current)) break
                    val result = if (row.state == PlaybackSourceState.Unqueried) queryTier(row, publish) else row
                    if (result == null || result.stopsDowngrade()) break
                }
            }
        }
    }

}

private fun PlaybackSourceOption.stopsDowngrade() = when (state) {
    PlaybackSourceState.Available -> facts?.verifiedQuality != null && !facts.preview && error == null
    // A declared membership restriction applies only to its tier. A rejected probe stops the source.
    PlaybackSourceState.AuthorizationRequired -> offeredQuality == null
    PlaybackSourceState.Loading, PlaybackSourceState.RateLimited, PlaybackSourceState.Timeout -> true
    else -> false
}

internal fun PlaybackSourceQueryTree.canQueryRemaining(excluded: Set<String> = emptySet(), customOnly: Boolean = true): Boolean =
    sources.any { source ->
        source.id !in excluded && source.platforms.any { group ->
            group.rows.asSequence().map { it.option }.takeWhile { !it.stopsDowngrade() }
                .any { (!customOnly || it.isCustomTier()) && it.state == PlaybackSourceState.Unqueried }
        }
    }

internal fun selectionSourceId(selection: PlaybackSelection): String = when (selection) {
    is PlaybackSelection.Platform -> "${PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX}${selection.provider.name}"
    is PlaybackSelection.Script -> selection.id
}

internal fun selectionPlatform(option: PlaybackSourceOption): MusicProvider? = when (val selection = option.selection) {
    is PlaybackSelection.Platform -> selection.provider
    is PlaybackSelection.Script -> selection.provider ?: option.facts?.platform
}
