package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Covers source initialization, one bounded cross-platform match, musicUrl, and media/range verification.
// Keep this as an outer deadline; shorter values can cancel a valid candidate before its verification finishes.
private const val LX_MEDIA_PROBE_BUDGET_MS = 6_000L
private const val PLAYBACK_NO_RESULT_DEADLINE_MS = LxBudget.INIT_MS + LxBudget.SOURCE_MS +
    LxBudget.CALL_MS + LX_MEDIA_PROBE_BUDGET_MS
// The network deadline is only for an empty race. Once a playable answer exists,
// cap comparison even when no source can deliver Hi-Res or a master.
internal fun PlaybackPreference.comparisonWindowMs(ordinaryMs: Long): Long = when {
    preferSpatialAudio -> 3_000L
    highest || quality == AudioQuality.Master -> 6_000L
    else -> ordinaryMs
}

internal const val CUSTOM_SOURCE_PLAYBACK_DELAY_MS = 300L
internal const val CUSTOM_SOURCE_PREFETCH_DELAY_MS = 1_500L

internal object PlaybackDuration {
    fun matches(expected: Long, actual: Long): Boolean =
        expected > 0 && actual > 0 && abs(expected - actual) <= minOf(maxOf(2_000, expected / 33), maxOf(125, expected / 15), 5_000)
}

/**
 * Why a complete-audio lookup failed. Only a definitive owning-platform [Unavailable]
 * may justify preview fallback; temporary failures use bounded automatic recovery first.
 */
internal enum class PlaybackFailureKind(val transient: Boolean) {
    Unavailable(false), Timeout(true), Network(true), Service(true), RateLimited(true),
    ScriptInit(true), Authorization(false), Integrity(false), Cancelled(false);
}

internal fun classifyPlaybackFailure(error: Throwable?): PlaybackFailureKind {
    var current = error
    var depth = 0
    while (current != null && depth++ < 8) {
        when (current) {
            is PlaybackResolutionFailure -> return current.kind
            is PluginFailure -> return when (current.code) {
                "timeout" -> PlaybackFailureKind.Timeout
                "not-found", "no-stream", "unavailable" -> PlaybackFailureKind.Unavailable
                "rate-limited" -> PlaybackFailureKind.RateLimited
                "network" -> PlaybackFailureKind.Network
                "invalid-response" -> PlaybackFailureKind.Integrity
                else -> PlaybackFailureKind.Authorization
            }
            // Both socket and coroutine timeouts subclass cancellation-like exceptions.
            is LxRequestTimeout, is java.net.SocketTimeoutException, is java.util.concurrent.TimeoutException,
            is kotlinx.coroutines.TimeoutCancellationException -> return PlaybackFailureKind.Timeout
            is java.io.InterruptedIOException -> {
                val detail = current.message.orEmpty()
                val timedOut = current.cause is java.net.SocketTimeoutException ||
                    detail.contains("timeout", ignoreCase = true) || detail.contains("timed out", ignoreCase = true)
                return if (timedOut) PlaybackFailureKind.Timeout else PlaybackFailureKind.Cancelled
            }
            is LxQueryCancelled, is java.util.concurrent.CancellationException,
            is InterruptedException -> return PlaybackFailureKind.Cancelled
            is LxServiceLimit -> return PlaybackFailureKind.RateLimited
            is LxServiceCoolingDown -> return if (current.status == 429) PlaybackFailureKind.RateLimited else PlaybackFailureKind.Service
            is LxServiceUnavailable -> return PlaybackFailureKind.Service
            is NotAnLxScript, is LxScriptException, is LxEngineFault, is LxDisconnected -> return PlaybackFailureKind.ScriptInit
            is CustomSourceApprovalRequired, is CustomSourceAccessDenied -> return PlaybackFailureKind.Authorization
            is AudioProbeFailure -> return PlaybackFailureKind.Integrity
            is TrackUnavailable -> return PlaybackFailureKind.Unavailable
            is java.net.UnknownHostException, is java.net.ConnectException,
            is java.net.SocketException, is javax.net.ssl.SSLException -> return PlaybackFailureKind.Network
        }
        current = current.cause
    }
    return if (error is IOException) PlaybackFailureKind.Network else PlaybackFailureKind.Service
}

