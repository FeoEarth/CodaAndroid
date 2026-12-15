// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Job
import java.util.concurrent.atomic.AtomicLong

/** Stable identity for one requested quality row within a source/platform query. */
internal data class PlaybackSourceRowKey(
    val sourceId: String,
    val platform: MusicProvider,
    val requestedQuality: AudioQuality?,
    val token: String? = null,
    val resourceIdentity: String? = null,
)

internal data class PlaybackSourceQueryRow(
    val key: PlaybackSourceRowKey,
    val option: PlaybackSourceOption,
)

/** A platform owns its row states; a failed quality request never becomes a sibling platform. */
internal data class PlaybackSourcePlatformState(
    val sourceId: String,
    val title: String,
    val platform: MusicProvider,
    val rows: List<PlaybackSourceQueryRow>,
    val state: PlaybackSourceState,
)

internal data class PlaybackSourceStateGroup(
    val id: String,
    val title: String,
    val platforms: List<PlaybackSourcePlatformState>,
) {
    val official: Boolean get() = id.startsWith(PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX) &&
        platforms.firstOrNull()?.platform?.foreignAudio() != true
}

internal data class PlaybackSourceGeneration(val trackId: String, val revision: Int)

internal data class PlaybackSourceQueryResponse(
    val options: List<PlaybackSourceOption>,
)

internal fun PlaybackSourceOption.isWaitingForRetry(): Boolean {
    if (state != PlaybackSourceState.Loading && state != PlaybackSourceState.RateLimited &&
        state != PlaybackSourceState.Timeout) return false
    val message = error.orEmpty()
    return "重试" in message && ("秒后" in message || "稍后" in message)
}

