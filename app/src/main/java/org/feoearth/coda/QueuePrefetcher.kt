// SPDX-License-Identifier: AGPL-3.0-or-later
// Bounded upcoming-queue audio data prefetcher adapted from Coda's QueuePrefetcher.swift.
package org.feoearth.coda

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class QueuePrefetchLimits(
    val maxTracks: Int = 2,
    val maxWindowBytes: Long = 40L * 1024 * 1024,
    val maxPerTrackBytes: Long = 32L * 1024 * 1024,
) {
    fun window(tracks: List<Track>): List<Track> = tracks.take(maxTracks.coerceAtLeast(0))
}

internal data class QueuePrefetchRequest(
    val currentTrackId: String,
    val upcoming: List<Track>,
    val preference: PlaybackPreference,
    val pendingDownloadTrackIds: Set<String> = emptySet(),
    /** One flag per [upcoming] entry; duplicate tracks may have different playback intents. */
    val aggregateIntents: List<Boolean> = emptyList(),
    /** How much of the current track is left, when it is known; null only before playback reports it. */
    val currentRemainingMs: Long? = null,
    val resources: List<String?>? = null,
) {
    private val accounts = PlaybackAccounts.updates.value

    /** Two requests represent the same prefetch window if track/queue/quality match, ignoring pending download set churn. */
    fun sameWindowAs(other: QueuePrefetchRequest?): Boolean =
        other != null &&
            currentTrackId == other.currentTrackId &&
            upcoming.map(Track::id) == other.upcoming.map(Track::id) &&
            aggregateIntents == other.aggregateIntents &&
            preference == other.preference &&
            (accounts === other.accounts || preference.sourceMode == PlaybackSourceMode.ThirdParty ||
                upcoming.none { accounts[it.playbackProvider] != other.accounts[it.playbackProvider] })

    fun aggregateFor(track: Track): Boolean {
        val index = upcoming.indexOfFirst { it === track }
        return index >= 0 && aggregateAt(index)
    }

    fun aggregateAt(index: Int): Boolean = aggregateIntents.getOrElse(index) { false }
}

private suspend inline fun <T> QueuePrefetchRequest.tracedPrefetch(index: Int, crossinline work: suspend () -> T): T {
    if (!CodaLogger.enabled(LogLevel.ERROR)) return work()
    val resource = resources?.getOrNull(index) ?: return work()
    val trace = CodaLogger.child(PlaybackTimeline.traceFor(resource)) ?: return work()
    return kotlinx.coroutines.withContext(CodaLogger.context(trace)) { work() }
}

internal sealed class PrefetchTrackOutcome {
    data class AlreadyCached(val bytes: Long) : PrefetchTrackOutcome()
    data class Prefetched(val bytes: Long) : PrefetchTrackOutcome()
    data object Skipped : PrefetchTrackOutcome()
    data object WindowExhausted : PrefetchTrackOutcome()
    data object NetworkFailed : PrefetchTrackOutcome()
}

/**
 * Pure, testable execution engine for upcoming-queue audio prefetching.
 * Enforces window track/byte limits, generation fencing, pending-download skipping,
 * and network-failure window stopping.
 */