internal class PlaybackResolutionFailure(
    val failures: Map<String, String>,
    val kinds: Map<String, PlaybackFailureKind> = emptyMap(),
    val causes: Map<String, Throwable> = emptyMap(),
    val routeIssue: PlaybackRouteIssue? = null,
) : IOException(failures.entries.joinToString("\n") { "${it.key}：${it.value}" }.ifBlank { "没有可播放的完整音频" }) {
    /** Aggregate kind: deterministic, with cancellation only when no actionable candidate remains. */
    val kind: PlaybackFailureKind get() {
        val actionable = kinds.values.filter { it != PlaybackFailureKind.Cancelled }
        if (actionable.isEmpty()) return PlaybackFailureKind.Cancelled.takeIf { kinds.isNotEmpty() } ?: PlaybackFailureKind.Unavailable
        return listOf(PlaybackFailureKind.RateLimited, PlaybackFailureKind.Timeout, PlaybackFailureKind.Network,
            PlaybackFailureKind.Service, PlaybackFailureKind.ScriptInit, PlaybackFailureKind.Authorization,
            PlaybackFailureKind.Integrity, PlaybackFailureKind.Unavailable).firstOrNull { it in actionable }
            ?: PlaybackFailureKind.Unavailable
    }
    val transient: Boolean get() = kind.transient
}

internal fun <I> RankedAudio<I, *>.failureKinds(label: (I) -> String): Map<String, PlaybackFailureKind> =
    failures.keys.associate { option ->
        label(option) to (causes[option]?.let(::classifyPlaybackFailure) ?: PlaybackFailureKind.Timeout)
    }

internal data class RankedAudio<I, T>(
    val choice: Pair<I, T>?, val failures: Map<I, String>, val causes: Map<I, Exception> = emptyMap(),
)

/**
 * Favor priority when it is ready in time. The caller can proceed without
 * waiting for a losing socket to finish unwinding its own bounded timeout.
 */
internal suspend fun <I, T : Any> racePlayback(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String = { it.localizedMessage ?: "无法播放" },
    fetch: suspend (I) -> T,
): RankedAudio<I, T> = racePlaybackInternal(options, windowMs, deadlineMs, reason, null, null, false, false, fetch)

internal suspend fun <I, T : Any> racePlaybackBest(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String = { it.localizedMessage ?: "无法播放" },
    comparator: Comparator<T>,
    acceptable: ((T) -> Boolean)? = null,
    settleOnFirstAcceptable: Boolean = false,
    settleBestAvailableAtWindow: Boolean = false,
    fetch: suspend (I) -> T,
): RankedAudio<I, T> = racePlaybackInternal(
    options, windowMs, deadlineMs, reason, comparator, acceptable,
    settleOnFirstAcceptable, settleBestAvailableAtWindow, fetch,
)

private suspend fun <I, T : Any> racePlaybackInternal(
    options: List<I>, windowMs: Long, deadlineMs: Long,
    reason: (Exception) -> String,
    comparator: Comparator<T>?,
    acceptable: ((T) -> Boolean)?,
    settleOnFirstAcceptable: Boolean,
    settleBestAvailableAtWindow: Boolean,
    fetch: suspend (I) -> T,
): RankedAudio<I, T> {
    if (options.isEmpty()) return RankedAudio(null, emptyMap())
    data class Result<T>(val rank: Int, val value: T?, val error: String?, val cause: Exception? = null)
    val parent = currentCoroutineContext()[Job]
    val childrenJob = SupervisorJob()
    val detach = parent?.invokeOnCompletion { childrenJob.cancel() }
    val children = CoroutineScope(currentCoroutineContext().minusKey(Job) + childrenJob)
    val events = Channel<Result<T>>(options.size)
    val failures = linkedMapOf<I, String>()
    val causes = linkedMapOf<I, Exception>()
    val results = mutableMapOf<Int, T>()
    val pending = options.indices.toMutableSet()
    val start = System.nanoTime()
    val grace = start + TimeUnit.MILLISECONDS.toNanos(windowMs)
    val deadline = start + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
    try {
        if (CodaLogger.enabled()) CodaLogger.event(LogModule.SOURCE, "race.start", value = options.size.toLong())
        for ((rank, option) in options.withIndex()) children.launch(CodaLogger.context()) {
            val result: Result<T> = try {
                Result(rank, fetch(option), null)
            } catch (error: Throwable) {
                // A loser interrupted after settlement cannot change the outcome. An
                // individual candidate's own timeout must still wake the waiting parent.
                if (!isActive) return@launch
                if (CodaLogger.enabled(LogLevel.ERROR)) {
                    logFailure(LogModule.SOURCE, "probe", error, candidate = true)
                }
                val reported = if (error is Exception) error else LxEngineFault(error)
                Result(rank, null, reason(reported), reported)
            }
            events.trySend(result)
        }
        fun record(event: Result<T>) {
            pending.remove(event.rank)
            if (event.value != null) {
                // Distinguish time spent obtaining playable audio from time comparing its quality.
                if (results.isEmpty() && CodaLogger.enabled()) {
                    CodaLogger.event(LogModule.SOURCE, "race.first_available", value = event.rank.toLong(),
                        elapsedMs = (System.nanoTime() - start) / 1_000_000)
                }
                results[event.rank] = event.value
            } else {
                failures[options[event.rank]] = requireNotNull(event.error)
                event.cause?.let { causes[options[event.rank]] = it }
            }
        }
        // Collect events that have already arrived without waiting for unfinished
        // candidates: a completed failure (e.g. a preview rejection) must stay in
        // the result even when an acceptable winner settles the race first.
        // Cancelled candidates send no event, so they are never recorded as faults.
        fun drainArrived() {
            while (true) record(events.tryReceive().getOrNull() ?: return)
        }
        while (pending.isNotEmpty()) {
            val now = System.nanoTime()
            val rank = results.keys.minOrNull()
            val hasAcceptable = acceptable?.let { predicate -> results.values.any(predicate) } == true
            val canSettleAtGrace = comparator == null || acceptable == null || hasAcceptable
            if (rank != null && (settleOnFirstAcceptable && hasAcceptable ||
                    now >= grace && (settleBestAvailableAtWindow || canSettleAtGrace) ||
                    comparator == null && pending.none { it < rank } || comparator != null && pending.isEmpty())) {
                drainArrived()
                break
            }
            if (now >= deadline) {
                drainArrived()
                break
            }
            val wake = if (now < grace && rank != null) minOf(grace, deadline) else deadline
            val next = kotlinx.coroutines.withTimeoutOrNull(TimeUnit.NANOSECONDS.toMillis(wake - now).coerceAtLeast(1)) {
                events.receive()
            } ?: continue
            record(next)
        }
        // Linked insertion order is completion order. Draining diagnostics must not let a
        // later answer (or account display order) displace the first one to reach the goal.
        val firstTarget = if (settleOnFirstAcceptable && acceptable != null)
            results.entries.firstOrNull { acceptable(it.value) }?.key else null
        val winnerRank = firstTarget ?: if (comparator == null) results.keys.minOrNull()
            else results.entries.minWithOrNull { first, second -> comparator.compare(first.value, second.value) }?.key
        val winner = winnerRank?.let { options[it] to results.getValue(it) }
        if (winner == null) pending.forEach { failures[options[it]] = "查找超时" }
        if (CodaLogger.enabled()) {
            val stage = when {
                winner != null -> "race.selected"
                pending.isNotEmpty() -> "race.timeout"
                else -> "race.exhausted"
            }
            CodaLogger.event(LogModule.SOURCE, stage, value = winnerRank?.toLong(),
                elapsedMs = (System.nanoTime() - start) / 1_000_000)
            if (winner != null && pending.isNotEmpty()) {
                CodaLogger.event(LogModule.SOURCE, "race.cancelled", value = pending.size.toLong())
            }
        }
        return RankedAudio(winner, failures, causes)
    } catch (cancelled: CancellationException) {
        logFailure(LogModule.SOURCE, "race", cancelled)
        throw cancelled
    } finally {
        events.close()
        childrenJob.cancel()
        detach?.dispose()
    }
}

