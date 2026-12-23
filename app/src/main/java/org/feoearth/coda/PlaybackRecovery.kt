// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class PlaybackAttempt { Official, Refresh, Custom, Plugin, Preview }

internal fun Track.canMatchPlaybackSource() = localUri == null && !privateCloud && playbackProvider != null && duration > 0 && artist.isNotBlank() && title.isNotBlank()

internal fun Track.canPlayOfficialPreview() = !privateCloud && localUri == null &&
    playbackProvider?.previewOnly() == true

internal data class StreamRecovery(
    val target: PlaybackOrigin? = null, val rejected: Map<PlaybackOrigin, RejectedAudio> = emptyMap(),
    val refreshed: Set<PlaybackOrigin> = emptySet(), val exhausted: Set<PlaybackOrigin> = emptySet(),
    val retriedUnresolved: Boolean = false, val customTarget: PlaybackOrigin? = null,
    val playbackPreference: PlaybackPreference? = null,
    /** Bounded automatic retries consumed by temporary lookup failures (timeout, network, rate limit...). */
    val transientRetries: Int = 0,
    // PlaybackOrigin includes the per-attempt request context. A replacement
    // gets a new context but must not get a new HTTP recovery budget.
    val pluginAddressRetried: Boolean = false,
    // A previously observed platform asset is a first choice on a new playback
    // occurrence. A user-selected resource, local file or LX token remains exact.
    val allowSourceFallback: Boolean = false,
) {
    fun playbackPreferenceOr(fallback: PlaybackPreference): PlaybackPreference = playbackPreference ?: fallback

    // A successfully reselected stream has its own identity on subsequent range opens.
    val requiredTarget get() = target.takeUnless { allowSourceFallback }

    /** A mode change starts a fresh source search, without resetting retry budgets. */
    fun forMode(mode: PlaybackSourceMode): StreamRecovery {
        if ((playbackPreference == null || playbackPreference.sourceMode == mode) &&
            (target == null || mode.allowsSource(target.foreignTrack != null)) &&
            (customTarget == null || mode != PlaybackSourceMode.Official)) return this
        return copy(target = null, customTarget = null, playbackPreference = null, allowSourceFallback = false)
    }

    fun afterPluginHttpFailure(stream: ResolvedPlayback, status: Int): RecoveryAction? {
        if (pluginAddressRetried || status !in setOf(403, 404, 408, 410, 416, 500, 502, 503, 504)) return null
        return copy(pluginAddressRetried = true).afterFailure(stream, refresh = true)
    }

    fun afterFailure(stream: ResolvedPlayback, refresh: Boolean): RecoveryAction? {
        val origin = stream.origin
        val refreshAddress = refresh && origin !in refreshed && origin.scriptId == null
        val prior = rejected[origin] ?: RejectedAudio()
        val rejects = if (refreshAddress) prior else prior.without(stream.audio)
        val depleted = !refreshAddress && (rejects == prior || rejects.variants.size > 12 || origin.scriptId != null)
        if (depleted && origin in exhausted) return null
        val retry = origin.takeUnless { depleted || origin.scriptId != null }
        return RecoveryAction(copy(target = retry,
            allowSourceFallback = retry?.resourceIdentity != null && !stream.manual && !stream.offline &&
                !origin.local && !origin.resourceDiscovery && origin.requestedToken == null &&
                stream.preference?.exact != true && origin.track.isPublicRecording(),
            customTarget = origin.takeIf { origin.scriptId != null && origin !in exhausted },
            rejected = rejected + (origin to rejects), refreshed = refreshed + origin,
            exhausted = if (depleted) exhausted + origin else exhausted,
            playbackPreference = stream.preference ?: playbackPreference), refreshAddress)
    }
}

/** First try to renew the same asset. Only a definitive miss can start another
 * search. No speculative LX request is made while a renewal might succeed. */
internal suspend fun PlaybackRouting.resolveReplacement(
    track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean,
    recovery: StreamRecovery?, requestContext: PlaybackRequestContext?, verification: AudioVerificationPolicy,
): ResolvedPlayback {
    val target = recovery?.target
    val exhausted = recovery?.exhausted.orEmpty()
    suspend fun search(retry: PlaybackOrigin?, excluded: Set<PlaybackOrigin>) = resolve(
        track, preference, alternates, aggregatePlayback = aggregate,
        retry = retry?.copy(requestedQuality = preference.quality),
        rejected = recovery?.rejected.orEmpty(), exhausted = excluded,
        requestContext = requestContext, verification = verification,
    )
    val miss = try {
        return search(target, exhausted)
    } catch (failure: PlaybackResolutionFailure) { failure }
    if (target == null || !recovery.allowSourceFallback || preference.exact ||
        miss.kind != PlaybackFailureKind.Unavailable || terminalRequestFailure(miss)) throw miss
    currentCoroutineContext().ensureActive()
    val replacement = try {
        search(null, exhausted + target)
    } catch (next: PlaybackResolutionFailure) {
        throw PlaybackResolutionFailure(miss.failures + next.failures, miss.kinds + next.kinds,
            miss.causes + next.causes, routeIssue = next.routeIssue, deferredProviders = next.deferredProviders)
    }
    return replacement.copy(previousFailures = miss.failures + replacement.previousFailures)
}