/** Immutable query snapshot. Results from an older generation are ignored. */
internal data class PlaybackSourceQueryTree(
    val generation: PlaybackSourceGeneration,
    private val platformOrder: List<MusicProvider>,
    val sources: List<PlaybackSourceStateGroup>,
) {
    fun rows(): List<PlaybackSourceQueryRow> = sources.flatMap { source ->
        source.platforms.flatMap(PlaybackSourcePlatformState::rows)
    }

    fun options(): List<PlaybackSourceOption> = rows().map(PlaybackSourceQueryRow::option)

    fun platform(sourceId: String, provider: MusicProvider): PlaybackSourcePlatformState? =
        sources.firstOrNull { it.id == sourceId }?.platforms?.firstOrNull { it.platform == provider }

    fun replacePlatform(
        expectedGeneration: PlaybackSourceGeneration,
        sourceId: String,
        provider: MusicProvider,
        replacements: List<PlaybackSourceOption>,
    ): PlaybackSourceQueryTree {
        if (expectedGeneration != generation) return this
        val rows = deduplicate(replacements.mapNotNull { option ->
            val key = option.queryRowKey() ?: return@mapNotNull null
            if (key.sourceId != sourceId || key.platform != provider) return@mapNotNull null
            PlaybackSourceQueryRow(key, option)
        })
        if (rows.isEmpty()) return this

        val oldSource = sources.firstOrNull { it.id == sourceId }
        val title = oldSource?.title ?: rows.first().option.title
        val oldPlatform = oldSource?.platforms?.firstOrNull { it.platform == provider }
        val platformState = PlaybackSourcePlatformState(
            sourceId = sourceId,
            title = oldPlatform?.title ?: title,
            platform = provider,
            rows = orderRows(rows),
            state = aggregateState(rows),
        )
        val nextPlatforms = (oldSource?.platforms.orEmpty().filterNot { it.platform == provider } + platformState)
            .sortedWith(compareBy<PlaybackSourcePlatformState> { platformRank(it.platform) }.thenBy { it.platform.ordinal })
        val nextSource = PlaybackSourceStateGroup(sourceId, title, nextPlatforms)
        val nextSources = if (oldSource == null) sources + nextSource else sources.map { if (it.id == sourceId) nextSource else it }
        return copy(sources = nextSources)
    }

    fun mergeRows(
        expectedGeneration: PlaybackSourceGeneration,
        sourceId: String,
        provider: MusicProvider,
        replacements: List<PlaybackSourceOption>,
    ): PlaybackSourceQueryTree {
        if (expectedGeneration != generation) return this
        val incoming = replacements.mapNotNull { option ->
            val key = option.queryRowKey() ?: return@mapNotNull null
            if (key.sourceId != sourceId || key.platform != provider) return@mapNotNull null
            PlaybackSourceQueryRow(key, option)
        }
        if (incoming.isEmpty()) return this
        val existing = platform(sourceId, provider)?.rows.orEmpty()
        val incomingTiers = incoming.mapNotNull { it.key.requestedQuality }.toSet()
        val incomingHasTier = incomingTiers.isNotEmpty()
        val incomingResource = incoming.any { it.option.state == PlaybackSourceState.Available && it.key.resourceIdentity != null }
        val incomingHasScriptToken = incoming.any {
            (it.option.selection as? PlaybackSelection.Script)?.token != null
        }
        val terminalIncoming = incoming.filterNot {
            it.option.state == PlaybackSourceState.Loading || it.option.isWaitingForRetry()
        }
        val terminalKeys = terminalIncoming.map(PlaybackSourceQueryRow::key).toSet()
        val completedTokens = terminalIncoming.flatMap { row ->
            row.option.facts?.requestedTokens.orEmpty() + listOfNotNull((row.option.selection as? PlaybackSelection.Script)?.token)
        }.toSet()
        val incomingKeys = incoming.map(PlaybackSourceQueryRow::key).toSet()
        val settledIncoming = incoming.filterNot { row ->
            (row.option.state == PlaybackSourceState.Loading || row.option.isWaitingForRetry()) &&
                (row.key in terminalKeys || row.key.token in completedTokens)
        }
        val retained = existing.map(PlaybackSourceQueryRow::option).filterNot { option ->
            val key = option.queryRowKey()
            val token = (option.selection as? PlaybackSelection.Script)?.token
            val unscopedPlaceholder = option.requestedQuality == null && token == null
            (option.state == PlaybackSourceState.Loading || option.isWaitingForRetry()) && (
                key in incomingKeys ||
                    key?.token in completedTokens ||
                    unscopedPlaceholder && (incomingResource || incomingHasTier || incomingHasScriptToken) ||
                    incomingHasTier && token == null && option.requestedQuality in incomingTiers
                )
        }
        return replacePlatform(expectedGeneration, sourceId, provider,
            (retained + settledIncoming.map(PlaybackSourceQueryRow::option)))
    }

    private fun platformRank(provider: MusicProvider): Int =
        platformOrder.indexOf(provider).takeIf { it >= 0 } ?: (platformOrder.size + provider.ordinal)

    companion object {
        const val OFFICIAL_SOURCE_PREFIX = "official:"

        fun sourceId(option: PlaybackSourceOption): String? = when (val selection = option.selection) {
            is PlaybackSelection.Platform -> "$OFFICIAL_SOURCE_PREFIX${selection.provider.name}"
            is PlaybackSelection.Script -> selection.id
        }

        fun seed(
            generation: PlaybackSourceGeneration,
            options: List<PlaybackSourceOption>,
            platformOrder: List<MusicProvider>,
        ): PlaybackSourceQueryTree {
            val groups = linkedMapOf<String, MutableMap<MusicProvider, MutableList<PlaybackSourceQueryRow>>>()
            val titles = linkedMapOf<String, String>()
            options.forEach { option ->
                val key = option.queryRowKey() ?: return@forEach
                titles.putIfAbsent(key.sourceId, option.title)
                groups.getOrPut(key.sourceId) { linkedMapOf() }
                    .getOrPut(key.platform) { mutableListOf() }
                    .add(PlaybackSourceQueryRow(key, option))
            }
            val sources = groups.map { (sourceId, platforms) ->
                PlaybackSourceStateGroup(
                    id = sourceId,
                    title = titles[sourceId].orEmpty(),
                    platforms = platforms.map { (provider, rows) ->
                        val unique = deduplicate(rows)
                        PlaybackSourcePlatformState(
                            sourceId = sourceId,
                            title = titles[sourceId].orEmpty(),
                            platform = provider,
                            rows = orderRows(unique),
                            state = aggregateState(unique),
                        )
                    }.sortedWith(compareBy<PlaybackSourcePlatformState> {
                        platformOrder.indexOf(it.platform).takeIf { index -> index >= 0 } ?: (platformOrder.size + it.platform.ordinal)
                    }.thenBy { it.platform.ordinal }),
                )
            }
            return PlaybackSourceQueryTree(generation, platformOrder.distinct(), sources)
        }

        // A token's measured quality may differ from its declaration. Never let an answer
        // reorder the remaining work or move a row under the user's finger.
        private fun orderRows(rows: List<PlaybackSourceQueryRow>): List<PlaybackSourceQueryRow> = rows.sortedWith(
            compareByDescending<PlaybackSourceQueryRow> { row ->
                val option = row.option
                val script = option.selection as? PlaybackSelection.Script
                audioRank(option.requestedQuality ?: if (script?.token != null)
                    CustomSourceScript.qualityOf(script.token) else option.facts?.verifiedQuality)
            }.thenBy { (it.option.selection as? PlaybackSelection.Script)?.token.orEmpty() }
                .thenBy { it.option.selection.stableSelectionKey() },
        )

        private fun deduplicate(rows: List<PlaybackSourceQueryRow>): List<PlaybackSourceQueryRow> =
            rows.groupBy(PlaybackSourceQueryRow::key).values.map { duplicates ->
                val winner = duplicates.maxWithOrNull(
                    compareBy<PlaybackSourceQueryRow> { rowStateRank(it.option.state) }
                        .thenBy { audioRank(it.option.facts?.verifiedQuality) }
                        .thenBy { it.option.facts?.quality?.bitrate ?: 0 }
                        .thenBy { it.option.selection.stableSelectionKey() },
                )!!
                val aliases = duplicates.flatMap { row ->
                    row.option.facts?.requestedTokens.orEmpty() +
                        listOfNotNull((row.option.selection as? PlaybackSelection.Script)?.token)
                }.distinct()
                val winnerFacts = winner.option.facts
                val facts = winnerFacts?.copy(requestedTokens = (winnerFacts.requestedTokens + aliases).distinct())
                winner.copy(option = winner.option.copy(facts = facts))
            }

        private fun aggregateState(rows: List<PlaybackSourceQueryRow>): PlaybackSourceState = when {
            rows.any { it.option.state == PlaybackSourceState.Available } -> PlaybackSourceState.Available
            rows.any { it.option.state == PlaybackSourceState.Loading } -> PlaybackSourceState.Loading
            rows.isNotEmpty() && rows.all { it.option.state == PlaybackSourceState.NoMatch } -> PlaybackSourceState.NoMatch
            rows.map { it.option.state }.distinct().size == 1 -> rows.first().option.state
            else -> PlaybackSourceState.Failed
        }

        private fun rowStateRank(state: PlaybackSourceState): Int = when (state) {
            PlaybackSourceState.Available -> 5
            PlaybackSourceState.AuthorizationRequired, PlaybackSourceState.RateLimited,
            PlaybackSourceState.Timeout, PlaybackSourceState.Failed -> 4
            PlaybackSourceState.NoMatch -> 3
            PlaybackSourceState.Loading -> 1
            PlaybackSourceState.Unqueried -> 0
        }
    }
}