internal enum class PlaybackIntent { Normal, Aggregate, Version, Download }

internal sealed interface PlaybackSelection {
    data class Platform(
        val provider: MusicProvider, val quality: AudioQuality? = null, val resourceIdentity: String? = null,
        val localKey: String? = null,
    ) : PlaybackSelection
    data class Script(
        val id: String, val provider: MusicProvider? = null, val quality: AudioQuality? = null,
        val token: String? = null,
        val resourceDiscovery: Boolean = false,
        val resourceIdentity: String? = null,
    ) : PlaybackSelection
}

/** Exact custom-source binding used for a user-selected row and its retry path. */
internal data class CustomSourcePin(
    val sourceId: String, val platform: MusicProvider, val quality: AudioQuality?, val token: String,
    val resourceDiscovery: Boolean = false,
    val resourceIdentity: String? = null,
) {
    fun selection() = PlaybackSelection.Script(sourceId, platform, quality, token, resourceDiscovery, resourceIdentity)

    companion object {
        fun from(selection: PlaybackSelection.Script): CustomSourcePin? {
            if (selection.id.isBlank()) return null
            return CustomSourcePin(selection.id, selection.provider ?: return null,
                selection.quality, selection.token ?: return null, selection.resourceDiscovery, selection.resourceIdentity)
        }
    }
}