internal class QueuePrefetchEngine(
    private val limits: QueuePrefetchLimits = QueuePrefetchLimits(),
) {
    private val generation = AtomicInteger(0)
    private var activeRequest: QueuePrefetchRequest? = null
    private var pendingDownloads: Set<String> = emptySet()
    private data class VisitKey(val trackId: String, val aggregate: Boolean)
    private val visitedTrackIntents = LinkedHashSet<VisitKey>()
    private var currentTrackId: String? = null
    private val completedTrackIdsInternal = mutableListOf<String>()
    private var windowBytes: Long = 0L
    private var windowStopped: Boolean = false

    val completedTrackIds: List<String>
        @Synchronized get() = completedTrackIdsInternal.toList()

    @Synchronized
    fun beginWindow(next: QueuePrefetchRequest?): Int? {
        val pending = next?.pendingDownloadTrackIds.orEmpty()
        val pendingChanged = pending != pendingDownloads
        pendingDownloads = pending
        if (next != null && next.sameWindowAs(activeRequest)) {
            return if (pendingChanged && !windowStopped) generation.get() else null
        }
        val ticket = generation.incrementAndGet()
        activeRequest = next
        visitedTrackIntents.clear()
        completedTrackIdsInternal.clear()
        windowBytes = 0L
        windowStopped = false
        currentTrackId = next?.currentTrackId
        if (next == null) return null
        return ticket
    }

    @Synchronized
    fun cancel(): Int {
        val ticket = generation.incrementAndGet()
        activeRequest = null
        currentTrackId = null
        windowStopped = true
        return ticket
    }

    @Synchronized
    fun cancelIfCurrent(ticket: Int): Boolean {
        if (!isCurrent(ticket)) return false
        cancel()
        return true
    }

    fun isCurrent(ticket: Int): Boolean = generation.get() == ticket

    suspend fun runWindow(
        request: QueuePrefetchRequest,
        ticket: Int,
        isDownloaded: (Track) -> Boolean,
        prefetchOne: suspend (track: Track, remainingWindowBytes: Long, ticket: Int) -> PrefetchTrackOutcome,
    ) = runWindowWithAggregate(request, ticket, isDownloaded) { track, _, remaining, currentTicket ->
        prefetchOne(track, remaining, currentTicket)
    }

    suspend fun runWindowWithAggregate(
        request: QueuePrefetchRequest,
        ticket: Int,
        isDownloaded: (Track) -> Boolean,
        prefetchOne: suspend (track: Track, aggregate: Boolean, remainingWindowBytes: Long, ticket: Int) -> PrefetchTrackOutcome,
    ) {
        val windowSize = minOf(request.upcoming.size, limits.maxTracks.coerceAtLeast(0))
        for (index in 0 until windowSize) {
            val track = request.upcoming[index]
            val aggregate = request.aggregateAt(index)
            if (!isCurrent(ticket)) return
            val shouldVisit = synchronized(this) {
                if (windowStopped || !isCurrent(ticket)) return
                val visitKey = VisitKey(track.id, aggregate)
                if (track.id == currentTrackId || visitKey in visitedTrackIntents || track.id in pendingDownloads) false
                else {
                    visitedTrackIntents += visitKey
                    true
                }
            }
            if (!shouldVisit) continue
            if (isDownloaded(track)) continue
            val remaining = synchronized(this) { (limits.maxWindowBytes - windowBytes).coerceAtLeast(0L) }
            if (remaining <= 0L) {
                synchronized(this) { if (isCurrent(ticket)) windowStopped = true }
                return
            }
            val outcome = request.tracedPrefetch(index) { prefetchOne(track, aggregate, remaining, ticket) }
            when (outcome) {
                is PrefetchTrackOutcome.AlreadyCached -> {
                    synchronized(this) {
                        if (!isCurrent(ticket)) return
                        if (outcome.bytes > limits.maxWindowBytes - windowBytes) {
                            windowStopped = true
                            return
                        }
                        windowBytes += outcome.bytes.coerceAtLeast(0L)
                    }
                }
                is PrefetchTrackOutcome.Prefetched -> {
                    synchronized(this) {
                        if (!isCurrent(ticket)) return
                        windowBytes += outcome.bytes.coerceAtLeast(0L)
                        completedTrackIdsInternal += track.id
                    }
                }
                PrefetchTrackOutcome.WindowExhausted, PrefetchTrackOutcome.NetworkFailed -> {
                    synchronized(this) { if (isCurrent(ticket)) windowStopped = true }
                    return
                }
                PrefetchTrackOutcome.Skipped -> Unit
            }
        }
    }

    companion object {
        /**
         * Only prefetch audio bytes ahead of time on unmetered, unconstrained Wi-Fi
         * when the device is not in Power Saver mode (matches upstream QueuePrefetcher).
         */
        fun permits(network: DownloadNetworkState, powerSaveMode: Boolean): Boolean =
            network.connected && !network.metered && !network.constrained && !powerSaveMode

        fun canCacheTrack(byteCount: Long, cacheBudgetBytes: Long, maxPerTrackBytes: Long): Boolean {
            if (cacheBudgetBytes <= 0L) return false
            if (byteCount <= 0L) return true
            return byteCount <= maxPerTrackBytes && byteCount <= cacheBudgetBytes / 2L
        }

        fun maxPrefetchBytes(cacheBudgetBytes: Long, remainingWindowBytes: Long, maxPerTrackBytes: Long): Long =
            if (cacheBudgetBytes <= 0L || remainingWindowBytes <= 0L || maxPerTrackBytes <= 0L) 0L
            else minOf(maxPerTrackBytes, remainingWindowBytes, cacheBudgetBytes / 2L)
    }
}

@OptIn(UnstableApi::class)
internal class QueuePrefetchOperation(val job: Job) {
    private val monitor = Any()
    private var writer: CacheWriter? = null
    private var cancelled = false

    fun publish(candidate: CacheWriter): Boolean = synchronized(monitor) {
        if (cancelled || !job.isActive) false else {
            writer = candidate
            true
        }
    }

    fun clear(candidate: CacheWriter) = synchronized(monitor) {
        if (writer === candidate) writer = null
    }

    fun cancelWriter() {
        markCancelled()?.cancel()
    }

    fun cancel() {
        val owned = markCancelled()
        job.cancel()
        owned?.cancel()
    }