internal fun PlaybackSourceOption.queryRowKey(): PlaybackSourceRowKey? {
    val sourceId = PlaybackSourceQueryTree.sourceId(this) ?: return null
    val choice = selection
    val platform = when (choice) {
        is PlaybackSelection.Platform -> choice.provider
        is PlaybackSelection.Script -> choice.provider ?: facts?.platform ?: return null
    }
    val token = (choice as? PlaybackSelection.Script)?.token ?: facts?.requestedToken
    val resourceIdentity = facts?.resourceIdentity.takeIf { state == PlaybackSourceState.Available }
    return if (resourceIdentity != null) PlaybackSourceRowKey(sourceId, platform, null, resourceIdentity = resourceIdentity)
    else PlaybackSourceRowKey(sourceId, platform, requestedQuality, token)
}

private fun PlaybackSelection.stableSelectionKey(): String = when (this) {
    is PlaybackSelection.Platform -> "official:${provider.name}:${quality?.wire.orEmpty()}:${resourceIdentity.orEmpty()}"
    is PlaybackSelection.Script -> "script:$id:${provider?.name.orEmpty()}:${quality?.wire.orEmpty()}:${token.orEmpty()}:$resourceDiscovery:${resourceIdentity.orEmpty()}"
}

internal fun playbackSourceProbeKey(
    itemId: String, platforms: Boolean, detail: PlaybackSelection?, detailed: Boolean,
    requestQuality: AudioQuality?, generation: Long = 0,
): String = "$itemId|$generation|$platforms|${detail ?: "all"}|$detailed|${requestQuality?.wire ?: "best"}"

private val playbackSourceQueryGeneration = AtomicLong()

internal fun nextPlaybackSourceQueryGeneration(): Long = playbackSourceQueryGeneration.incrementAndGet()

/** Cancels superseded requests by full query identity while keeping sibling tiers isolated. */
internal class PlaybackSourceProbeRegistry {
    private val jobs = linkedMapOf<String, Job>()

    fun replace(key: String, job: Job) {
        val previous = synchronized(this) { jobs.put(key, job) }
        if (previous !== job) previous?.cancel()
    }

    @Synchronized fun removeIfSame(key: String, job: Job?) {
        if (job != null && jobs[key] === job) jobs.remove(key)
    }

    fun cancelOtherItems(itemId: String?) {
        // Cancellation can synchronously execute finally, including removeIfSame
        // and registration of a replacement. Detach ownership before invoking it.
        val removed = synchronized(this) {
            jobs.keys.filter { itemId == null || !it.startsWith("$itemId|") }.mapNotNull(jobs::remove)
        }
        removed.forEach(Job::cancel)
    }

    fun cancelAll() = cancelOtherItems(null)
}