internal class PlaybackRouting(
    private val platformOrder: () -> List<MusicProvider>,
    private val usable: (MusicProvider) -> Boolean,
    private val customSources: () -> List<CustomAudioSource> = { emptyList() },
    private val versions: PlaybackVersionIndex = playbackVersions,
    private val lookup: suspend (MusicProvider, String) -> List<Track> = { provider, query ->
        fetchSearchPage(provider, query, CatalogKind.Songs, null).tracks
    },
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(8),
    private val permits: (MusicProvider, String) -> Boolean = PluginHub::allowed,
    private val lacksAudio: (MusicProvider) -> Boolean = {
        PluginHub.isScript(it) && PluginHub.metadata(it, "playback.audio@1")?.optBoolean("getAudioSource") != true
    },
    private val stream: (PlaybackOrigin, PlaybackPreference, RejectedAudio) -> ResolvedPlayback,
) {
    private val requests = Array(32) { Mutex() }

    // Custom sources have their own network grants and a fixed platform vocabulary.
    // Account availability and the order of account cards do not control either.
    fun customPlatforms(): List<MusicProvider> = CustomSourceScript.platformProviders

    suspend fun version(track: Track, provider: MusicProvider): Track =
        if (track.playbackProvider == provider) track
        else candidates(track, provider).firstOrNull() ?: throw TrackUnavailable("没有找到同一录音")

    private suspend fun candidates(track: Track, provider: MusicProvider): List<Track> {
        if (!track.canMatchPlaybackSource() || !usable(provider)) throw TrackUnavailable()
        versions.candidates(track, provider).takeIf(List<Track>::isNotEmpty)?.let { return it }
        if (PluginHub.isScript(provider) && !PluginHub.supports(provider, "search@1", "searchSongs")) {
            val issue = PlaybackRouteIssue.NoSearch
            throw PlaybackResolutionFailure(mapOf(provider.label to issue.explanation),
                mapOf(provider.label to PlaybackFailureKind.Authorization), routeIssue = issue)
        }
        val lock = requests[(track.id.hashCode() * 31 + provider.ordinal) and (requests.size - 1)]
        return lock.withLock {
            versions.candidates(track, provider).takeIf(List<Track>::isNotEmpty)?.let { return@withLock it }
            val account = PlaybackStreams.accountRevision(provider)
            for (query in PlaybackIdentity.queries(track)) {
                val found = lookup(provider, query).filter {
                    it.playbackProvider == provider && PlaybackIdentity.sameRecording(track, it)
                }.distinctBy(Track::id).sortedBy { it.fee != 0 }.take(3)
                checkAccount(provider, account)
                if (!usable(provider)) throw TrackUnavailable("匹配平台已停用")
                if (found.isNotEmpty()) {
                    versions.remember(track, found)
                    found.forEach { versions.remember(it, listOf(track)) }
                    return@withLock found
                }
            }
            emptyList()
        }
    }

    suspend fun official(original: Track, provider: MusicProvider, preference: PlaybackPreference,
        rejected: RejectedAudio = RejectedAudio(), pinned: Track? = null, tryVersions: Boolean = true,
        requiredResourceIdentity: String? = null, requestContext: PlaybackRequestContext? = null,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
        requestPriority: LxRequestPriorityState? = null,
    ): ResolvedPlayback {
        if (!preference.sourceMode.allowsProvider(provider)) throw TrackUnavailable("当前音源模式不允许此来源")
        val foreign = provider.foreignAudio()
        if (foreign && !original.canMatchPlaybackSource()) throw TrackUnavailable("此歌曲不可使用外部音源")
        if (lacksAudio(provider)) throw TrackUnavailable("该平台只提供曲目，请选择其他音源")
        if (!usable(provider)) throw TrackUnavailable("该平台已停用")
        val revision = PlaybackStreams.accountRevision(provider)
        if (original.privateCloud && (original.cloudAccount == null || original.cloudAccount != revision.id ||
                original.playbackProvider != provider)) {
            throw TrackUnavailable("请切回此云盘文件所属账号")
        }
        val initial = if (foreign) {
            // Keep the queue occurrence and original recording, while binding authority to the
            // standalone provider. The SDK receives the original reference via foreignTrack.
            listOf(original.copy(sourceId = provider.sourceId))
        } else if (original.playbackProvider == provider) {
            listOf(original) + if (tryVersions) versions.candidates(original, provider) else emptyList()
        } else if (pinned != null && pinned.playbackProvider == provider && PlaybackIdentity.sameRecording(original, pinned)) {
            listOf(pinned) + versions.candidates(original, provider)
        } else candidates(original, provider)
        val tracks = (listOfNotNull(pinned?.takeIf { it.playbackProvider == provider && (it.id == original.id ||
            PlaybackIdentity.sameRecording(original, it)) }) + initial).distinctBy(Track::id)
        if (tracks.isEmpty()) {
            val issue = PlaybackRouteIssue.NoRecording
            throw PlaybackResolutionFailure(mapOf(provider.label to issue.explanation),
                mapOf(provider.label to PlaybackFailureKind.Unavailable), routeIssue = issue)
        }
        val attempt = if (original.playbackProvider == provider) PlaybackAttempt.Official else PlaybackAttempt.Plugin
        suspend fun verify(matched: Track): ResolvedPlayback {
            val origin = PlaybackOrigin(matched, attempt, resourceIdentity = requiredResourceIdentity,
                foreignTrack = original.takeIf { foreign },
                requestContext = requestContext,
                // A different track id is a cross-platform match whose identity the resolver has not
                // seen the media confirm, so it keeps the up-front probe.
                requestPriority = requestPriority?.current() ?: LxRequestPriority.Playback,
                sharedRequestPriority = requestPriority,
                verification = if (!foreign && matched.id == original.id) verification else AudioVerificationPolicy.Strict)
            val resource = runInterruptible(io) {
                checkAccount(provider, revision)
                stream(origin, preference, rejected)
            }
            val effective = PlaybackStreams.accountRevision(provider)
            if (!revision.acceptsResolution(provider, effective)) throw TrackUnavailable("播放账号已切换")
            if (requiredResourceIdentity != null && resource.facts().resourceIdentity != requiredResourceIdentity) {
                throw TrackUnavailable("所选已验证资源目前不可用")
            }
            if (!resource.audio.isFullFor(matched, requireProof = foreign || matched.id != original.id)) {
                throw TrackUnavailable("该版本没有可核验的完整音频")
            }
            return resource.copy(
                origin = resource.origin.copy(
                    resourceIdentity = resource.facts().resourceIdentity ?: requiredResourceIdentity,
                    requestContext = requestContext ?: resource.origin.requestContext,
                ),
                account = effective.id, accountRevision = effective, preference = preference,
            )
        }
        if (tracks.size == 1) return verify(tracks.single())
        val found = racePlaybackBest(
            tracks, preference.comparisonWindowMs(700),
            14_000, ::playbackFailureMessage,
            comparator = playbackQualityComparator(preference),
            acceptable = { playbackQualityTargetSatisfied(preference, it.audio.quality) },
            settleOnFirstAcceptable = true,
            settleBestAvailableAtWindow = true,
            fetch = ::verify,
        )
        found.choice?.second?.let { return it }
        val kinds = found.failureKinds { it.id }
        // Preserve every version's original failure for recovery, cooldowns and preview policy.
        if (kinds.values.any { it != PlaybackFailureKind.Unavailable }) throw PlaybackResolutionFailure(
            found.failures.mapKeys { (track, _) -> track.id },
            kinds,
            found.causes.mapKeys { (track, _) -> track.id },
        )
        throw TrackUnavailable(found.failures.values.distinct().joinToString(" · "))
    }

    suspend fun resolve(original: Track, preference: PlaybackPreference, alternates: Boolean,
        aggregatePlayback: Boolean = false, retry: PlaybackOrigin? = null, rejected: Map<PlaybackOrigin, RejectedAudio> = emptyMap(),
        exhausted: Set<PlaybackOrigin> = emptySet(), requestContext: PlaybackRequestContext? = null,
        promotion: kotlinx.coroutines.Deferred<Unit>? = null,
        requestPriority: LxRequestPriorityState? = null,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
        resolutionPriority: ResolutionPriority = ResolutionPriority.Playback): ResolvedPlayback {
        val originalPlatform = original.playbackProvider ?: throw TrackUnavailable()
        val background = resolutionPriority == ResolutionPriority.Prefetch &&
            requestPriority?.current() != LxRequestPriority.Playback
        fun mayResolve(provider: MusicProvider): Boolean =
            !provider.previewOnly() && (!background || permits(provider, "prefetch")) &&
                (provider == originalPlatform || provider == retry?.track?.playbackProvider ||
                    permits(provider, "automatic"))
        val available = (platformOrder() + PluginHub.providers(matching = true)).distinct()
        val foreignSources = if (preference.sourceMode == PlaybackSourceMode.Official ||
            !original.canMatchPlaybackSource()) emptyList() else available.filter {
            it.foreignAudio() && usable(it) && mayResolve(it) &&
                (retry?.resourceIdentity == null || retry.track.playbackProvider == it) &&
                exhausted.none { failed -> failed.track.playbackProvider == it && failed.foreignTrack != null }
        }
        if (preference.sourceMode == PlaybackSourceMode.ThirdParty && foreignSources.isEmpty()) {
            if (original.privateCloud || original.localUri != null) throw TrackUnavailable("此歌曲不能使用第三方音源")
            val enabledSources = customSources().filter(CustomAudioSource::enabled)
            if (enabledSources.isEmpty()) throw TrackUnavailable("没有启用的第三方音源")
            val result = racePlaybackBest(
                enabledSources.map(CustomAudioSource::id),
                preference.comparisonWindowMs(2_500),
                PLAYBACK_NO_RESULT_DEADLINE_MS, ::playbackFailureMessage,
                comparator = playbackQualityComparator(preference),
                acceptable = { playbackQualityTargetSatisfied(preference, it.audio.quality) },
                settleOnFirstAcceptable = true,
                settleBestAvailableAtWindow = true,
                fetch = { scriptId ->
                    custom(original, scriptId, preference, requestPriority = requestPriority?.current()
                        ?: if (requestContext == null) LxRequestPriority.Probe else LxRequestPriority.Playback,
                        sharedRequestPriority = requestPriority, requestContext = requestContext,
                        verification = verification)
                },
            )
            result.choice?.second?.let { return it }
            val label = { id: String -> enabledSources.firstOrNull { it.id == id }?.name ?: id }
            throw PlaybackResolutionFailure(
                result.failures.mapKeys { (id, _) -> label(id) },
                result.failureKinds(label),
                result.causes.mapKeys { (id, _) -> label(id) },
            )
        }
        val target = retry?.track?.playbackProvider ?: originalPlatform
        // An in-flight playback recovery preserves the source family of that item;
        // the resolver restores the exact preference snapshot captured for this resource.
        val routePreference = preference
        // A catalog can own the queue item without ever being an audio candidate.
        val catalogOnly = lacksAudio(originalPlatform)
        fun playable(provider: MusicProvider) = !(catalogOnly && provider == originalPlatform) &&
            usable(provider) && !provider.foreignAudio() && !provider.previewOnly() &&
            exhausted.none { it.track.playbackProvider == provider && it.scriptId == null }
        val playablePlatforms = available.filter(::playable)
        val platformCandidates = playablePlatforms.filter(::mayResolve)
        fun eligible(provider: MusicProvider) = playable(provider) && mayResolve(provider)
        val canAlternate = retry == null && alternates && original.canMatchPlaybackSource() &&
            (catalogOnly || eligible(originalPlatform))
        val initial = listOf(target).filter { retry?.scriptId == null && eligible(it) }
        val remaining = if (canAlternate) platformCandidates.filter { it != target } else emptyList()
        data class RouteCandidate(val label: String, val provider: MusicProvider? = null, val source: CustomAudioSource? = null, val foreign: MusicProvider? = null)
        val official = if (routePreference.sourceMode == PlaybackSourceMode.ThirdParty) emptyList()
            else (initial + remaining).map { RouteCandidate(it.label, provider = it) }
        val custom = if (routePreference.sourceMode == PlaybackSourceMode.Official || original.privateCloud ||
            original.localUri != null || retry?.resourceIdentity != null) emptyList()
            else customSources().filter(CustomAudioSource::enabled).map { RouteCandidate(it.name, source = it) }
        val candidates = official + custom + foreignSources.map { RouteCandidate(it.label, foreign = it) }
        if (candidates.isEmpty()) {
            val issue = if (catalogOnly && retry == null && routePreference.sourceMode != PlaybackSourceMode.ThirdParty)
                catalogRouteIssue(original, alternates, playablePlatforms, background, permits) else null
            val reason = issue?.explanation ?: when (routePreference.sourceMode) {
                PlaybackSourceMode.Official -> if (!usable(target)) "请在「设置 → 插件」中启用对应平台并检查播放权限" else "没有可用的平台资源"
                PlaybackSourceMode.ThirdParty -> "请启用可用的自定义音源"
                PlaybackSourceMode.Automatic -> "没有可用的播放来源，请检查「插件」和「自定义源管理」"
            }
            val kind = if (issue == PlaybackRouteIssue.ManualOnly) PlaybackFailureKind.Authorization
                else PlaybackFailureKind.Unavailable
            throw PlaybackResolutionFailure(mapOf(target.label to reason), mapOf(target.label to kind), routeIssue = issue)
        }
        // Official sources race first. Custom (possibly per-request billed) sources join only after
        // a short head start, or as soon as every official candidate failed or none can meet the
        // requested quality; once an official result satisfies the target, custom is never queried.
        val officialPending = java.util.concurrent.atomic.AtomicInteger(official.size)
        val officialSatisfied = java.util.concurrent.atomic.AtomicBoolean(false)
        val officialSatisfiedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()
        val customGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val effectiveRequestPriority = requestPriority ?: if (resolutionPriority == ResolutionPriority.Prefetch) {
            LxRequestPriorityState(LxRequestPriority.Probe)
        } else null
        if (official.isEmpty()) customGate.complete(Unit)
        val customDelayMs = if (requestContext == null) CUSTOM_SOURCE_PREFETCH_DELAY_MS else CUSTOM_SOURCE_PLAYBACK_DELAY_MS
        val resolver: suspend (RouteCandidate) -> ResolvedPlayback = { candidate ->
            val provider = candidate.provider
            if (provider != null) {
                val old = rejected.keys.firstOrNull { it.track.playbackProvider == provider && it.scriptId == null }
                try {
                    official(original, provider, routePreference, old?.let(rejected::get) ?: RejectedAudio(),
                        pinned = retry?.track, tryVersions = canAlternate || aggregatePlayback,
                        requiredResourceIdentity = retry?.takeIf { it.track.playbackProvider == provider }?.resourceIdentity,
                        requestContext = requestContext, verification = verification,
                        requestPriority = effectiveRequestPriority).also {
                        if (playbackQualityTargetSatisfied(routePreference, it.audio.quality)) {
                            officialSatisfied.set(true)
                            officialSatisfiedSignal.complete(Unit)
                        }
                    }
                } finally {
                    if (officialPending.decrementAndGet() == 0) customGate.complete(Unit)
                }
            } else {
                val started = System.nanoTime()
                kotlinx.coroutines.withTimeoutOrNull(customDelayMs) {
                    kotlinx.coroutines.selects.select<Unit> {
                        customGate.onAwait { }
                        // A playback request joined this prefetch lookup: use the playback head start.
                        promotion?.onAwait {
                            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                            kotlinx.coroutines.delay((CUSTOM_SOURCE_PLAYBACK_DELAY_MS - elapsed).coerceAtLeast(0))
                        }
                    }
                }
                if (officialSatisfied.get()) throw TrackUnavailable("官方音源已满足期望音质")
                kotlinx.coroutines.coroutineScope {
                    val request = async {
                        if (candidate.foreign != null) {
                            val old = rejected.keys.firstOrNull { it.track.playbackProvider == candidate.foreign && it.foreignTrack != null }
                            official(original, candidate.foreign, routePreference,
                                rejected = old?.let(rejected::get) ?: RejectedAudio(),
                                requiredResourceIdentity = retry?.resourceIdentity,
                                requestContext = requestContext, requestPriority = effectiveRequestPriority)
                        } else custom(original, requireNotNull(candidate.source).id, routePreference,
                            requestPriority = effectiveRequestPriority?.current()
                                ?: if (requestContext == null) LxRequestPriority.Probe else LxRequestPriority.Playback,
                            sharedRequestPriority = effectiveRequestPriority, requestContext = requestContext,
                            verification = verification)
                    }
                    try {
                        kotlinx.coroutines.selects.select {
                            officialSatisfiedSignal.onAwait {
                                throw TrackUnavailable("官方音源已满足期望音质")
                            }
                            request.onAwait {
                                if (officialSatisfied.get()) throw TrackUnavailable("官方音源已满足期望音质")
                                it
                            }
                        }
                    } finally {
                        request.cancel()
                    }
                }
            }
        }
        val result = racePlaybackBest(
            candidates,
            routePreference.comparisonWindowMs(2_500),
            PLAYBACK_NO_RESULT_DEADLINE_MS, ::playbackFailureMessage,
            comparator = playbackQualityComparator(routePreference),
            acceptable = { playbackQualityTargetSatisfied(routePreference, it.audio.quality) },
            settleOnFirstAcceptable = true,
            settleBestAvailableAtWindow = true,
            fetch = resolver,
        )
        val failures = linkedMapOf<String, String>()
        result.failures.forEach { (candidate, message) -> failures[candidate.label] = message }
        if (!catalogOnly && routePreference.sourceMode != PlaybackSourceMode.ThirdParty && !usable(target)) {
            failures[target.label] = "该平台已停用"
        }
        result.choice?.second?.copy(previousFailures = failures)?.let { return it }
        val kinds = linkedMapOf<String, PlaybackFailureKind>()
        kinds.putAll(result.failureKinds(RouteCandidate::label))
        failures.keys.forEach { kinds.putIfAbsent(it, PlaybackFailureKind.Unavailable) }
        val issues = result.causes.values.mapNotNull { (it as? PlaybackResolutionFailure)?.routeIssue }
        val issue = if (issues.size == candidates.size) {
            if (PlaybackRouteIssue.NoRecording in issues) PlaybackRouteIssue.NoRecording else issues.firstOrNull()
        } else null
        throw PlaybackResolutionFailure(failures, kinds, result.causes.mapKeys { it.key.label }, routeIssue = issue)
    }

    suspend fun custom(
        original: Track, script: String, preference: PlaybackPreference,
        exactProvider: MusicProvider? = null, exactToken: String? = null,
        resourceDiscovery: Boolean = false,
        requestPriority: LxRequestPriority = LxRequestPriority.Playback,
        sharedRequestPriority: LxRequestPriorityState? = null,
        requiredResourceIdentity: String? = null, requestContext: PlaybackRequestContext? = null,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    ): ResolvedPlayback {
        if (script.isBlank() || original.privateCloud || original.localUri != null) {
            throw TrackUnavailable("此歌曲不能使用自定义音源")
        }
        if (preference.sourceMode == PlaybackSourceMode.Official) {
            throw TrackUnavailable("当前音源模式仅允许官方音源")
        }
        // Do not couple custom-source eligibility to the official account state:
        // LxSource validates the source's enabled state and network grant while
        // resolving the script, and the checks below validate its returned
        // source identity and complete-audio proof.
        val allowed = customPlatforms()
        if (exactProvider != null && exactProvider !in allowed) throw TrackUnavailable("所选自定义音源平台已停用")
        if (allowed.isEmpty()) throw TrackUnavailable("没有启用可匹配的自定义音源平台")
        val origin = PlaybackOrigin(
            original, PlaybackAttempt.Custom, scriptId = script, customProvider = exactProvider,
            requestedQuality = preference.quality, requestedToken = exactToken, customPlatforms = allowed,
            resourceDiscovery = resourceDiscovery, requestPriority = requestPriority, sharedRequestPriority = sharedRequestPriority,
            resourceIdentity = requiredResourceIdentity, requestContext = requestContext,
            verification = verification,
        )
        val resource = runInterruptible(io) { stream(origin, preference, RejectedAudio()) }
        val actualPlatform = resource.audio.sourcePlatform?.let(CustomSourceScript::provider)
            ?: resource.origin.customProvider
        // Identity, platform, token and resource identity are always checked here. Only the media
        // proof may be deferred to playback, and only for an ordinary playback request whose source
        // still declares a tier nobody has disproved.
        val declaredFast = verification == AudioVerificationPolicy.Fast &&
            fastResolutionAllowed(verification, resource.audio.sourceId, resource.audio.declaredQuality,
                resource.audio.sourceRevision, resource.audio.sourcePlatform)
        if (resource.origin.scriptId != script || resource.audio.sourceId != script ||
            resource.audio.matchedTrackId.isNullOrBlank() || actualPlatform !in allowed ||
            exactProvider != null && actualPlatform != exactProvider ||
            exactToken != null && resource.audio.requestedToken != exactToken ||
            requiredResourceIdentity != null && resource.facts().resourceIdentity != requiredResourceIdentity ||
            !resource.audio.isFullFor(original, requireProof = !declaredFast) ||
            declaredFast && !resource.audio.trustedForPlayback) {
            throw TrackUnavailable("自定义音源没有返回所选平台上可核验的同一录音整曲")
        }
        return resource.copy(
            origin = resource.origin.copy(
                resourceIdentity = resource.facts().resourceIdentity ?: requiredResourceIdentity,
                requestContext = requestContext ?: resource.origin.requestContext,
            ),
            account = null, accountRevision = null, preference = preference,
        )
    }

    private fun checkAccount(provider: MusicProvider, expected: PlaybackAccount) {
        if (expected != PlaybackStreams.accountRevision(provider)) throw TrackUnavailable("播放账号已切换")
    }
}

