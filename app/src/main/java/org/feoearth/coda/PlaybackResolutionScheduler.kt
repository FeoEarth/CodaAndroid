// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Semaphore

internal enum class ResolutionPriority { Playback, Prefetch }

/**
 * The lookup request that produced a resolution, so a later playback confirmation can be written
 * back onto exactly the entry that request created.
 */
internal data class ResolutionRequest(
    val track: Track, val preference: PlaybackPreference, val alternates: Boolean, val aggregate: Boolean,
    val verification: AudioVerificationPolicy,
)

/** Serializes prefetch lookups and atomically hands verified results to playback. */
internal class PlaybackResolutionScheduler(
    private val routing: PlaybackRouting,
    private val customSources: () -> List<CustomAudioSource> = { emptyList() },
    parent: Job = SupervisorJob(),
    io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val configuration: () -> List<Any> = { emptyList() },
    private val sourceRevision: (String) -> String? = { null },
    private val staleDelayMs: Long = 750,
    private val beforeStaleCancel: () -> Unit = {},
) : AutoCloseable {
    private data class Key(
        val provider: MusicProvider?, val trackId: String, val content: ContentIdentity, val preference: PlaybackPreference,
        val alternates: Boolean, val aggregate: Boolean, val configuration: Any,
        val verification: AudioVerificationPolicy,
        val epoch: Long,
    )

    private class Shared(
        val result: Deferred<ResolvedPlayback>,
        val promotion: CompletableDeferred<Unit>,
        val requestPriority: LxRequestPriorityState,
    ) {
        var waiters = 0
        var outcome: Result<ResolvedPlayback>? = null
        var committed = false
    }

    private class Stored(val playback: ResolvedPlayback, val expiresAtMs: Long)

    private val scope = CoroutineScope(SupervisorJob(parent) + io)
    private val prefetchPermits = Semaphore(1)
    private val inFlight = HashMap<Key, Shared>()
    private val resolved = LinkedHashMap<Key, Stored>()
    // Instances reported as failed at playback time; never re-cached if an in-flight
    // commit for the same instance lands after the invalidation.
    private val rejected: MutableSet<ResolvedPlayback> =
        java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    private val cancellations = ConcurrentHashMap<Shared, Job>()
    private var closed = false

    fun covers(
        track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean = false,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    ): Boolean {
        val key = key(track, preference, alternates, aggregate, verification)
        return synchronized(this) {
            inFlight[key]?.takeIf { it.result.isCompleted || it.result.isCancelled }?.let { commitLocked(key, it) }
            freshLocked(key) != null || inFlight[key]?.let { !it.result.isCompleted && !it.result.isCancelled } == true
        }
    }

    suspend fun resolve(
        track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean = false,
        priority: ResolutionPriority, requestContext: PlaybackRequestContext? = null,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    ): ResolvedPlayback {
        try {
            return resolveOnce(track, preference, alternates, aggregate, priority, requestContext, verification)
        } catch (error: PlaybackResolutionFailure) {
            // A foreground waiter may join after prefetch has already filtered out all candidates.
            // Re-enter the shared scheduler once, only if no audio request was possible.
            if (priority != ResolutionPriority.Playback || error.routeIssue != PlaybackRouteIssue.PrefetchRestricted) throw error
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            return resolveOnce(track, preference, alternates, aggregate, priority, requestContext, verification)
        }
    }

    private suspend fun resolveOnce(
        track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean,
        priority: ResolutionPriority, requestContext: PlaybackRequestContext?, verification: AudioVerificationPolicy,
    ): ResolvedPlayback {
        val key = key(track, preference, alternates, aggregate, verification)
        val shared = synchronized(this) {
            if (closed) throw CancellationException("音源调度器已关闭")
            inFlight[key]?.takeIf { it.result.isCompleted || it.result.isCancelled }?.let { commitLocked(key, it) }
            // A verified resource stays reusable for its whole validity window, whether this
            // caller joined the in-flight lookup or arrived after it had already committed.
            freshLocked(key)?.let { return it.playback }
            val shared = inFlight.getOrPut(key) {
                val promotion = CompletableDeferred<Unit>()
                val initialPriority = if (priority == ResolutionPriority.Playback) LxRequestPriority.Playback else LxRequestPriority.Probe
                val requestPriority = LxRequestPriorityState(initialPriority)
                lateinit var created: Shared
                val deferred = scope.async(CodaLogger.context(), start = CoroutineStart.LAZY) {
                    suspend fun run() = routing.resolve(track, preference, alternates, aggregatePlayback = aggregate,
                        requestContext = requestContext, promotion = promotion, requestPriority = requestPriority,
                        verification = verification, resolutionPriority = priority)
                    try {
                        val value = if (initialPriority == LxRequestPriority.Playback ||
                            requestPriority.current() == LxRequestPriority.Playback) run() else {
                            var permit = false
                            val acquisition = async {
                                prefetchPermits.acquire()
                                permit = true
                            }
                            try {
                                kotlinx.coroutines.selects.select<Unit> {
                                    promotion.onAwait { }
                                    acquisition.onAwait { }
                                }
                                acquisition.cancel()
                                acquisition.join()
                                run()
                            } finally {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                                    acquisition.cancel()
                                    acquisition.join()
                                    if (permit) prefetchPermits.release()
                                }
                            }
                        }
                        if (!isActive) throw CancellationException("查询已取消")
                        synchronized(this@PlaybackResolutionScheduler) { created.outcome = Result.success(value) }
                        value
                    } catch (error: Throwable) {
                        synchronized(this@PlaybackResolutionScheduler) { created.outcome = Result.failure(error) }
                        throw error
                    }
                }
                created = Shared(deferred, promotion, requestPriority)
                deferred.invokeOnCompletion {
                    synchronized(this@PlaybackResolutionScheduler) { commitLocked(key, created) }
                }
                created
            }
            if (priority == ResolutionPriority.Playback) {
                // This state is also used by the queued Lx request scheduler, not only by the custom-source gate.
                shared.requestPriority.promote(LxRequestPriority.Playback)
                shared.promotion.complete(Unit)
            }
            shared.waiters++
            cancellations.remove(shared)?.cancel()
            shared
        }
        shared.result.start()
        try {
            val value = shared.result.await()
            // Success, failure and cancellation all finish through the same identity-checked commit.
            synchronized(this) { commitLocked(key, shared) }
            return value
        } catch (error: Throwable) {
            synchronized(this) { if (shared.result.isCompleted) commitLocked(key, shared) }
            throw error
        } finally {
            val idle = synchronized(this) { --shared.waiters == 0 }
            if (idle) {
                cancellations[shared]?.cancel()
                val cleanup = scope.launch {
                    // Keep a momentarily abandoned lookup joinable across a rapid track change.
                    // A genuinely stale queue still cancels it before another paid request is made.
                    delay(staleDelayMs)
                    val stale = synchronized(this@PlaybackResolutionScheduler) {
                        if (shared.waiters == 0 && inFlight[key] === shared && !shared.result.isCompleted) {
                            true
                        } else false
                    }
                    if (stale) {
                        // Hooks and Deferred cancellation can run arbitrary completion work. Keep
                        // both outside the scheduler monitor so a playback takeover can promote or
                        // join this request without waiting for stale cleanup.
                        beforeStaleCancel()
                        val stillStale = synchronized(this@PlaybackResolutionScheduler) {
                            shared.waiters == 0 && inFlight[key] === shared && !shared.result.isCompleted
                        }
                        if (stillStale) {
                            shared.result.cancel(CancellationException("预查找已过时"))
                            synchronized(this@PlaybackResolutionScheduler) { commitLocked(key, shared) }
                        }
                    }
                }
                cancellations[shared] = cleanup
                cleanup.invokeOnCompletion { cancellations.remove(shared, cleanup) }
            }
        }
    }

    fun invalidate() = synchronized(this) { resolved.clear() }

    /**
     * Writes a playback confirmation back onto the uninspected entry that produced it.
     *
     * Only the entry of exactly the request [request] names may receive it: its lookup key already
     * isolates the account, the authorization and source revision and the request configuration,
     * and the entry itself must still be the very same resource — same recording, address, source
     * identity, token, resource identity and serving account. A song id and an address alone never
     * justify a write-back, and only the confirmed media is written onto the entry, so it can
     * never inherit another request's resource.
     */
    fun confirm(observed: ResolvedPlayback, confirmed: ResolvedPlayback, request: ResolutionRequest?): Boolean =
        synchronized(this) {
            if (request == null) return@synchronized false
            val key = key(request.track, request.preference, request.alternates, request.aggregate, request.verification)
            val stored = resolved[key] ?: return@synchronized false
            val candidate = stored.playback
            if (candidate.audio.verification.inspected || !candidate.sameResourceAs(observed)) return@synchronized false
            resolved[key] = Stored(candidate.copy(audio = confirmed.audio), stored.expiresAtMs)
            true
        }

    /**
     * Whether [other] is the very same resource as this one: the same recording, address, source
     * identity, revision, token, resource identity and serving account.
     */
    private fun ResolvedPlayback.sameResourceAs(other: ResolvedPlayback): Boolean {
        val first = audio
        val second = other.audio
        return origin.track.id == other.origin.track.id &&
            origin.track.playbackProvider == other.origin.track.playbackProvider &&
            origin.scriptId == other.origin.scriptId &&
            origin.customProvider == other.origin.customProvider &&
            origin.attempt == other.origin.attempt &&
            origin.resourceDiscovery == other.origin.resourceDiscovery &&
            first.url == second.url &&
            first.sourceId == second.sourceId &&
            first.sourcePlatform == second.sourcePlatform &&
            first.sourceRevision == second.sourceRevision &&
            first.matchedTrackId == second.matchedTrackId &&
            first.requestedToken == second.requestedToken &&
            first.requestedQuality == second.requestedQuality &&
            first.declaredQuality == second.declaredQuality &&
            first.expiresAtMs == second.expiresAtMs &&
            audioResourceIdentity(first) == audioResourceIdentity(second) &&
            servingAccountFingerprint() == other.servingAccountFingerprint()
    }

    private fun ResolvedPlayback.servingAccountFingerprint(): String {
        val provider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.track.playbackProvider
        return (accountRevision ?: PlaybackStreams.accountRevision(provider)).cacheFingerprint()
    }

    /** Evicts [failed] wherever it is cached, without needing its original request key. */
    fun invalidateFailed(failed: ResolvedPlayback): Boolean = synchronized(this) {
        rejected += failed
        while (rejected.size > MAX_RESOLVED) rejected.remove(rejected.first())
        val keys = resolved.filterValues { it.playback === failed }.keys
        keys.forEach { resolved.remove(it) }
        keys.isNotEmpty()
    }

    /**
     * Precisely evicts one cached resource, e.g. after actual playback failure or when the
     * resource is known to have expired early. When [failed] is given, only that exact
     * instance is evicted, so a newer resource cached in the meantime is preserved, and the
     * failed instance can never be re-cached by a late in-flight commit. Configuration,
     * account, authorization, source-revision and quality changes already produce a
     * different key, so they never observe the stale entry.
     */
    fun invalidate(
        track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean = false,
        failed: ResolvedPlayback? = null,
        verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    ): Boolean = synchronized(this) {
        val key = key(track, preference, alternates, aggregate, verification)
        if (failed != null) {
            rejected += failed
            while (rejected.size > MAX_RESOLVED) rejected.remove(rejected.first())
            if (resolved[key]?.playback !== failed) return@synchronized false
        }
        resolved.remove(key) != null
    }

    fun invalidateAccounts(providers: Set<MusicProvider>) {
        if (providers.isEmpty()) return
        val stale = synchronized(this) {
            resolved.entries.removeAll { (_, stored) ->
                stored.playback.authorityProvider() in providers && !stored.playback.hasCurrentAuthority()
            }
            val keys = inFlight.keys.filter { key ->
                key.provider in providers && key.epoch != PlaybackAccounts.version(key.provider).epoch &&
                    key.preference.sourceMode != PlaybackSourceMode.ThirdParty
            }
            keys.mapNotNull { inFlight.remove(it)?.result }
        }
        stale.forEach { it.cancel(CancellationException("播放账号已变更")) }
    }

    override fun close() {
        val pending = synchronized(this) {
            if (closed) return
            closed = true
            resolved.clear()
            val results = inFlight.values.map { it.result }
            inFlight.clear()
            results
        }
        pending.forEach { it.cancel(CancellationException("播放服务已销毁")) }
        cancellations.values.forEach(Job::cancel)
        cancellations.clear()
        scope.cancel()
    }

    private fun commitLocked(key: Key, shared: Shared) {
        if (shared.committed || inFlight[key] !== shared) return
        shared.committed = true
        inFlight.remove(key)
        if (!closed && shared.result.isCompleted && !shared.result.isCancelled) {
            shared.outcome?.getOrNull()?.takeIf { it.reusable() }?.let { rememberLocked(key, it) }
        }
    }

    /** Signed resources expire at their own deadline; unknown expiry is deliberately short-lived. */
    private fun freshLocked(key: Key): Stored? {
        val stored = resolved[key] ?: return null
        if (stored.playback in rejected || stored.expiresAtMs <= System.currentTimeMillis() || !stored.playback.reusable()) {
            resolved.remove(key)
            return null
        }
        return stored
    }

    private fun rememberLocked(key: Key, value: ResolvedPlayback) {
        if (value in rejected) return
        val now = System.currentTimeMillis()
        val expiresAt = minOf(now + MAX_REUSE_MS,
            value.audio.expiresAtMs?.minus(RESOURCE_EXPIRY_MARGIN_MS) ?: Long.MAX_VALUE,
            playbackResourceExpiryMs(value.audio.url)?.minus(RESOURCE_EXPIRY_MARGIN_MS) ?: Long.MAX_VALUE)
        if (expiresAt <= now) return
        resolved[key] = Stored(value, expiresAt)
        while (resolved.size > MAX_RESOLVED) resolved.remove(resolved.keys.first())
    }

    private fun key(
        track: Track, preference: PlaybackPreference, alternates: Boolean, aggregate: Boolean,
        verification: AudioVerificationPolicy,
    ): Key = Key(
        track.playbackProvider, track.id, track.contentIdentity, preference, alternates, aggregate,
        // Each account/authorization and source revision gets an isolated result.
        configurationFingerprint() + listOf(PlaybackStreams.accountRevision(track.playbackProvider).cacheFingerprint(), requestContextFingerprint(preference)),
        // An uninspected resource must never be handed to a caller that asked for a verified one.
        verification, PlaybackAccounts.version(track.playbackProvider).epoch,
    )

    /**
     * Everything that decides which sources may answer a request.
     *
     * A lookahead window that was planned before the sources, their versions or their revisions
     * changed must not keep waiting on the old plan, so callers fold this into their own window
     * identity and re-plan as soon as it changes.
     */
    fun configurationFingerprint(): List<Any> =
        configuration() + PluginHub.providers(matching = true).map { it.sourceId to PluginHub.revision(it) } +
            customSources().map { source -> listOf(source.id, source.version, sourceRevision(source.id)) }

    private fun requestContextFingerprint(preference: PlaybackPreference): Any =
        listOf(preference.sourceMode, preference.exact, preference.highest, preference.preferSpatialAudio)

    companion object {
        private const val MAX_RESOLVED = 24
        const val MAX_REUSE_MS = 30_000L
        private const val RESOURCE_EXPIRY_MARGIN_MS = 30_000L
    }
}