internal data class RecoveryAction(val state: StreamRecovery, val refreshAddress: Boolean)

internal fun SourceResume.playbackSelection(): PlaybackSelection.Script? =
    if (kind == SourceResumeKind.Playback && sourceId.isNotBlank()) {
        PlaybackSelection.Script(sourceId, customProvider, requestedQuality, requestedToken, resourceDiscovery, resourceIdentity)
    } else null

internal fun SourceResume.matchesPlaybackContext(
    trackId: String?, resourceId: String?, queueSlotId: String?, latestRequestId: String?,
): Boolean {
    val context = requestContext ?: return false
    return kind == SourceResumeKind.Playback && this.trackId != null && this.trackId == trackId &&
        context.resourceId == resourceId && context.queueSlotId == queueSlotId &&
        latestRequestId != null && context.requestId == latestRequestId
}

internal const val PLAYBACK_TRANSIENT_RETRY_LIMIT = 2

private fun terminalRequestFailure(error: Throwable?): Boolean {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    fun visit(current: Throwable?, depth: Int): Boolean {
        if (current == null || depth > 8 || !seen.add(current)) return false
        if (current is kotlinx.coroutines.CancellationException || current is LxQueryCancelled ||
            current is PluginFailure && current.code == "cancelled") return true
        if (current is PlaybackResolutionFailure && current.causes.values.any { visit(it, depth + 1) }) return true
        return visit(current.cause, depth + 1)
    }
    return visit(error, 0)
}

private fun serviceCooldownMs(error: Throwable?): Long {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    fun visit(current: Throwable?, depth: Int): Long {
        if (current == null || depth > 8 || !seen.add(current)) return 0L
        val direct = when (current) {
            is LxServiceLimit -> LxServiceCooldown.remainingMs(current.origin)
            is LxServiceCoolingDown -> LxServiceCooldown.remainingMs(current.origin)
            else -> 0L
        }
        val nested = if (current is PlaybackResolutionFailure)
            current.causes.values.maxOfOrNull { visit(it, depth + 1) } ?: 0L else 0L
        return maxOf(direct, nested, visit(current.cause, depth + 1))
    }
    return visit(error, 0)
}

/** Backoff before the n-th (0-based) automatic retry of a temporarily failed lookup. */
internal fun playbackRetryDelayMs(
    retry: Int,
    kind: PlaybackFailureKind,
    error: Throwable? = null,
): Long {
    val serviceHold = serviceCooldownMs(error)
    return maxOf(
        (if (kind == PlaybackFailureKind.RateLimited) 4_000L else 800L) shl retry.coerceIn(0, 3),
        serviceHold,
    )
}

/**
 * Decide the next automatic step after a source failure. Temporary failures are retried
 * (bounded, with backoff) on the full-audio route; only a definitive "no full audio" result
 * may fall back to the owning platform's preview, and never in custom-source-only mode.
 */
internal fun nextRecoveryAttempt(
    current: PlaybackAttempt, prior: StreamRecovery, reason: Throwable?,
    sourceMode: PlaybackSourceMode, canPreview: Boolean,
    owningPlatformLabel: String? = null,
): PlaybackAttempt? {
    val kind = classifyPlaybackFailure(reason)
    if (current == PlaybackAttempt.Preview || kind == PlaybackFailureKind.Cancelled) return null
    // Cancellation and replacement are terminal for this operation, not retryable failures.
    if (terminalRequestFailure(reason)) return null
    if (kind.transient && prior.transientRetries < PLAYBACK_TRANSIENT_RETRY_LIMIT) {
        return if (current == PlaybackAttempt.Custom) PlaybackAttempt.Custom else PlaybackAttempt.Refresh
    }
    if (current == PlaybackAttempt.Official && !prior.retriedUnresolved && reason !is PlaybackResolutionFailure &&
        kind == PlaybackFailureKind.Unavailable) return PlaybackAttempt.Refresh
    if (reason is PlaybackResolutionFailure && reason.kinds.values.any {
        it == PlaybackFailureKind.Authorization || it == PlaybackFailureKind.Integrity
    }) return null
    val ownerUnavailable = when (reason) {
        is TrackUnavailable -> true
        is PlaybackResolutionFailure -> if (owningPlatformLabel != null)
            reason.kinds[owningPlatformLabel] == PlaybackFailureKind.Unavailable
        else reason.kinds.isNotEmpty() && reason.kinds.values.all { it == PlaybackFailureKind.Unavailable }
        else -> false
    }
    val retriesExhausted = kind.transient && prior.transientRetries >= PLAYBACK_TRANSIENT_RETRY_LIMIT
    val fullStreamUnavailable = kind == PlaybackFailureKind.Unavailable || (retriesExhausted && ownerUnavailable)
    // A refresh or an exhausted transient race may establish that the owning platform has no full audio.
    if (!fullStreamUnavailable || !ownerUnavailable || current !in setOf(PlaybackAttempt.Official, PlaybackAttempt.Refresh) ||
        sourceMode == PlaybackSourceMode.ThirdParty || !canPreview) return null
    return PlaybackAttempt.Preview
}