internal fun OfficialAudio.isFullFor(track: Track, requireProof: Boolean): Boolean =
    !preview && (durationMs == null || track.duration <= 0 || PlaybackDuration.matches(track.duration, durationMs)) &&
        (!requireProof || verified)

/** As in QualityRace.Goal, the highest stop accepts Hi-Res (the ceiling of many
 * sources), whereas the explicit master stop keeps looking for a master. */
internal fun playbackQualityTargetSatisfied(preference: PlaybackPreference, actual: AudioQuality?): Boolean = when {
    preference.preferSpatialAudio -> actual == AudioQuality.Spatial
    preference.highest -> AudioQuality.HiRes.fulfilledBy(actual)
    else -> preference.quality.fulfilledBy(actual)
}

internal fun comparePlaybackQuality(preference: PlaybackPreference, first: AudioQuality?, second: AudioQuality?): Int {
    compareValues(
        if (playbackQualityTargetSatisfied(preference, first)) 0 else 1,
        if (playbackQualityTargetSatisfied(preference, second)) 0 else 1,
    ).takeIf { it != 0 }?.let { return it }
    compareValues(
        if (preference.preferSpatialAudio && first == AudioQuality.Spatial) 0 else 1,
        if (preference.preferSpatialAudio && second == AudioQuality.Spatial) 0 else 1,
    ).takeIf { it != 0 }?.let { return it }
    return compareValues(audioRank(second), audioRank(first))
}