internal fun ResolvedPlayback.reusable(): Boolean {
    // This is the short-term playback-address cache, not the verified resource cache: a resource
    // whose claim is still uninspected may be reused here, and is confirmed by the player itself.
    // It stops being reusable the moment its source's claim for that tier is disproved.
    if (!stillServable(AudioVerificationPolicy.Fast) || origin.local || offline) return false
    if (origin.attempt == PlaybackAttempt.Preview) return false
    if (audio.durationMs != null && origin.track.duration > 0 && !PlaybackDuration.matches(origin.track.duration, audio.durationMs)) return false
    if (preference != null && preference.exact && !playbackQualityTargetSatisfied(preference, audio.quality)) return false
    if (audio.sourceRevision.isNullOrBlank() != origin.scriptId.isNullOrBlank()) return false
    if (origin.scriptId != null && origin.resourceDiscovery && origin.customProvider == null) return false
    if (!hasCurrentAuthority()) return false
    if (audio.specification?.hasDecoder() == false) return false
    if (audio.expiresAtMs?.let { it <= System.currentTimeMillis() } == true) return false
    if (playbackResourceExpiryMs(audio.url)?.let { it <= System.currentTimeMillis() } == true) return false
    return audio.url.scheme in setOf("http", "https") && audio.url.host != null
}

/** Returns epoch milliseconds for common signed URL expiry fields, without guessing one for unknown URLs. */
internal fun playbackResourceExpiryMs(uri: java.net.URI): Long? = uri.rawQuery?.split('&')?.firstNotNullOfOrNull { field ->
    val name = field.substringBefore('=').lowercase()
    if (name !in setOf("exp", "expires", "expire", "expire_at", "expiration")) return@firstNotNullOfOrNull null
    val raw = field.substringAfter('=', "").takeIf { it.isNotEmpty() } ?: return@firstNotNullOfOrNull null
    val decoded = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
    decoded.toLongOrNull()?.let { value ->
        when {
            value <= 0 -> 0L
            value < 10_000_000_000L -> value * 1_000L
            else -> value
        }
    }
}