    private fun markCancelled(): CacheWriter? = synchronized(monitor) {
        cancelled = true
        val owned = writer
        writer = null
        owned
    }
}

@OptIn(UnstableApi::class)
internal class QueuePrefetcher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val preferences: android.content.SharedPreferences,
    private val audioCache: StreamingAudioCache,
    private val qishuiAudio: QishuiAudioCache,
    private val upstreamFactory: DataSource.Factory,
    private val routing: PlaybackRouting,
    private val limits: QueuePrefetchLimits = QueuePrefetchLimits(),
    /** Android network and offline state seams; production uses the real platform checks. */
    private val prefetchAllowedOverride: (() -> Boolean)? = null,
    private val offlineDownloadOverride: ((Track, PlaybackPreference) -> Boolean)? = null,
    /** Shared lookup owner; resolved resources are handed to playback instead of re-racing on track change. */
    private val scheduler: PlaybackResolutionScheduler? = null,
    /** Source lookups are tiny compared with audio bytes, so they also run on metered networks. */
    private val networkStateOverride: (() -> DownloadNetworkState)? = null,
    private val sourceLookupDelayMs: Long = SOURCE_LOOKUP_DELAY_MS,
    private val lookupRetryBaseMs: Long = LOOKUP_RETRY_BASE_MS,
) {
    private val lookupJob = AtomicReference<Job?>(null)
    private val lookupMonitor = Any()
    private var lookupState: LookupState? = null
    private val engine = QueuePrefetchEngine(limits)
    private val activeOperation = AtomicReference<QueuePrefetchOperation?>(null)

    /** How long one source lookup is expected to take, learned from the requests that really ran. */
    @Volatile
    private var lookupEstimateMs: Long = DEFAULT_LOOKUP_ESTIMATE_MS

    /**
     * Bookkeeping for one lookahead window.
     *
     * Only a resolution request that was really issued and really failed spends the retry budget:
     * a window the scheduler already covers, a track that is already downloaded, a lookup that is
     * still in flight and a window that needs no query at all cost nothing and must never push a
     * source towards its backoff. A resource that merely expired is a normal refresh, not a
     * failure, so it does not spend that budget either.
     */
    private class LookupState(val window: List<String>) {
        /** Resolution requests that were really issued and failed. */
        var failures: Int = 0
        var lastFailureAtMs: Long = 0L
        /** End of the grace period before this window is looked up. */
        var graceUntilMs: Long = 0L
        /** Set once the job leaves its grace period; a resolving lookup is never restarted. */
        var resolving: Boolean = false
    }

    fun update(request: QueuePrefetchRequest?) {
        if (request == null) {
            cancel()
            return
        }
        updateSourceLookups(request, remainingMs = request.currentRemainingMs)
        if (!(prefetchAllowedOverride?.invoke() ?: isPrefetchPermitted())) {
            cancelBytes()
            return
        }
        val ticket = engine.beginWindow(request) ?: return
        lateinit var operation: QueuePrefetchOperation
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // Byte warming also resolves a URL. Give the current decoder its initial head start
                // even on unmetered networks, unless the next track is already due.
                kotlinx.coroutines.delay(minOf(sourceLookupDelayMs, lookupDelayMs(request.currentRemainingMs)))
                engine.runWindowWithAggregate(
                    request = request,
                    ticket = ticket,
                    isDownloaded = { track -> isQualifyingOfflineDownload(track, request.preference) },
                    prefetchOne = { track, aggregate, remainingBytes, t ->
                        prefetchTrackBytes(track, request.preference, aggregate, remainingBytes, t, operation,
                            immediate = track === request.upcoming.firstOrNull())
                    },
                )
            } catch (cancelled: CancellationException) {
                operation.cancelWriter()
                throw cancelled
            } catch (failure: Exception) {
                operation.cancelWriter()
                if (engine.cancelIfCurrent(ticket)) LxLog.failure("prefetch", null, failure)
            }
        }
        operation = QueuePrefetchOperation(job)
        val previous = activeOperation.getAndSet(operation)
        previous?.cancel()
        job.invokeOnCompletion { activeOperation.compareAndSet(operation, null) }
        job.start()
    }

    /**
     * Progress-driven re-evaluation of the lookahead window, called while the current track plays.
     * A lookup that failed, was cancelled, or never ran is retried here; a window the scheduler
     * already covers costs no source request, so this never adds a paid request for a prepared
     * resource. [remainingMs] is how much of the current track is left, so the next resource is
     * prepared as late as the lead allows — a short-lived signed address stays valid until the next
     * track really needs it — and never later than the lookup itself may take.
     */
    fun refreshSourceLookups(request: QueuePrefetchRequest, remainingMs: Long) {
        updateSourceLookups(request, remainingMs)
    }

    /**
     * Queue-level source lookup, decoupled from audio byte buffering: resolves the next track
     * (and, on unmetered networks, the one after) through the shared scheduler. Failures are
     * dropped; playback performs its own lookup with full recovery.
     */
    private fun updateSourceLookups(request: QueuePrefetchRequest, remainingMs: Long?) {
        val scheduler = scheduler ?: return
        val network = networkStateOverride?.invoke() ?: DownloadManager.readNetworkState(context)
        if (!network.connected) { cancelSourceLookups(); return }
        val alternates = preferences.getBoolean("alternate-streams", true)
        val targets = request.upcoming.take(if (network.metered || network.constrained) 1 else 2)
            .withIndex()
            .filter { (_, track) ->
                track.id != request.currentTrackId && track.id !in request.pendingDownloadTrackIds &&
                    track.localUri == null && !track.privateCloud && track.playbackProvider != null
            }
            .distinctBy { (index, track) -> track.id to request.aggregateAt(index) }
        if (targets.isEmpty()) { cancelSourceLookups(); return }
        val window = listOf(request.currentTrackId) +
            targets.map { (index, track) -> "${track.id}:${request.aggregateAt(index)}" } + request.preference.toString() +
            scheduler.configurationFingerprint().toString() + "${network.metered}:${network.constrained}"
        // Coverage is decided before anything is scheduled or counted: a window the scheduler
        // already covers, a track that is already downloaded and a lookup that is already running
        // cost no request, so they must never spend a retry.
        val pending = targets.filter { (index, track) ->
            !isQualifyingOfflineDownload(track, request.preference) &&
                !scheduler.covers(track, request.preference, alternates, request.aggregateAt(index),
                    prefetchVerification(track, request.preference))
        }
        val now = System.currentTimeMillis()
        val delayMs = lookupDelayMs(remainingMs)
        var stale = false
        val state = synchronized(lookupMonitor) {
            val current = lookupState
            if (current != null && current.window == window) {
                if (lookupJob.get()?.isActive == true) {
                    // A lookup that already started resolving is never restarted: that would abandon
                    // a request and pay for it again. One still waiting out its grace period may be
                    // moved, which costs nothing because coverage is re-checked before resolving.
                    if (current.resolving || kotlin.math.abs(delayMs - (current.graceUntilMs - now)) <= LOOKUP_SETTLE_MS) return
                } else if (current.failures > 0 &&
                    (current.failures >= MAX_LOOKUP_FAILURES && now - current.lastFailureAtMs < MAX_LOOKUP_BACKOFF_MS ||
                        now - current.lastFailureAtMs < lookupBackoffMs(current.failures))) {
                    // Only a request that really failed spends the budget, and a source that keeps
                    // failing is retried on its own backoff instead of on every progress tick. A
                    // resource that merely expired is a normal refresh and never touches that budget.
                    return
                }
                current.graceUntilMs = now + delayMs
                current.resolving = false
                current
            } else {
                stale = current != null
                LookupState(window).also {
                    it.graceUntilMs = now + delayMs
                    lookupState = it
                }
            }
        }
        // The queue, the preference, the sources or the network moved on, so whatever the previous
        // window was waiting for is no longer what playback will need.
        if (stale) lookupJob.getAndSet(null)?.cancel()
        if (pending.isEmpty()) return
        lookupJob.getAndSet(null)?.cancel()
        lookupJob.set(scope.launch(Dispatchers.IO) {
            // Let the current track claim network and CPU before looking ahead, unless it is about to end.
            if (delayMs > 0L) kotlinx.coroutines.delay(delayMs)
            synchronized(lookupMonitor) { if (lookupState === state) state.resolving = true }
            for ((index, track) in pending) {
                val aggregate = request.aggregateAt(index)
                // Coverage is re-checked at the moment of the request: a window that became covered
                // while this job waited must not pay for a second lookup.
                if (scheduler.covers(track, request.preference, alternates, aggregate,
                        prefetchVerification(track, request.preference)) ||
                    isQualifyingOfflineDownload(track, request.preference)) continue
                val startedAt = System.currentTimeMillis()
                try {
                    request.tracedPrefetch(index) {
                        scheduler.resolve(track, request.preference, alternates,
                            aggregate = aggregate, priority = ResolutionPriority.Prefetch,
                            verification = prefetchVerification(track, request.preference))
                    }
                    observeLookupCost(System.currentTimeMillis() - startedAt)
                    synchronized(lookupMonitor) { if (lookupState === state) state.failures = 0 }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Only a request that really ran and failed spends a retry, so a covered window
                    // or a cancelled lookup never pushes a source towards its backoff.
                    synchronized(lookupMonitor) {
                        if (lookupState === state) {
                            state.failures += 1
                            state.lastFailureAtMs = System.currentTimeMillis()
                        }
                    }
                }
            }
        })
    }

    /**
     * When to prepare the next resource.
     *
     * The address is fetched as late as the lead allows, so a short-lived signature is still valid
     * when the next track needs it, and never later than the lookup itself is expected to take.
     * An unknown remaining time falls back to the short start-of-track grace.
     */
    private fun lookupDelayMs(remainingMs: Long?): Long = when {
        remainingMs == null || remainingMs == Long.MAX_VALUE -> sourceLookupDelayMs
        remainingMs <= 0L -> 0L
        else -> {
            // The scheduler starts its reuse clock at completion. Starting a normal lookup
            // more than one cache lifetime ahead can force a second race just before handoff.
            val lead = minOf(LOOKUP_LEAD_MS + lookupEstimateMs, PlaybackResolutionScheduler.MAX_REUSE_MS)
            (remainingMs - lead).coerceIn(0L, MAX_LOOKUP_DELAY_MS)
        }
    }

    private fun lookupBackoffMs(failures: Int): Long =
        minOf(MAX_LOOKUP_BACKOFF_MS, lookupRetryBaseMs shl (failures - 1).coerceIn(0, 8))

    private fun observeLookupCost(observedMs: Long) {
        val bounded = observedMs.coerceIn(0L, MAX_LOOKUP_ESTIMATE_MS)
        lookupEstimateMs = ((lookupEstimateMs * 3 + bounded) / 4).coerceIn(0L, MAX_LOOKUP_ESTIMATE_MS)
    }

    private fun cancelSourceLookups() {
        lookupJob.getAndSet(null)?.cancel()
        synchronized(lookupMonitor) { lookupState = null }
    }

    private fun cancelBytes() {
        engine.cancel()
        activeOperation.getAndSet(null)?.cancel()
    }

    fun cancel() {
        cancelSourceLookups()
        engine.cancel()
        activeOperation.getAndSet(null)?.cancel()
    }

    private fun isPrefetchPermitted(): Boolean {
        if (!audioCache.isEnabled()) return false
        val net = DownloadManager.readNetworkState(context)
        val powerSave = runCatching {
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)
        return QueuePrefetchEngine.permits(net, powerSave)
    }

    private fun isQualifyingOfflineDownload(track: Track, preference: PlaybackPreference): Boolean {
        offlineDownloadOverride?.let { return it(track, preference) }
        if (track.localUri != null || track.privateCloud) return true
        val provider = track.playbackProvider ?: return true
        val account = PlaybackStreams.accountRevision(provider)
        val offlineScope = OfflineScope.forAccount(provider, account.id) ?: return false
        val record = OfflineStore.obtain(context).record(offlineScope, track.id) ?: return false
        return PlaybackResourceResolver.offlineDownloadMeetsPreference(
            actual = record.meta.quality,
            requested = preference.quality,
            highest = preference.highest,
            provider = provider,
            offline = false,
        )
    }

    private suspend fun prefetchTrackBytes(
        track: Track,
        preference: PlaybackPreference,
        aggregate: Boolean,
        remainingWindowBytes: Long,
        ticket: Int,
        operation: QueuePrefetchOperation,
        immediate: Boolean,
    ): PrefetchTrackOutcome {
        if (!engine.isCurrent(ticket) || !(prefetchAllowedOverride?.invoke() ?: isPrefetchPermitted())) {
            return PrefetchTrackOutcome.WindowExhausted
        }
        if (track.localUri != null || track.privateCloud) return PrefetchTrackOutcome.Skipped
        val provider = track.playbackProvider ?: return PrefetchTrackOutcome.Skipped
        if (provider.previewOnly()) return PrefetchTrackOutcome.Skipped

        val account = PlaybackStreams.accountRevision(provider)
        val offlineScope = OfflineScope.forAccount(provider, account.id)
        if (offlineScope != null && DownloadManager.obtainOrNull()?.isDownloadingTrack(offlineScope, track.id) == true) {
            return PrefetchTrackOutcome.Skipped
        }
        // A third-party-only request must not mistake an official cache entry for its chosen source.
        // In Automatic mode, a disabled official platform must not block the custom-source fallback.
        val officialCacheScope = if (requestAllowsOfficialSource(preference) &&
            !PlaybackAccounts.version(provider).expired && provider !in readPlatformDirectory(preferences).disabled
        ) officialAudioCacheScope(provider, account) else null
        val id = track.id
        val expectedCacheIdentity = PlaybackCacheIdentity(
            sourceId = null, platform = provider, matchedTrackId = track.id, sourceRevision = null,
            accountRevision = account.cacheFingerprint(), requestedQuality = preference.quality,
            requestedHighest = preference.highest, verifiedQuality = null, durationMs = null,
            targetDurationMs = track.duration, durationEvidence = AudioHeader.DurationEvidence.Unknown,
            integrityVerified = true, preview = false,
        )

        // 1. Check if already completely cached at target quality in Media3 cache
        val existingCached = officialCacheScope?.let { cacheScope ->
            audioCache.readComplete(
                request = DataSpec(Uri.parse("https://cache.local/$id")),
                scope = cacheScope,
                id = id,
                quality = preference.quality,
                highest = preference.highest,
                offline = false,
                provider = provider,
                expectedIdentity = expectedCacheIdentity,
            )
        }
        if (existingCached != null) {
            return PrefetchTrackOutcome.AlreadyCached(existingCached.second.bytes ?: 0L)
        }

        // 2. Resolve playable official stream
        val stream = try {
            val verification = prefetchVerification(track, preference)
            scheduler?.resolve(track, preference, preferences.getBoolean("alternate-streams", true),
                aggregate = aggregate, priority = ResolutionPriority.Prefetch, verification = verification)
                ?: routing.resolve(
                    original = track,
                    preference = preference,
                    alternates = preferences.getBoolean("alternate-streams", true),
                    aggregatePlayback = aggregate,
                    verification = verification,
                    resolutionPriority = ResolutionPriority.Prefetch,
                )
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: TrackUnavailable) {
            return PrefetchTrackOutcome.Skipped
        } catch (_: IOException) {
            return PrefetchTrackOutcome.NetworkFailed
        }

        if (!engine.isCurrent(ticket) || !(prefetchAllowedOverride?.invoke() ?: isPrefetchPermitted())) {
            return PrefetchTrackOutcome.WindowExhausted
        }
        val plugin = stream.audio.pluginMedia
        if (plugin != null && !PluginHub.allowed(plugin.provider, "prefetch")) return PrefetchTrackOutcome.Skipped
        val authority = stream.authorityProvider()
        val version = PlaybackAccounts.version(authority)
        fun stillCurrent() = engine.isCurrent(ticket) && PlaybackAccounts.version(authority) == version
        if (stream.audio.preview || stream.origin.local || !stream.hasCurrentAuthority() ||
            authority in readPlatformDirectory(preferences).disabled) {
            return PrefetchTrackOutcome.Skipped
        }

        // Qishui encrypted streams are already decrypted & stored in QishuiAudioCache by QishuiPlayback.resolve
        if (stream.audio.url.scheme == "file") {
            val fileBytes = runCatching { java.io.File(stream.audio.url).length() }.getOrDefault(0L)
            return if (fileBytes > 0L) PrefetchTrackOutcome.AlreadyCached(fileBytes) else PrefetchTrackOutcome.Skipped
        }

        // A streamable resource needs no download to start playing, but keeping a decrypted copy is
        // what makes a later replay free, so the window still downloads it once — inside the bytes
        // the window granted, and only while that window is still the current one.
        if (stream.audio.url.scheme == QISHUI_STREAM_SCHEME) {
            val expectedBytes = stream.audio.bytes ?: 0L
            // A streaming warm-up has no playback benefit when the total size is unknown: do not
            // turn an unbounded background download into CPU, network and disk contention.
            if (expectedBytes <= 0L) return PrefetchTrackOutcome.Skipped
            val warmLimit = QueuePrefetchEngine.maxPrefetchBytes(
                audioCache.effectiveBudgetBytes(), remainingWindowBytes, limits.maxPerTrackBytes,
            )
            if (expectedBytes > remainingWindowBytes) return PrefetchTrackOutcome.WindowExhausted
            if (warmLimit <= 0L || expectedBytes > warmLimit) return PrefetchTrackOutcome.Skipped
            val warmedBytes = try {
                runInterruptible(Dispatchers.IO) {
                    qishuiAudio.warmStreaming(android.net.Uri.parse(stream.audio.url.toASCIIString()), maxBytes = warmLimit)
                }
            } catch (_: IOException) {
                return if (!stillCurrent()) PrefetchTrackOutcome.WindowExhausted
                else PrefetchTrackOutcome.NetworkFailed
            }
            if (!stillCurrent()) return PrefetchTrackOutcome.WindowExhausted
            return if (warmedBytes in 1..warmLimit) PrefetchTrackOutcome.Prefetched(warmedBytes) else PrefetchTrackOutcome.Skipped
        }

        val sourceId = stream.audio.sourceId ?: stream.origin.scriptId
        if (stream.audio.url.scheme != "https" && !(sourceId != null && stream.audio.url.scheme == "http")) {
            return PrefetchTrackOutcome.Skipped
        }
        val budgetBytes = audioCache.effectiveBudgetBytes()
        val expectedBytes = stream.audio.bytes ?: 0L
        val maxToWrite = QueuePrefetchEngine.maxPrefetchBytes(budgetBytes, remainingWindowBytes, limits.maxPerTrackBytes)
        if (maxToWrite <= 0L) return PrefetchTrackOutcome.Skipped
        // Use the existing unmetered window and the same verified official resource. Never
        // split a per-request custom stream or add a range probe to find out its size.
        fun allowPrefix() = MixMonitor.enabled && preferences.getBoolean(MIX_ONLINE, true) &&
            preferences.getString(MIX_METHOD, null) != MixMethod.Crossfade.name
        val prefix = immediate && expectedBytes > maxToWrite && expectedBytes > limits.maxPerTrackBytes &&
            sourceId == null && stream.audio.verified && allowPrefix()
        if (!prefix && expectedBytes > limits.maxPerTrackBytes) return PrefetchTrackOutcome.Skipped
        if (!prefix && expectedBytes > remainingWindowBytes) return PrefetchTrackOutcome.WindowExhausted
        if (!prefix && expectedBytes > maxToWrite) return PrefetchTrackOutcome.Skipped

        val facts = stream.facts()
        val actualProvider = facts.platform ?: stream.origin.track.playbackProvider
        val actualId = stream.audio.matchedTrackId ?: stream.origin.track.id
        val servingAccount = stream.accountRevision ?: if (sourceId != null) PlaybackAccount(null, "")
            else PlaybackStreams.accountRevision(actualProvider)
        val servingScope = if (sourceId != null) {
            customAudioCacheScope(sourceId, stream.audio.sourceRevision, actualProvider)
        } else {
            officialAudioCacheScope(actualProvider, servingAccount)
        } ?: return PrefetchTrackOutcome.Skipped
        val cacheIdentity = PlaybackCacheIdentity(
            sourceId = sourceId, platform = actualProvider, matchedTrackId = actualId,
            sourceRevision = stream.audio.sourceRevision,
            accountRevision = servingAccount.cacheFingerprint(),
            requestedQuality = stream.preference?.quality ?: stream.audio.requestedQuality ?: preference.quality,
            requestedHighest = stream.preference?.highest ?: preference.highest,
            durationMs = stream.audio.durationMs, targetDurationMs = stream.origin.track.duration,
            verifiedQuality = stream.audio.quality,
            durationEvidence = stream.audio.durationEvidence,
            integrityVerified = stream.audio.verified && stream.audio.isFullFor(stream.origin.track, requireProof = sourceId != null),
            preview = stream.audio.preview,
            requestedToken = stream.audio.requestedToken,
            resourceIdentity = facts.resourceIdentity,
        ).let { base -> base.copy(bufferIdentity = streamingBufferIdentity(stream.audio, base).value) }

        // Custom streams are resolvable only after their source, revision, match, token, and
        // resource identity are known. Reuse only a complete cache entry with that exact identity.
        if (sourceId != null) {
            val existingCustom = audioCache.readComplete(
                request = DataSpec(Uri.parse("https://cache.local/$actualId")),
                scope = servingScope,
                id = actualId,
                quality = preference.quality,
                highest = preference.highest,
                offline = false,
                provider = actualProvider,
                expectedIdentity = cacheIdentity,
            )
            if (existingCustom != null) {
                return PrefetchTrackOutcome.AlreadyCached(existingCustom.second.bytes ?: 0L)
            }
        }

        // Future items have no live player resource. Bind the resolved revision to every
        // range and let the dedicated prefetch client verify it before each network hop.
        val prefetchContext = if (sourceId != null) {
            if (stream.audio.sourceId != sourceId) return PrefetchTrackOutcome.Skipped
            val revision = stream.audio.sourceRevision ?: return PrefetchTrackOutcome.Skipped
            PlaybackDataSourceContext(revision, SourceRequestScope(
                SourceResumeKind.Probe, stream.origin.track.id, sourceId, actualProvider,
                stream.audio.requestedQuality, stream.audio.requestedToken, resourceIdentity = facts.resourceIdentity,
            ))
        } else null
        val baseSpec = DataSpec.Builder()
            .setCustomData(stream.audio.pluginMedia?.let(::PluginPrefetch))
            .setUri(Uri.parse(stream.audio.url.toASCIIString()))
            .setHttpRequestHeaders(buildMap {
                stream.referer?.let { put("Referer", it) }
                prefetchContext?.let { put(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER, encodePlaybackDataSourceContext(it)) }
            })
            .build()
        if (!stillCurrent()) return PrefetchTrackOutcome.WindowExhausted
        val cachedSpec = audioCache.remember(
            request = baseSpec,
            scope = servingScope,
            id = actualId,
            audio = stream.audio,
            identity = cacheIdentity,
        )
        val cacheKey = cachedSpec.key ?: return PrefetchTrackOutcome.Skipped
        val prefixLength = minOf(maxToWrite, 4L * 1024 * 1024)
        if (prefix && audioCache.prefixBytes(cacheKey) >= prefixLength)
            return PrefetchTrackOutcome.AlreadyCached(prefixLength)
        val writeSpec = if (prefix) cachedSpec.buildUpon().setLength(prefixLength).build() else cachedSpec
        val pin = audioCache.acquirePin(cacheKey) ?: return PrefetchTrackOutcome.Skipped
        var writtenBytes = 0L
        return try {
            runInterruptible(Dispatchers.IO) {
                // CacheWriter may retry a failed bounded open with an unbounded one.
                // Never forward that retry for a prefix. Count actual upstream opens only.
                val upstream = if (!prefix) upstreamFactory else DataSource.Factory {
                    SelectedDataSource { spec ->
                        if (spec.length <= 0 || spec.position + spec.length > prefixLength ||
                            !stillCurrent() || !allowPrefix() ||
                            !(prefetchAllowedOverride?.invoke() ?: isPrefetchPermitted()))
                            throw java.io.InterruptedIOException("AutoMix prefix cancelled")
                        CodaLogger.event(LogModule.NETWORK, "automix.prefetch.request", value = 1L)
                        upstreamFactory to spec
                    }
                }
                val cacheDataSource = audioCache.createPrefetchDataSource(upstream)
                lateinit var writer: CacheWriter
                writer = CacheWriter(
                    cacheDataSource,
                    audioCache.fragmentForMix(writeSpec),
                    ByteArray(64 * 1024),
                ) { requestLength, bytesCached, _ ->
                    writtenBytes = bytesCached
                    if (!stillCurrent() ||
                        (requestLength > 0L && requestLength > maxToWrite) ||
                        prefix && (!allowPrefix() || bytesCached > prefixLength) ||
                        bytesCached > maxToWrite
                    ) {
                        writer.cancel()
                    }
                }
                if (!stillCurrent() || !operation.publish(writer)) {
                    writer.cancel()
                    throw CancellationException()
                }
                try {
                    writer.cache()
                } finally {
                    operation.clear(writer)
                }
            }
            if (!stillCurrent()) {
                PrefetchTrackOutcome.WindowExhausted
            } else if (prefix && audioCache.prefixBytes(cacheKey) >= prefixLength) {
                CodaLogger.event(LogModule.PLAYBACK, "automix.prefetch.prefix", value = writtenBytes)
                PrefetchTrackOutcome.Prefetched(writtenBytes)
            } else if (audioCache.isCompletelyCached(cacheKey)) {
                PrefetchTrackOutcome.Prefetched(writtenBytes.takeIf { it > 0L } ?: expectedBytes)
            } else {
                PrefetchTrackOutcome.Skipped
            }
        } catch (_: CancellationException) {
            throw CancellationException()
        } catch (_: IOException) {
            if (!stillCurrent()) PrefetchTrackOutcome.WindowExhausted else PrefetchTrackOutcome.NetworkFailed
        } finally {
            audioCache.releasePin(pin)
        }
    }

    private companion object {
        const val SOURCE_LOOKUP_DELAY_MS = 1_500L
        /** A window that is needed within this much of the current track is looked up immediately. */
        const val LOOKUP_LEAD_MS = 20_000L
        const val LOOKUP_RETRY_BASE_MS = 5_000L
        const val MAX_LOOKUP_BACKOFF_MS = 60_000L
        /** Bounded failures per window: a source that keeps failing must not be asked on every tick. */
        const val MAX_LOOKUP_FAILURES = 4
        /** How long one source lookup is assumed to take until real requests say otherwise. */
        const val DEFAULT_LOOKUP_ESTIMATE_MS = 2_000L
        const val MAX_LOOKUP_ESTIMATE_MS = 30_000L
        /** A prepared address is never planned further away than this, however long the track is. */
        const val MAX_LOOKUP_DELAY_MS = 30 * 60_000L
        /** Moving a waiting lookup by less than this is not worth restarting it. */
        const val LOOKUP_SETTLE_MS = 2_000L
    }

    private fun requestAllowsOfficialSource(preference: PlaybackPreference): Boolean =
        preference.sourceMode != PlaybackSourceMode.ThirdParty
}

/**
 * Queue prefetch takes the fast path by default: it only prepares the next track, so it may hand
 * an uninspected resource to the player and let playback confirm it. A preference that must judge
 * the real media (always highest, Spatial first, an exact binding) still resolves strictly.
 */
internal fun prefetchVerification(track: Track, preference: PlaybackPreference): AudioVerificationPolicy =
    audioVerificationPolicy(PlaybackIntent.Normal, preference, PlaybackOrigin(track))