internal fun playbackQualityComparator(preference: PlaybackPreference): Comparator<ResolvedPlayback> =
    Comparator<ResolvedPlayback> { first, second ->
        comparePlaybackQuality(preference, first.audio.quality, second.audio.quality)
    }.thenByDescending { it.audio.specification?.sampleRate ?: 0 }
        .thenByDescending { it.audio.specification?.bitsPerSample ?: 0 }
        .thenByDescending { it.audio.specification?.channels ?: 0 }
        .thenByDescending { it.audio.bitrate ?: 0 }

internal fun playbackFailureMessage(error: Exception): String = when (error) {
    is PluginFailure -> pluginProblem(error)
    is PlaybackResolutionFailure -> error.routeIssue?.explanation ?: error.localizedMessage ?: "无法播放"
    is CustomSourceApprovalRequired, is CustomSourceAccessDenied, is TrackUnavailable,
    is LxRequestTimeout, is NotAnLxScript, is LxScriptException, is LxEngineFault, is LxServiceLimit, is LxServiceCoolingDown, is LxServiceUnavailable, is LxQueryCancelled, is AudioProbeFailure -> error.localizedMessage ?: "无法播放"
    is java.net.SocketTimeoutException -> "连接超时"
    is java.net.UnknownHostException -> "域名解析失败"
    else -> "音频请求失败"
}
