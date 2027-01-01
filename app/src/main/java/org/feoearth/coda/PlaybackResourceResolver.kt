// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.InterruptedIOException
import java.net.URI

internal fun offlinePlaybackScopes(
    intent: PlaybackIntent,
    requestedScope: String?,
    sourceMode: PlaybackSourceMode,
    officialScope: String?,
): List<String> {
    if (intent == PlaybackIntent.Download) {
        return listOfNotNull(requestedScope?.takeIf { it == OfflineScope.CUSTOM_SOURCE || it == officialScope || OfflineScope.isPlatformFile(it) })
    }
    val allowed = when (sourceMode) {
        PlaybackSourceMode.Official -> listOfNotNull(officialScope)
        PlaybackSourceMode.ThirdParty -> listOf(OfflineScope.CUSTOM_SOURCE)
        PlaybackSourceMode.Automatic -> listOfNotNull(officialScope, OfflineScope.CUSTOM_SOURCE)
    }.distinct()
    return allowed
}

private fun isPlaybackCancellation(error: Throwable): Boolean =
    Thread.currentThread().isInterrupted || classifyPlaybackFailure(error) == PlaybackFailureKind.Cancelled

internal fun <T> recoverableSpatialResult(block: () -> T): T? = try {
    block()
} catch (error: Exception) {
    if (isPlaybackCancellation(error)) throw error
    null
}

internal fun shouldResolveOfflinePlayback(
    intent: PlaybackIntent,
    attempt: PlaybackAttempt,
    supplied: Boolean,
    recovery: StreamRecovery?,
    origin: PlaybackOrigin,
    sourceMode: PlaybackSourceMode,
    privateCloud: Boolean,
): Boolean {
    if (intent == PlaybackIntent.Download) return true
    if (sourceMode == PlaybackSourceMode.Official &&
        (attempt == PlaybackAttempt.Custom || recovery?.customTarget != null)) return false
    if (supplied || privateCloud || attempt == PlaybackAttempt.Preview) return false
    return attempt == PlaybackAttempt.Official && recovery == null && origin.resourceIdentity == null ||
        attempt == PlaybackAttempt.Custom || recovery?.customTarget != null
}

internal data class OfflinePlaybackLookup(val allowed: Boolean, val scopes: List<String>)

private fun OfflinePlaybackLookup.withDeviceFiles(
    store: OfflineStore, trackId: String, downloadOnly: Boolean, mode: PlaybackSourceMode, customRequest: Boolean,
): List<String> {
    if (!allowed || downloadOnly || customRequest || mode == PlaybackSourceMode.ThirdParty) return scopes
    return (scopes + store.devicePlatformScopes(trackId)).distinct()
}

internal fun offlinePlaybackLookup(
    intent: PlaybackIntent,
    requestedScope: String?,
    sourceMode: PlaybackSourceMode,
    officialScope: String?,
    attempt: PlaybackAttempt,
    supplied: Boolean,
    recovery: StreamRecovery?,
    origin: PlaybackOrigin,
    privateCloud: Boolean,
): OfflinePlaybackLookup {
    val customRequest = intent != PlaybackIntent.Download &&
        (attempt == PlaybackAttempt.Custom || recovery?.customTarget?.scriptId != null)
    val allowed = shouldResolveOfflinePlayback(
        intent, attempt, supplied, recovery, origin, sourceMode, privateCloud,
    )
    val scopes = if (!allowed || customRequest && sourceMode == PlaybackSourceMode.Official) emptyList()
    else offlinePlaybackScopes(
        intent, requestedScope,
        if (customRequest) PlaybackSourceMode.ThirdParty else sourceMode,
        officialScope,
    )
    return OfflinePlaybackLookup(allowed, scopes)
}

internal fun <T> selectDownloadedPlayback(offline: T?, online: () -> T): T = offline ?: online()

@ConsistentCopyVisibility
internal data class LocalSpatialReplacement internal constructor(
    val stream: ResolvedPlayback,
    internal val reservationId: String,
)

/** Merges duplicate deferred cleanup requests and uses one scheduled drain at a time. */
internal class CoalescedDeferredReleaseQueue<T>(
    private val dispatch: ((() -> Unit) -> Unit),
    private val release: (List<T>) -> Unit,
) {
    private val lock = Any()
    private val pending = LinkedHashSet<T>()
    private var scheduled = false

    fun enqueue(items: Collection<T>) {
        if (items.isEmpty()) return
        val shouldDispatch = synchronized(lock) {
            pending.addAll(items)
            if (scheduled) false else {
                scheduled = true
                true
            }
        }
        if (shouldDispatch) {
            try {
                dispatch(::drain)
            } catch (error: Throwable) {
                synchronized(lock) { scheduled = false }
                throw error
            }
        }
    }

    private fun drain() {
        while (true) {
            val batch = synchronized(lock) {
                if (pending.isEmpty()) {
                    scheduled = false
                    emptyList()
                } else pending.toList().also { pending.clear() }
            }
            if (batch.isEmpty()) return
            try {
                release(batch)
            } catch (error: Throwable) {
                synchronized(lock) {
                    pending.addAll(batch)
                    scheduled = false
                }
                throw error
            }
        }
    }
}

/** Only resources explicitly tagged Spatial require Spatializer compatibility; channel count alone is insufficient. */
internal fun playbackResourceCompatibleWithOutput(
    audio: OfficialAudio,
    output: AudioOutputCapabilities,
    apiLevel: Int = android.os.Build.VERSION.SDK_INT,
    formatCanBeSpatialized: Boolean = PlaybackOutput.canBeSpatialized(audio.specification),
    decoderSupported: Boolean = audio.specification?.hasDecoder() == true,
): Boolean = audio.quality != AudioQuality.Spatial || isSpatialResourceCompatible(
    quality = audio.quality,
    output = output,
    specification = audio.specification,
    apiLevel = apiLevel,
    formatCanBeSpatialized = formatCanBeSpatialized,
    decoderSupported = decoderSupported,
)

internal fun spatialFallbackQuality(preference: PlaybackPreference, provider: MusicProvider?): AudioQuality? =
    AudioQualityPolicy.order(provider, preference.quality, preference.highest, preferSpatialAudio = false)
        .firstOrNull { it != AudioQuality.Spatial }

internal data class SpatialFallbackCacheQuery(
    val quality: AudioQuality,
    val expectedIdentity: PlaybackCacheIdentity,
)

internal fun spatialFallbackCacheQuery(
    expectedIdentity: PlaybackCacheIdentity,
    fallbackQuality: AudioQuality,
    highest: Boolean,
): SpatialFallbackCacheQuery {
    val quality = if (highest && fallbackQuality.isSpecial) AudioQuality.HiRes else fallbackQuality
    return SpatialFallbackCacheQuery(
        quality = quality,
        expectedIdentity = expectedIdentity.copy(requestedQuality = quality, requestedHighest = false),
    )
}

internal fun hasExactPlaybackResourceBinding(origin: PlaybackOrigin, recovery: StreamRecovery?): Boolean =
    sequenceOf(origin, recovery?.requiredTarget, recovery?.customTarget).filterNotNull().any {
        it.requestedToken != null || it.resourceIdentity != null || it.resourceDiscovery
    }

internal fun playbackConfirmationMatchesCurrentRequest(
    current: ResolvedPlayback?, observed: ResolvedPlayback, requestId: String?,
): Boolean {
    val active = current ?: return false
    return active === observed && (requestId == null || active.origin.requestContext?.requestId == requestId)
}

internal fun canAutomaticallyAdaptSpatialResource(
    stream: ResolvedPlayback,
    preference: PlaybackPreference,
): Boolean = !preference.exact && !hasExactPlaybackResourceBinding(stream.origin, null)

internal fun PlaybackSourceMode.allowsStream(stream: ResolvedPlayback): Boolean =
    allowsSource(stream.origin.scriptId != null || stream.audio.sourceId != null || stream.origin.foreignTrack != null)

internal fun suppliedPlaybackMatchesRequest(
    supplied: ResolvedPlayback,
    track: Track,
    attempt: PlaybackAttempt,
    sourceMode: PlaybackSourceMode,
    origin: PlaybackOrigin,
    requestContext: PlaybackRequestContext?,
): Boolean {
    val sourceId = supplied.audio.sourceId ?: supplied.origin.scriptId
    val provider = supplied.audio.sourcePlatform?.let(CustomSourceScript::provider) ?: supplied.origin.customProvider
    val matchedTrackId = supplied.audio.matchedTrackId ?: supplied.origin.matchedTrackId
    val preparedContext = supplied.origin.requestContext
    val requiresCustom = attempt == PlaybackAttempt.Custom || sourceMode == PlaybackSourceMode.ThirdParty
    val matches = supplied.origin.track.id == track.id ||
        (supplied.audio.pluginMedia != null || supplied.manual && supplied.offline && supplied.cacheKey != null) &&
        supplied.audio.verified && PlaybackIdentity.sameRecording(track, supplied.origin.track)
    return matches &&
        (origin.scriptId == null || sourceId == origin.scriptId) &&
        (origin.customProvider == null || provider == origin.customProvider) &&
        (origin.matchedTrackId == null || matchedTrackId == origin.matchedTrackId) &&
        (origin.resourceIdentity == null || supplied.facts().resourceIdentity == origin.resourceIdentity) &&
        (origin.requestedToken == null || supplied.audio.requestedToken == origin.requestedToken) &&
        (!requiresCustom || !sourceId.isNullOrBlank() || supplied.origin.foreignTrack != null) &&
        (sourceMode != PlaybackSourceMode.Official || sourceId == null && supplied.origin.foreignTrack == null) &&
        (preparedContext == null || requestContext == null ||
            preparedContext.resourceId == requestContext.resourceId &&
            preparedContext.queueSlotId == requestContext.queueSlotId) &&
        supplied.audio.isFullFor(track, requireProof = sourceId != null)
}

internal fun offlineLeaseMatchesRequestIdentity(lease: OfflinePlaybackLease, origin: PlaybackOrigin): Boolean {
    if (lease.record.trackId != origin.track.id || origin.track.privateCloud || origin.track.localUri != null) return false
    val meta = lease.record.meta
    if (origin.requestedToken != null && origin.requestedToken != meta.requestedToken) return false
    val custom = lease.record.scope == OfflineScope.CUSTOM_SOURCE
    if (origin.scriptId != null) {
        if (!custom || meta.sourceId != origin.scriptId) return false
        if (origin.customProvider != null && meta.sourcePlatform != origin.customProvider) return false
        if (origin.resourceIdentity != null && meta.resourceIdentity != origin.resourceIdentity) return false
        if (origin.matchedTrackId != null && meta.matchedTrackId != origin.matchedTrackId) return false
    } else if (origin.resourceIdentity != null) {
        if (meta.sourceId != null || meta.resourceIdentity != origin.resourceIdentity) return false
        val expectedPlatform = origin.customProvider ?: origin.track.playbackProvider
        if (expectedPlatform != null && offlineAudioIdentityProvider(lease.record.scope, lease.record.track, meta) != expectedPlatform) {
            return false
        }
    } else {
        val expectedPlatform = origin.customProvider ?: origin.track.playbackProvider.takeIf { origin.attempt == PlaybackAttempt.Plugin }
        if (expectedPlatform != null && offlineAudioIdentityProvider(lease.record.scope, lease.record.track, meta) != expectedPlatform) {
            return false
        }
    }
    return true
}

internal fun customOfflineSourceAuthorityMatches(
    sourceId: String?,
    sourceRevision: String?,
    sourcePlatform: MusicProvider?,
    matchedTrackId: String?,
    enabledSources: Collection<CustomAudioSource>,
    currentSourceRevision: (String) -> String?,
): Boolean {
    val id = sourceId?.takeIf(String::isNotBlank) ?: return false
    val revision = sourceRevision?.takeIf(String::isNotBlank) ?: return false
    val matchedId = matchedTrackId?.takeIf(String::isNotBlank) ?: return false
    val platform = CustomSourceScript.platform(sourcePlatform) ?: return false
    val source = enabledSources.firstOrNull { it.id == id && it.enabled } ?: return false
    return CustomSourceScript.scriptKey(platform, source.capabilities.keys) != null && currentSourceRevision(id) == revision
}

internal fun offlinePlaybackFromLease(
    lease: OfflinePlaybackLease,
    probedAudio: OfficialAudio,
    preference: PlaybackPreference,
    requestOrigin: PlaybackOrigin,
): ResolvedPlayback? {
    if (!offlineLeaseMatchesRequestIdentity(lease, requestOrigin)) return null
    val record = lease.record
    val meta = record.meta
    val custom = record.scope == OfflineScope.CUSTOM_SOURCE
    if (!custom && meta.sourceId != null) return null
    val sourceId = if (custom) meta.sourceId?.takeIf(String::isNotBlank) ?: return null else null
    val provider = if (custom) meta.sourcePlatform ?: return null
        else meta.sourcePlatform ?: offlineAudioIdentityProvider(record.scope, record.track, meta)
    val platform = CustomSourceScript.platform(provider)
    if (custom && platform == null) return null
    val matchedTrackId = meta.matchedTrackId?.takeIf(String::isNotBlank)
    if (custom && matchedTrackId == null) return null
    val sourceRevision = if (custom) meta.sourceRevision?.takeIf(String::isNotBlank) ?: return null else null
    val audio = probedAudio.copy(
        quality = probedAudio.quality ?: meta.quality,
        bitrate = probedAudio.bitrate ?: meta.bitrate,
        estimatedBitrate = probedAudio.estimatedBitrate || meta.estimatedBitrate,
        specification = probedAudio.specification ?: meta.toSpecification(),
        durationMs = probedAudio.durationMs ?: meta.durationMs.takeIf { it > 0L },
        fileId = meta.fileId ?: probedAudio.fileId,
        sourceId = sourceId,
        sourcePlatform = platform,
        matchedTrackId = matchedTrackId,
        sourceRevision = sourceRevision,
        requestedToken = meta.requestedToken,
        resourceIdentity = meta.resourceIdentity ?: probedAudio.resourceIdentity,
    )
    val origin = PlaybackOrigin(
        track = record.track,
        attempt = if (custom) PlaybackAttempt.Custom else PlaybackAttempt.Official,
        local = true,
        scriptId = sourceId,
        customProvider = provider.takeIf { custom },
        matchedTrackId = matchedTrackId,
        requestedQuality = audio.requestedQuality,
        requestedToken = audio.requestedToken,
        verifiedQuality = audio.quality,
        customPlatforms = listOfNotNull(provider.takeIf { custom }),
        resourceIdentity = audio.resourceIdentity,
        requestContext = requestOrigin.requestContext,
    )
    return ResolvedPlayback(
        origin = origin,
        audio = audio,
        accepted = provider?.let { AudioQualityPolicy.order(it, preference.quality, preference.highest, preference.preferSpatialAudio) },
        preference = preference,
        offline = true,
        deviceDownload = record.deviceOwned,
    )
}

internal fun resolveOfflineLease(
    lease: OfflinePlaybackLease,
    probedAudio: OfficialAudio,
    preference: PlaybackPreference,
    requestOrigin: PlaybackOrigin,
    enabledSources: Collection<CustomAudioSource>,
    currentSourceRevision: (String) -> String?,
): ResolvedPlayback? {
    if (!lease.record.deviceOwned) return null
    // A pinned request for a live source still names its current grant.
    // Normal playback and explicit downloads consume the local file alone.
    if (requestOrigin.scriptId != null && !customOfflineSourceAuthorityMatches(
            sourceId = lease.record.meta.sourceId,
            sourceRevision = lease.record.meta.sourceRevision,
            sourcePlatform = lease.record.meta.sourcePlatform,
            matchedTrackId = lease.record.meta.matchedTrackId,
            enabledSources = enabledSources,
            currentSourceRevision = currentSourceRevision,
        )) return null
    return offlinePlaybackFromLease(lease, probedAudio, preference, requestOrigin)
}

@UnstableApi
internal class PlaybackResourceResolver(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val audioCache: StreamingAudioCache,
    private val qishuiAudio: QishuiAudioCache,
    private val lx: LxSource,
    private val routing: PlaybackRouting,
    private val playbackPreference: () -> PlaybackPreference,
    private val recoveryFor: (String) -> StreamRecovery?,
    private val offlineAudioProbe: (URI, Long) -> OfficialAudio? = { uri, duration ->
        OfficialAudioProbe.local(uri, duration)
    },
    private val offlineSupportsDecoder: (AudioSpecification) -> Boolean = { it.hasDecoder() },
    private val offlineSourceSnapshot: () -> Collection<CustomAudioSource> = { lx.sources.value },
    private val offlineStoreFor: (Context) -> OfflineStore = { OfflineStore.obtain(it) },
    private val onRequestContext: (PlaybackRequestContext) -> Unit = {},
    private val scheduler: PlaybackResolutionScheduler = PlaybackResolutionScheduler(routing, configuration = { emptyList() }),
    private val dispatchDeferredRelease: ((() -> Unit) -> Unit) = { work -> work() },
    private val certifyProvisionalCache: (String, String, String, OfficialAudio, PlaybackCacheIdentity, () -> Boolean) -> Boolean =
        { key, scope, id, audio, identity, stillCurrent ->
            audioCache.certify(key, scope, id, audio, identity, stillCurrent)
        },
) {
    private data class LeaseBinding(
        val offlineToken: String? = null,
        val qishuiPinToken: String? = null,
        val media3PinToken: String? = null,
    )

    /** Where an unconfirmed resource was buffered, so playback can confirm it in place. */
    private data class ProvisionalBinding(
        val key: String,
        val scope: String,
        val trackId: String,
        val identity: PlaybackCacheIdentity,
    )

    private val resolved = LinkedHashMap<String, ResolvedPlayback>(32, .75f, true)
    private val prepared = LinkedHashMap<String, ResolvedPlayback>()
    private val provisionalBindings = LinkedHashMap<String, ProvisionalBinding>()
    private val resolutionRequests = LinkedHashMap<String, ResolutionRequest>()
    private val preparedBindings = LinkedHashMap<String, LeaseBinding>()
    private val localOnlyResourceIds = LinkedHashSet<String>()
    // A release retires loads that have not reached bindLeases yet as well as
    // already-bound pins. Never hold this monitor across a network or file read.
    private val leaseLock = Any()
    private val inFlight = mutableMapOf<String, Any>()
    private var closed = false
    private val liveRequests = mutableMapOf<String, String>()
    private val leasesByResourceId = LinkedHashMap<String, LeaseBinding>()
    private val localReservations = LinkedHashMap<String, LeaseBinding>()
    private val deferredReleases = CoalescedDeferredReleaseQueue(dispatchDeferredRelease, ::releaseBindingsNow)

    private fun authorizedSpec(
        input: DataSpec, stream: ResolvedPlayback, resourceId: String?, requestContext: PlaybackRequestContext?,
    ): DataSpec {
        val requestScope = resourceId?.let {
            SourceRequestScope(
                kind = SourceResumeKind.Playback,
                trackId = stream.origin.track.id,
                sourceId = stream.origin.scriptId,
                customProvider = stream.audio.sourcePlatform?.let(CustomSourceScript::provider)
                    ?: stream.origin.customProvider,
                requestedQuality = stream.audio.requestedQuality ?: stream.origin.requestedQuality,
                requestedToken = stream.audio.requestedToken ?: stream.origin.requestedToken,
                resourceDiscovery = stream.origin.resourceDiscovery,
                resourceIdentity = stream.facts().resourceIdentity,
                requestContext = stream.origin.requestContext ?: requestContext,
            )
        }
        val playbackContext = resourceId?.let { PlaybackDataSourceContext(it, requestScope) }
        val associated = (stream.audio.pluginMedia ?: playbackContext)?.let { input.buildUpon().setCustomData(it).build() } ?: input
        val headers = buildMap {
            stream.referer?.let { put("Referer", it) }
            playbackContext?.let { put(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER, encodePlaybackDataSourceContext(it)) }
        }
        return if (headers.isEmpty()) associated else associated.withAdditionalHeaders(headers)
    }

    /** The first open of a cold occurrence is real playback. Re-opens (including range
     * seeks) keep the same grant and pin and must not re-select a billed source. */
    fun resolveStandby(request: DataSpec): DataSpec {
        if (request.uri.scheme !in platformSchemes) return resolve(request)
        val id = request.uri.getQueryParameter(RESOURCE_KEY) ?: throw InterruptedIOException()
        val queueSlot = request.key?.let { runCatching { JSONObject(it).string(QUEUE_SLOT_KEY) }.getOrNull() }
        val bound = lookup(id)?.takeIf { liveRequest(id, it.origin.requestContext?.requestId) } ?: run {
            val spec = resolve(request)
            val created = lookup(id) ?: throw InterruptedIOException("AutoMix retired")
            checkStandby(created, id, queueSlot)
            return spec
        }
        checkStandby(bound, id, queueSlot)
        val input = request.withUri(Uri.parse(bound.audio.url.toASCIIString()))
        val spec = bound.cacheKey?.let { input.buildUpon().setKey(it).build() } ?: input
        return authorizedSpec(spec, bound, id, bound.origin.requestContext)
    }

    private fun checkStandby(bound: ResolvedPlayback, id: String, queueSlot: String?) {
        val owner = bound.origin.requestContext
        if (owner == null || owner.resourceId != id || owner.queueSlotId != queueSlot ||
            !liveRequest(id, owner.requestId)) throw TrackUnavailable("AutoMix 资源身份不匹配")
        validate(bound)
        val audio = bound.audio
        if (audio.preview || audio.quality == AudioQuality.Spatial || (audio.specification?.channels ?: 0) > 2)
            throw InterruptedIOException("AutoMix protected resource")
    }

    fun resolve(request: DataSpec): DataSpec {
        val resourceId = request.uri.getQueryParameter(RESOURCE_KEY)
        val document = request.key?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (!CodaLogger.enabled(LogLevel.ERROR)) return resolveTracked(request, resourceId, document)
        // File/SAF URIs must not be modified. The app-private cache key already holds
        // the same occurrence as the queue. Never use a local URI for a trace key.
        val occurrence = resourceId ?: document?.optString(RESOURCE_KEY)
        val span = CodaLogger.child(PlaybackTimeline.traceFor(occurrence))
        return CodaLogger.withTrace(span) {
            resolveTracked(request, resourceId, document).also {
                if (CodaLogger.enabled() && span?.generation == CodaLogger.generation) {
                    PlaybackPerformance.onSourceResolved(occurrence, android.os.SystemClock.elapsedRealtime())
                }
            }
        }
    }

    private fun resolveTracked(request: DataSpec, resourceId: String?, document: JSONObject?): DataSpec {
        val ticket = Any()
        synchronized(leaseLock) {
            if (closed) throw InterruptedIOException("播放器已关闭")
            if (resourceId != null) inFlight[resourceId] = ticket
        }
        val startedAt = if (CodaLogger.enabled()) System.nanoTime() else 0L
        CodaLogger.event(LogModule.PLAYBACK, "resolve.start")
        return try {
            resolveInternal(request, ticket, document).also {
                resourceId?.let(PlaybackFailures::clear)
                if (startedAt != 0L && CodaLogger.enabled()) {
                    CodaLogger.event(LogModule.PLAYBACK, "resolve.complete",
                        elapsedMs = (System.nanoTime() - startedAt) / 1_000_000)
                }
            }
        } catch (error: Throwable) {
            val superseded = synchronized(leaseLock) { closed || resourceId != null && inFlight[resourceId] !== ticket }
            if (!superseded) resourceId?.let(::releaseUncommittedLocalReplacement)
            val cancelled = superseded || isPlaybackCancellation(error)
            val failure = (error as? Exception)?.let(::playbackFailureMessage) ?: "播放解析发生内部错误"
            var recovering = false
            if (resourceId != null && !cancelled) {
                val track = request.key?.let { encoded ->
                    runCatching { Track.fromJson(JSONObject(encoded)) }.getOrNull()
                }
                val prior = recoveryFor(resourceId) ?: StreamRecovery()
                val preference = playbackPreference()
                val next = nextRecoveryAttempt(request.uri.playbackAttempt(), prior, error,
                    preference.sourceMode, track?.canPlayOfficialPreview() == true, track?.playbackProvider?.label)
                val replacingStream = lookup(resourceId)?.let { prior.afterFailure(it, refresh = true) != null } == true
                recovering = next != null || replacingStream
                val issue = (error as? PlaybackResolutionFailure)?.routeIssue
                if (issue != null) CodaLogger.event(LogModule.SOURCE, issue.event)
                else track?.playbackProvider?.takeIf { it.providesAudio() }?.pluginManifest()?.let {
                    pluginResult(it, PluginStage.Audio, error = error, started = startedAt, final = !recovering)
                }
                if (recovering) PlaybackFailures.set(resourceId, "正在自动恢复完整音频…")
                else PlaybackFailures.set(resourceId, failure, issue)
            }
            if (cancelled) CodaLogger.event(LogModule.PLAYBACK, "resolve.cancelled")
            else logFailure(LogModule.PLAYBACK, "resolve", error, startedAt, candidate = recovering)
            if (cancelled && error is Exception && error !is InterruptedIOException) {
                throw InterruptedIOException("播放解析已取消").apply { initCause(error) }
            }
            throw error
        } finally {
            if (resourceId != null) synchronized(leaseLock) {
                if (inFlight[resourceId] === ticket) inFlight.remove(resourceId)
            }
        }
    }

    private fun resolveInternal(request: DataSpec, ticket: Any, document: JSONObject?): DataSpec {
        if (request.uri.scheme !in platformSchemes) {
            if (request.uri.scheme in setOf("file", "content") && document != null) describeLocalPlayback(request, document)
            return request
        }
        val track = document?.let { runCatching { Track.fromJson(it) }.getOrNull() } ?: throw TrackUnavailable()
        val livePreference = playbackPreference()
        val mode = livePreference.sourceMode
        val attempt = request.uri.playbackAttempt().let {
            if (it == PlaybackAttempt.Custom && mode == PlaybackSourceMode.Official) PlaybackAttempt.Official else it
        }
        val intent = playbackIntent(document?.string(PLAYBACK_INTENT))
        val resourceId = request.uri.getQueryParameter(RESOURCE_KEY)
        val manual = synchronized(resolved) {
            val previous = resolved[resourceId]
            // A byte offset belongs to the old stream. A different source
            // needs the player's replacement item and time-based seek.
            if (previous != null && request.position > 0 && !mode.allowsStream(previous) && intent != PlaybackIntent.Download)
                throw TrackUnavailable("音源模式已更改，需要重新载入歌曲")
            (prepared[resourceId] ?: previous)?.let { it.manual && mode.allowsStream(it) } == true
        }
        val downloadOnly = intent == PlaybackIntent.Download && !manual
        val localAdaptationOnly = resourceId?.let { id -> synchronized(resolved) { id in localOnlyResourceIds } } == true
        val recovery = resourceId?.let(recoveryFor)?.forMode(mode)
        val preference = recovery?.playbackPreferenceOr(livePreference) ?: livePreference
        val (quality, highest) = preference
        val outputSnapshot = PlaybackOutput.snapshot()
        val output = outputSnapshot.capabilities
        val formatCanBeSpatialized: (AudioSpecification?) -> Boolean = outputSnapshot::canBeSpatialized
        val requestedOfflineScope = document?.string(OFFLINE_SCOPE_KEY)
        val customDownload = downloadOnly && requestedOfflineScope == OfflineScope.CUSTOM_SOURCE
        val offlineAccountProvider = if (downloadOnly && !customDownload && !track.privateCloud) {
            requestedOfflineScope?.let(OfflineScope::providerOf) ?: track.playbackProvider
        } else track.playbackProvider
        val customPlaybackRequest = !downloadOnly &&
            (attempt == PlaybackAttempt.Custom || recovery?.customTarget?.scriptId != null)
        val needsOfficialAccount = when {
            downloadOnly -> !customDownload
            customPlaybackRequest -> false
            else -> preference.sourceMode != PlaybackSourceMode.ThirdParty
        }
        val originalAccount = if (needsOfficialAccount || track.privateCloud) {
            PlaybackStreams.accountRevision(offlineAccountProvider)
        } else PlaybackAccount(null, "")
        val allowOfficial = needsOfficialAccount && !PlaybackAccounts.version(offlineAccountProvider).expired &&
            offlineAccountProvider !in readPlatformDirectory(preferences).disabled
        val officialOfflineScope = if (allowOfficial) OfflineScope.forAccount(offlineAccountProvider, originalAccount.id) else null
        val originalScope = if (allowOfficial && !downloadOnly) {
            officialAudioCacheScope(track.playbackProvider, originalAccount)
        } else null
        val recoveryOrigin = recovery?.customTarget ?: PlaybackOrigin(track, attempt)
        val queueSlotId = document?.string(QUEUE_SLOT_KEY)
        val requestContext = resourceId?.let { id ->
            PlaybackRequestContext(id, queueSlotId, java.util.UUID.randomUUID().toString())
        }
        if (requestContext != null) synchronized(leaseLock) {
            if (inFlight[requestContext.resourceId] !== ticket) throw InterruptedIOException("播放请求已失效")
            liveRequests[requestContext.resourceId] = requestContext.requestId
            onRequestContext(requestContext)
        }
        val origin = recoveryOrigin.copy(
            resourceIdentity = recoveryOrigin.resourceIdentity ?: recovery?.requiredTarget?.resourceIdentity,
            requestContext = requestContext ?: recoveryOrigin.requestContext,
        )
        // Ordinary playback, shuffle, automatic track changes and prefetch may hand an uninspected
        // resource to the player; downloads, pinned resources and best-source selection may not.
        val verification = audioVerificationPolicy(intent, preference, origin, recovery)
        val candidateSupplied = if (downloadOnly) null else synchronized(resolved) {
            prepared[resourceId]?.takeIf(mode::allowsStream) ?: resolved[resourceId]?.takeIf {
                mode.allowsStream(it) && (it.manual || it.preference == preference) && it.hasCurrentAuthority()
            }
        }?.takeIf { it.stillServable(verification) }
        if (track.privateCloud && (track.cloudAccount == null || track.cloudAccount != originalAccount.id)) {
            throw TrackUnavailable("请切回此云盘文件所属账号")
        }
        if (candidateSupplied != null) {
            if (!suppliedPlaybackMatchesRequest(
                    supplied = candidateSupplied,
                    track = track,
                    attempt = attempt,
                    sourceMode = preference.sourceMode,
                    origin = origin,
                    requestContext = requestContext,
                )) {
                throw TrackUnavailable("已驗證的播放資源與請求身份不一致")
            }
            validate(candidateSupplied)
        }
        val supplied = candidateSupplied?.takeIf { candidate ->
            playbackResourceCompatibleWithOutput(
                candidate.audio, output,
                formatCanBeSpatialized = formatCanBeSpatialized(candidate.audio.specification),
            ) || hasExactPlaybackResourceBinding(origin, recovery)
        }
        if (localAdaptationOnly && supplied == null) {
            throw TrackUnavailable("没有可用的本地兼容音频资源")
        }
        val usesPreparedCandidate = supplied != null && resourceId != null && synchronized(resolved) {
            candidateSupplied === prepared[resourceId]
        }
        val id = track.id
        val expectedCacheIdentity = PlaybackCacheIdentity(
            sourceId = null, platform = track.playbackProvider, matchedTrackId = track.id, sourceRevision = null,
            accountRevision = originalAccount.cacheFingerprint(), requestedQuality = quality, requestedHighest = highest,
            verifiedQuality = null, durationMs = null, targetDurationMs = track.duration,
            durationEvidence = AudioHeader.DurationEvidence.Unknown, integrityVerified = true, preview = false,
            resourceIdentity = origin.resourceIdentity,
        )
        val orderProvider = if (preference.sourceMode == PlaybackSourceMode.ThirdParty) null else track.playbackProvider
        val order = AudioQualityPolicy.order(orderProvider, quality, highest, preference.preferSpatialAudio)
        val offlineLookup = offlinePlaybackLookup(
            if (manual) PlaybackIntent.Normal else intent, requestedOfflineScope, preference.sourceMode, officialOfflineScope, attempt, supplied != null,
            recovery, origin, track.privateCloud,
        )
        val allowOffline = offlineLookup.allowed
        val isOffline = !DownloadManager.readNetworkState(context).connected
        val offlineStore = offlineStoreFor(context)
        val offlineScopes = offlineLookup.withDeviceFiles(offlineStore, track.id, downloadOnly,
            preference.sourceMode, customPlaybackRequest)
        if (downloadOnly && offlineScopes.isEmpty()) {
            val message = when {
                requestedOfflineScope.isNullOrBlank() -> "下载缺少离线来源范围"
                else -> "请切回此下载所属账号"
            }
            val error = TrackUnavailable(message)
            if (resourceId != null) PlaybackFailures.set(resourceId, playbackFailureMessage(error))
            throw error
        }

        val qualifyingOffline = mutableListOf<Pair<OfflinePlaybackLease, ResolvedPlayback>>()
        val fallbackOffline = mutableListOf<Pair<OfflinePlaybackLease, ResolvedPlayback>>()
        val acquiredOfflineLeases = LinkedHashMap<String, OfflinePlaybackLease>()
        fun releaseAcquiredOfflineLease(lease: OfflinePlaybackLease) {
            if (acquiredOfflineLeases.remove(lease.token) != null) offlineStore.releaseLease(lease.token)
        }
        fun releaseUnusedAcquiredOfflineLeases(chosen: OfflinePlaybackLease?) {
            acquiredOfflineLeases.values.toList().forEach { lease ->
                if (lease.token != chosen?.token) releaseAcquiredOfflineLease(lease)
            }
        }
        var chosenOfflineLease: OfflinePlaybackLease? = null
        var pendingPreparedBinding: LeaseBinding? = null
        var pendingQishuiPin: String? = null
        var pendingMedia3Pin: String? = null
        var leaseBindingsCommitted = false
        var pendingProvisional: ProvisionalBinding? = null
        try {
        if (offlineScopes.isNotEmpty()) {
            for (offlineScope in offlineScopes) {
                val lease = offlineStore.acquireLease(offlineScope, track.id, markPlayed = false) ?: continue
                acquiredOfflineLeases[lease.token] = lease
                val probed = offlineAudioProbe(lease.file.toURI(), track.duration)?.takeIf { media ->
                    media.specification?.let(offlineSupportsDecoder) == true && media.isFullFor(track, requireProof = true)
                }
                val stream = if (probed != null) {
                    resolveOfflineLease(lease, probed, preference, origin, offlineSourceSnapshot(), lx::sourceRevision)
                } else null
                if (stream != null && playbackResourceCompatibleWithOutput(
                        stream.audio,
                        output,
                        formatCanBeSpatialized = formatCanBeSpatialized(stream.audio.specification),
                        decoderSupported = stream.audio.specification?.let(offlineSupportsDecoder) == true,
                    )) {
                    val actualProvider = stream.audio.sourcePlatform?.let(CustomSourceScript::provider)
                        ?: lease.record.track.playbackProvider
                    val meets = offlineDownloadMeetsPreference(
                        actual = stream.audio.quality,
                        requested = quality,
                        highest = highest,
                        provider = actualProvider,
                        offline = isOffline || downloadOnly,
                        preferSpatialAudio = preference.preferSpatialAudio,
                    )
                    if (meets) {
                        qualifyingOffline += lease to stream
                    } else {
                        // Hold as graceful fallback in case online fails or returns equal/lower quality
                        fallbackOffline += lease to stream
                    }
                } else {
                    releaseAcquiredOfflineLease(lease)
                }
            }
        }

        val offlineComparator = compareBy<Pair<OfflinePlaybackLease, ResolvedPlayback>> {
            if (preference.preferSpatialAudio && it.second.audio.quality == AudioQuality.Spatial) 1 else 0
        }.thenBy { it.second.audio.quality?.let(::audioRank) ?: -1 }
        val bestQualifyingOffline = qualifyingOffline.maxWithOrNull(offlineComparator)
        val bestFallbackOffline = fallbackOffline.maxWithOrNull(offlineComparator)

        val spatialFallbackProvider = if (preference.sourceMode == PlaybackSourceMode.ThirdParty) null
            else track.playbackProvider
        val fallbackQuality = spatialFallbackQuality(preference, spatialFallbackProvider)
        val cached = if (!downloadOnly && allowOffline && bestQualifyingOffline == null && originalScope != null)
            audioCache.readComplete(
                request = request,
                scope = originalScope,
                id = id,
                quality = quality,
                highest = highest,
                offline = isOffline,
                provider = track.playbackProvider,
                expectedIdentity = expectedCacheIdentity,
                preferSpatialAudio = preference.preferSpatialAudio,
                isUsable = { media -> playbackResourceCompatibleWithOutput(
                    media, output, formatCanBeSpatialized = formatCanBeSpatialized(media.specification),
                ) },
            )?.takeIf { (_, media) ->
                (isOffline || media.quality in order && (!(highest || preference.preferSpatialAudio) ||
                    media.quality == order.firstOrNull())) && playbackResourceCompatibleWithOutput(
                    media, output, formatCanBeSpatialized = formatCanBeSpatialized(media.specification),
                )
            } else null

        // A network-connected cache can still be a useful fallback, but it must not mask a
        // live attempt to find a compatible Spatial resource for the user's unchanged preference.
        val fallbackCacheQuery = fallbackQuality?.let {
            spatialFallbackCacheQuery(expectedCacheIdentity, it, highest)
        }
        val fallbackCacheQuality = fallbackCacheQuery?.quality
        val fallbackCacheIdentity = fallbackCacheQuery?.expectedIdentity
        val fallbackCached = if (!downloadOnly && allowOffline && cached == null && !isOffline &&
            order.contains(AudioQuality.Spatial) && originalScope != null && fallbackCacheQuality != null &&
            fallbackCacheIdentity != null
        ) audioCache.readComplete(
            request = request,
            scope = originalScope,
            id = id,
            quality = fallbackCacheQuality,
            highest = false,
            offline = false,
            provider = track.playbackProvider,
            expectedIdentity = requireNotNull(fallbackCacheIdentity),
            preferSpatialAudio = false,
            isUsable = { media -> playbackResourceCompatibleWithOutput(
                media, output, formatCanBeSpatialized = formatCanBeSpatialized(media.specification),
            ) },
        )?.takeIf { (_, media) -> playbackResourceCompatibleWithOutput(
            media, output, formatCanBeSpatialized = formatCanBeSpatialized(media.specification),
        ) } else null

        // The scheduler request that produced this resolution, so a playback confirmation is written
        // back onto exactly that entry and never onto another request's resource.
        var schedulerRequest: ResolutionRequest? = null
        fun resolveOnlineAt(targetPreference: PlaybackPreference, targetOrigin: PlaybackOrigin): ResolvedPlayback =
            if (targetOrigin.scriptId != null) {
                PlaybackStreams.resolve(
                    targetOrigin,
                    targetOrigin.requestedQuality ?: targetPreference.quality,
                    highest = targetOrigin.requestedToken == null && targetPreference.highest,
                    lx = lx,
                    qishuiCache = qishuiAudio,
                    output = output,
                    exactCustom = targetOrigin.requestedToken != null,
                    preferSpatialAudio = targetPreference.preferSpatialAudio,
                ).copy(account = null, accountRevision = null)
            } else if (attempt == PlaybackAttempt.Preview) {
                if (track.privateCloud || track.playbackProvider in readPlatformDirectory(preferences).disabled ||
                    !track.canPlayOfficialPreview() || targetPreference.sourceMode == PlaybackSourceMode.ThirdParty) {
                    throw TrackUnavailable()
                }
                PlaybackStreams.resolve(targetOrigin, targetPreference.quality, targetPreference.highest, lx, qishuiAudio, output,
                    preferSpatialAudio = targetPreference.preferSpatialAudio)
                    .copy(account = originalAccount.id, accountRevision = originalAccount)
            } else if (recovery == null && attempt == PlaybackAttempt.Official) runBlocking(CodaLogger.context(CodaLogger.current())) {
                // Reuse a verified prefetch result or join an in-flight lookup instead of racing again.
                val alternates = intent != PlaybackIntent.Version && preferences.getBoolean("alternate-streams", true)
                val aggregate = intent == PlaybackIntent.Aggregate
                schedulerRequest = ResolutionRequest(track, targetPreference, alternates, aggregate, verification)
                scheduler.resolve(track, targetPreference, alternates,
                    aggregate = aggregate, priority = ResolutionPriority.Playback,
                    requestContext = requestContext, verification = verification)
            } else runBlocking(CodaLogger.context(CodaLogger.current())) {
                routing.resolveReplacement(track, targetPreference,
                    intent != PlaybackIntent.Version && preferences.getBoolean("alternate-streams", true),
                    intent == PlaybackIntent.Aggregate, recovery, requestContext, verification)
            }

        fun online(): ResolvedPlayback {
            val fetched = resolveOnlineAt(preference, origin)
            if (fetched.audio.quality != AudioQuality.Spatial ||
                playbackResourceCompatibleWithOutput(
                    fetched.audio, output,
                    formatCanBeSpatialized = formatCanBeSpatialized(fetched.audio.specification),
                ) ||
                hasExactPlaybackResourceBinding(origin, recovery)) return fetched

            val fallback = fallbackQuality ?: throw TrackUnavailable("当前输出设备不支持此全景声资源")
            val fallbackPreference = preference.copy(quality = fallback, highest = false, preferSpatialAudio = false)
            val fallbackOrigin = origin.copy(requestedQuality = fallback, verifiedQuality = null)
            val compatible = resolveOnlineAt(fallbackPreference, fallbackOrigin)
            if (!playbackResourceCompatibleWithOutput(
                    compatible.audio, output,
                    formatCanBeSpatialized = formatCanBeSpatialized(compatible.audio.specification),
                )) {
                throw TrackUnavailable("当前输出设备没有可用的兼容音质")
            }
            return compatible.copy(
                preference = preference,
                accepted = AudioQualityPolicy.order(
                    compatible.audio.sourcePlatform?.let(CustomSourceScript::provider)
                        ?: compatible.origin.customProvider ?: track.playbackProvider,
                    preference.quality,
                    preference.highest,
                    preference.preferSpatialAudio,
                ),
            )
        }

        fun fromCache(entry: Pair<String, OfficialAudio>): ResolvedPlayback = entry.let { (key, media) ->
            ResolvedPlayback(origin, media, cacheKey = key, accepted = order, offline = true,
                account = originalAccount.id, accountRevision = originalAccount)
        }

        var stream = try {
            when {
                supplied != null -> supplied
                downloadOnly -> {
                    val offlineCandidate = bestQualifyingOffline
                    val selected = selectDownloadedPlayback(offlineCandidate?.second) {
                        throw TrackUnavailable("未找到可播放的下载文件")
                    }
                    chosenOfflineLease = offlineCandidate?.first
                    selected
                }
                bestQualifyingOffline != null -> {
                    chosenOfflineLease = bestQualifyingOffline.first
                    bestQualifyingOffline.second
                }
                cached != null -> fromCache(cached)
                else -> {
                    try {
                        val fetched = online()
                        val fb = bestFallbackOffline
                        if (fb != null && !fetched.audio.preview &&
                            shouldPreferOfflineOverOnline(fb.second.audio.quality, fetched.audio.quality)
                        ) {
                            chosenOfflineLease = fb.first
                            fb.second
                        } else if (fallbackCached != null && !fetched.audio.preview &&
                            shouldPreferOfflineOverOnline(fallbackCached.second.quality, fetched.audio.quality)
                        ) {
                            fromCache(fallbackCached)
                        } else {
                            fetched
                        }
                    } catch (onlineError: java.io.IOException) {
                        if (isPlaybackCancellation(onlineError)) throw onlineError
                        val fb = bestFallbackOffline
                        if (fb != null) {
                            chosenOfflineLease = fb.first
                            fb.second
                        } else if (fallbackCached != null) fromCache(fallbackCached) else throw onlineError
                    }
                }
            }
        } catch (error: Throwable) {
            releaseUnusedAcquiredOfflineLeases(chosenOfflineLease)
            throw error
        }

        if (requestContext != null && stream.origin.requestContext != requestContext) {
            stream = stream.copy(origin = stream.origin.copy(requestContext = requestContext))
        }

        // Release any unchosen offline lease immediately
        releaseUnusedAcquiredOfflineLeases(chosenOfflineLease)

        if (stream.authorityProvider() == offlineAccountProvider && stream.origin.scriptId == null &&
            !originalAccount.acceptsResolution(offlineAccountProvider, PlaybackStreams.accountRevision(offlineAccountProvider))) {
            chosenOfflineLease?.let(::releaseAcquiredOfflineLease)
            throw TrackUnavailable("播放账号已切换")
        }
        try {
            validate(stream)
        } catch (error: Throwable) {
            chosenOfflineLease?.let(::releaseAcquiredOfflineLease)
            throw error
        }

        val facts = stream.facts()
        val actualProvider = facts.platform ?: stream.origin.track.playbackProvider
        if (stream.audio.verification.inspected) {
            AudioClaimTrust.observe(
                source = stream.audio.sourceId ?: stream.audio.sourcePlatform ?: actualProvider?.name,
                declared = stream.audio.declaredQuality,
                actual = stream.audio.quality,
                revision = stream.audio.pluginMedia?.revision ?: stream.audio.sourceRevision,
                platform = stream.audio.sourcePlatform ?: actualProvider?.name,
                evidence = claimEvidenceId(stream.audio, stream.origin.track),
                complete = stream.audio.provesCompleteAudio(stream.origin.track),
            )
        }
        val sourceId = stream.audio.sourceId ?: stream.origin.scriptId
        val servingAccount = stream.accountRevision ?: if (sourceId == null) PlaybackStreams.accountRevision(actualProvider)
            else PlaybackAccount(null, "")
        val actualId = stream.audio.matchedTrackId ?: stream.origin.track.id
        val cacheScope = if (sourceId != null) customAudioCacheScope(sourceId, stream.audio.sourceRevision, actualProvider)
            else officialAudioCacheScope(actualProvider, servingAccount)
        val cacheIdentity = PlaybackCacheIdentity(
            sourceId = sourceId, platform = actualProvider, matchedTrackId = actualId,
            sourceRevision = stream.audio.sourceRevision,
            accountRevision = servingAccount.cacheFingerprint(),
            requestedQuality = stream.preference?.quality ?: stream.audio.requestedQuality ?: preference.quality,
            requestedHighest = stream.preference?.highest ?: highest,
            requestedToken = stream.audio.requestedToken,
            verifiedQuality = stream.audio.quality, durationMs = stream.audio.durationMs,
            targetDurationMs = stream.origin.track.duration, durationEvidence = stream.audio.durationEvidence,
            integrityVerified = stream.audio.verified && stream.audio.isFullFor(stream.origin.track, requireProof = sourceId != null),
            preview = stream.audio.preview,
            resourceIdentity = facts.resourceIdentity,
        ).let { base -> base.copy(bufferIdentity = streamingBufferIdentity(stream.audio, base).value) }
        val input = if (!stream.origin.local && !track.privateCloud &&
            !stream.audio.preview && cacheScope != null && stream.cacheKey == null &&
            (stream.audio.url.scheme == "https" || sourceId != null && stream.audio.url.scheme == "http")) {
            // Only an inspected resource may be published as a fact about this track; an uninspected
            // one is published by [confirmPlayback] once the player has read the media.
            if (stream.audio.verification.inspected) PlaybackAudioFacts.set(cacheScope, actualId, stream.audio)
            val destination = audioCache.remember(request, cacheScope, actualId, stream.audio, cacheIdentity)
            stream = stream.copy(cacheKey = destination.key?.takeUnless { it == request.key })
            if (resourceId != null) {
                val bufferedKey = stream.cacheKey
                if (bufferedKey != null && audioCache.isProvisional(bufferedKey)) {
                    pendingProvisional = ProvisionalBinding(bufferedKey, cacheScope, actualId, cacheIdentity)
                }
            }
            destination
        } else request.withUri(Uri.parse(stream.audio.url.toASCIIString())).let { input ->
            stream.cacheKey?.let { input.buildUpon().setKey(it).build() } ?: input
        }
        try {
            validate(stream.copy(accountRevision = servingAccount))
        } catch (error: Throwable) {
            chosenOfflineLease?.let(::releaseAcquiredOfflineLease)
            throw error
        }

        // Pin Qishui local decrypted cache file and Media3 cache key while ExoPlayer holds this resource
        val preparedBinding = if (usesPreparedCandidate) resourceId?.let(::takePreparedBinding) else null
        pendingPreparedBinding = preparedBinding
        val qishuiPin = preparedBinding?.qishuiPinToken ?: if (!stream.origin.local && stream.audio.url.scheme == "file") {
            runCatching { qishuiAudio.acquirePin(java.io.File(stream.audio.url)) }.getOrNull()
        } else null
        pendingQishuiPin = qishuiPin
        val media3Pin = preparedBinding?.media3PinToken ?: audioCache.acquirePin(stream.cacheKey)
        pendingMedia3Pin = media3Pin

        val resolvedRequest = authorizedSpec(input, stream, resourceId, requestContext)
        if (PlaybackOutput.snapshot().generation != outputSnapshot.generation) {
            throw TrackUnavailable("播放输出设备在解析期间发生变化")
        }
        val committed = stream.copy(account = servingAccount.id, accountRevision = servingAccount,
            preference = stream.preference ?: preference)
        val replaced = synchronized(leaseLock) {
            if (closed || Thread.currentThread().isInterrupted || resourceId != null && inFlight[resourceId] !== ticket)
                throw InterruptedIOException("播放请求已失效")
            if (!committed.hasCurrentAuthority()) throw TrackUnavailable("播放账号已切换")
            if (resourceId != null) synchronized(resolved) {
                PlaybackFailures.clear(resourceId)
                schedulerRequest?.let { resolutionRequests[resourceId] = it } ?: resolutionRequests.remove(resourceId)
                if (pendingProvisional != null) provisionalBindings[resourceId] = pendingProvisional
                else if (provisionalBindings[resourceId]?.key != stream.cacheKey) provisionalBindings.remove(resourceId)
                rememberResolved(resourceId, committed)
            }
            bindLeases(resourceId, chosenOfflineLease?.token ?: preparedBinding?.offlineToken, qishuiPin, media3Pin)
        }
        leaseBindingsCommitted = true
        chosenOfflineLease?.let { offlineStore.markPlayed(it.record.scope, it.record.trackId) }
        resourceId?.let { audioCache.mixUpdates.tryEmit(it) }
        replaced?.let { releaseBindings(listOf(it)) }
        pendingPreparedBinding = null
        pendingQishuiPin = null
        pendingMedia3Pin = null
        return resolvedRequest
        } catch (error: Throwable) {
            if (!leaseBindingsCommitted) {
                acquiredOfflineLeases.values.toList().forEach(::releaseAcquiredOfflineLease)
                pendingPreparedBinding?.let { releaseBindings(listOf(it)) }
                if (pendingPreparedBinding?.qishuiPinToken == null) pendingQishuiPin?.let(qishuiAudio::releasePin)
                if (pendingPreparedBinding?.media3PinToken == null) pendingMedia3Pin?.let(audioCache::releasePin)
            }
            throw error
        }
    }

    /**
     * Synchronizes active playback/prebuffer leases with ExoPlayer's live resource window.
     * Any lease not in [retainedResourceIds] is released immediately, allowing deferred
     * deletions from quality upgrades or cache trims to complete promptly.
     */
    fun syncActiveResources(retainedResourceIds: Set<String>, deferRelease: Boolean = false) {
        releaseAllLeases(retainedResourceIds, deferRelease)
    }

    fun close() {
        val reservations = synchronized(leaseLock) {
            closed = true
            localReservations.values.toList().also { localReservations.clear() }
        }
        releaseAllLeases(deferRelease = true)
        releaseBindings(reservations, defer = true)
    }

    fun releaseAllLeases(retainResourceIds: Set<String> = emptySet(), deferRelease: Boolean = false) {
        val toRelease = mutableListOf<LeaseBinding>()
        val abandoned = mutableSetOf<String>()
        synchronized(leaseLock) {
            inFlight.keys.retainAll(retainResourceIds)
            liveRequests.keys.retainAll(retainResourceIds)
            val iterator = leasesByResourceId.entries.iterator()
            while (iterator.hasNext()) {
                val (id, binding) = iterator.next()
                if (id !in retainResourceIds) {
                    toRelease += binding
                    iterator.remove()
                }
            }
            synchronized(resolved) {
                prepared.keys.retainAll(retainResourceIds)
                val preparedIterator = preparedBindings.entries.iterator()
                while (preparedIterator.hasNext()) {
                    val (id, binding) = preparedIterator.next()
                    if (id !in retainResourceIds) {
                        toRelease += binding
                        preparedIterator.remove()
                    }
                }
                localOnlyResourceIds.retainAll(retainResourceIds)
                provisionalBindings.entries.removeAll { (id, binding) ->
                    if (id in retainResourceIds) false else {
                        abandoned += binding.key
                        true
                    }
                }
            }
        }
        releaseBindings(toRelease, deferRelease)
        if (abandoned.isEmpty()) return

        // A new binding can reuse the same provisional bytes while cleanup waits
        // on IO. Never discard a live binding or downgrade a certified entry.
        val cleanup = {
            for (key in abandoned) {
                try {
                    val reused = synchronized(resolved) { provisionalBindings.values.any { it.key == key } }
                    if (!reused && audioCache.isProvisional(key)) audioCache.discard(key)
                } catch (error: Exception) {
                    LxLog.failure("playback", null, error)
                }
            }
        }
        if (deferRelease) dispatchDeferredRelease(cleanup) else cleanup()
    }

    /** Finds an output-compatible replacement only within authorized offline scopes or a full cache entry. */
    fun findLocalSpatialReplacement(
        current: ResolvedPlayback,
        outputSnapshot: PlaybackOutputSnapshot = PlaybackOutput.snapshot(),
        preference: PlaybackPreference,
        intent: PlaybackIntent,
        requestedOfflineScope: String?,
        cacheRequest: DataSpec,
        allowAdaptedIdentity: Boolean = false,
        apiLevel: Int = android.os.Build.VERSION.SDK_INT,
        formatCanBeSpatialized: (AudioSpecification?) -> Boolean = outputSnapshot::canBeSpatialized,
    ): LocalSpatialReplacement? {
        val track = current.origin.track
        if (!current.offline && !current.origin.local) return null
        if (track.localUri != null || preference.exact || track.privateCloud) return null
        if (hasExactPlaybackResourceBinding(current.origin, null)) return null
        val requestOrigin = if (allowAdaptedIdentity) current.origin.copy(resourceIdentity = null) else current.origin
        if (recoverableSpatialResult { validate(current) } == null) return null
        val output = outputSnapshot.capabilities

        val currentSpatialCompatible = playbackResourceCompatibleWithOutput(
            current.audio,
            output,
            apiLevel = apiLevel,
            formatCanBeSpatialized = recoverableSpatialResult {
                formatCanBeSpatialized(current.audio.specification)
            } == true,
            decoderSupported = current.audio.specification?.let { specification ->
                recoverableSpatialResult { offlineSupportsDecoder(specification) } == true
            } == true,
        )
        val wantsSpatial = preference.quality == AudioQuality.Spatial || preference.highest || preference.preferSpatialAudio
        val targetSpatial = when {
            current.audio.quality == AudioQuality.Spatial && !currentSpatialCompatible -> false
            current.audio.quality != AudioQuality.Spatial && current.audio.quality != AudioQuality.Master && wantsSpatial -> true
            else -> return null
        }
        val fallbackQuality = spatialFallbackQuality(preference, track.playbackProvider) ?: AudioQuality.HiRes
        fun eligible(audio: OfficialAudio): Boolean {
            val specification = audio.specification ?: return false
            if (!audio.isFullFor(track, requireProof = true) ||
                recoverableSpatialResult { offlineSupportsDecoder(specification) } != true) return false
            if (targetSpatial != (audio.quality == AudioQuality.Spatial)) return false
            if (audio.matchedTrackId != null && audio.matchedTrackId != track.id) return false
            return playbackResourceCompatibleWithOutput(
                audio,
                output,
                apiLevel = apiLevel,
                formatCanBeSpatialized = recoverableSpatialResult { formatCanBeSpatialized(specification) } == true,
                decoderSupported = true,
            )
        }
        fun isDifferent(candidate: ResolvedPlayback): Boolean {
            val sameCacheKey = candidate.cacheKey != null && candidate.cacheKey == current.cacheKey
            val sameIdentity = recoverableSpatialResult {
                audioResourceIdentity(candidate.audio) == audioResourceIdentity(current.audio)
            } ?: false
            return !sameCacheKey && !sameIdentity
        }
        fun forNewResource(stream: ResolvedPlayback) = stream.copy(
            origin = stream.origin.copy(requestContext = null),
            preference = preference,
            offline = true,
        )

        val needsOfficialAccount = preference.sourceMode != PlaybackSourceMode.ThirdParty && requestOrigin.scriptId == null
        val account = if (needsOfficialAccount) PlaybackStreams.accountRevision(track.playbackProvider)
            else PlaybackAccount(null, "")
        val officialScope = if (needsOfficialAccount) OfflineScope.forAccount(track.playbackProvider, account.id) else null
        val lookup = offlinePlaybackLookup(
            intent = intent,
            requestedScope = requestedOfflineScope,
            sourceMode = preference.sourceMode,
            officialScope = officialScope,
            attempt = requestOrigin.attempt,
            supplied = false,
            recovery = null,
            origin = requestOrigin,
            privateCloud = track.privateCloud,
        )
        if (!lookup.allowed) return null

        data class Candidate(val stream: ResolvedPlayback, val offlineToken: String? = null, val cacheKey: String? = null)
        val store = offlineStoreFor(context)
        val acquiredLeases = mutableListOf<OfflinePlaybackLease>()
        var retainedOfflineToken: String? = null
        var retainedCachePin: String? = null
        var acquiredCachePin: String? = null
        try {
            val candidates = mutableListOf<Candidate>()
            for (scope in lookup.withDeviceFiles(store, track.id, intent == PlaybackIntent.Download, preference.sourceMode,
                    requestOrigin.attempt == PlaybackAttempt.Custom)) {
                val lease = store.acquireLease(scope, track.id, markPlayed = false) ?: continue
                acquiredLeases += lease
                val probed = recoverableSpatialResult { offlineAudioProbe(lease.file.toURI(), track.duration) }
                    ?.takeIf { audio ->
                        audio.specification?.let { specification ->
                            recoverableSpatialResult { offlineSupportsDecoder(specification) } == true
                        } == true && audio.isFullFor(track, requireProof = true)
                    }
                val stream = probed?.let {
                    recoverableSpatialResult {
                        resolveOfflineLease(lease, it, preference, requestOrigin, offlineSourceSnapshot(), lx::sourceRevision)
                    }
                }
                if (stream != null && eligible(stream.audio)) {
                    val candidate = forNewResource(stream)
                    if (candidate.origin.track.id == track.id && isDifferent(candidate)) {
                        candidates += Candidate(candidate, offlineToken = lease.token)
                    }
                }
            }

            if (audioCache.isEnabled() && needsOfficialAccount && !track.privateCloud) {
                val cacheScope = officialAudioCacheScope(track.playbackProvider, account)
                if (cacheScope != null) {
                    val expectedIdentity = PlaybackCacheIdentity(
                        sourceId = null,
                        platform = track.playbackProvider,
                        matchedTrackId = track.id,
                        sourceRevision = null,
                        accountRevision = account.cacheFingerprint(),
                        requestedQuality = preference.quality,
                        requestedHighest = preference.highest,
                        verifiedQuality = null,
                        durationMs = null,
                        targetDurationMs = track.duration,
                        durationEvidence = AudioHeader.DurationEvidence.Unknown,
                        integrityVerified = true,
                        preview = false,
                        resourceIdentity = requestOrigin.resourceIdentity,
                    )
                    val cacheRequestQuality = if (targetSpatial) preference.quality else fallbackQuality
                    val cacheIdentity = expectedIdentity.copy(
                        requestedQuality = cacheRequestQuality,
                        requestedHighest = targetSpatial && preference.highest,
                    )
                    val cached = audioCache.readComplete(
                        request = cacheRequest,
                        scope = cacheScope,
                        id = track.id,
                        quality = if (targetSpatial) AudioQuality.Spatial else cacheRequestQuality,
                        highest = targetSpatial && preference.highest,
                        offline = true,
                        provider = track.playbackProvider,
                        expectedIdentity = cacheIdentity,
                    preferSpatialAudio = targetSpatial,
                    isUsable = ::eligible,
                    )?.takeIf { (_, audio) -> eligible(audio) }
                    cached?.let { (key, audio) ->
                        val cachedStream = ResolvedPlayback(
                            origin = requestOrigin,
                            audio = audio,
                            cacheKey = key,
                            accepted = AudioQualityPolicy.order(
                                track.playbackProvider, preference.quality, preference.highest, preference.preferSpatialAudio,
                            ),
                            account = account.id,
                            accountRevision = account,
                            preference = preference,
                            offline = true,
                        )
                        val candidate = forNewResource(cachedStream)
                        if (isDifferent(candidate)) candidates += Candidate(candidate, cacheKey = key)
                    }
                }
            }

            val selected = candidates.maxWithOrNull(
                compareBy<Candidate> { it.stream.audio.quality?.let(::audioRank) ?: -1 }
                    .thenBy { it.stream.audio.bitrate ?: 0 },
            ) ?: return null
            if (PlaybackOutput.snapshot().generation != outputSnapshot.generation) return null
            val cachePin = selected.cacheKey?.let(audioCache::acquirePin)
            if (selected.cacheKey != null && cachePin == null) return null
            acquiredCachePin = cachePin
            val binding = when {
                selected.offlineToken != null -> LeaseBinding(offlineToken = selected.offlineToken)
                cachePin != null -> LeaseBinding(media3PinToken = cachePin)
                else -> null
            } ?: return null
            val reservationId = java.util.UUID.randomUUID().toString()
            synchronized(leaseLock) {
                if (closed || !selected.stream.hasCurrentAuthority()) return null
                localReservations[reservationId] = binding
            }
            retainedOfflineToken = binding.offlineToken
            retainedCachePin = binding.media3PinToken
            retainedOfflineToken?.let { token ->
                acquiredLeases.firstOrNull { it.token == token }?.let { store.markPlayed(it.record.scope, it.record.trackId) }
            }
            return LocalSpatialReplacement(selected.stream, reservationId)
        } finally {
            acquiredLeases.distinctBy(OfflinePlaybackLease::token).forEach { lease ->
                if (lease.token != retainedOfflineToken) store.releaseLease(lease.token)
            }
            if (acquiredCachePin != null && acquiredCachePin != retainedCachePin) {
                audioCache.releasePin(requireNotNull(acquiredCachePin))
            }
        }
    }

    internal val localSources by lazy {
        LocalPlaybackSources(offlineStoreFor(context), audioCache, lx, offlineAudioProbe, offlineSupportsDecoder,
            platforms = { MusicProvider.entries })
    }

    fun reserveLocal(track: Track, key: String): LocalSpatialReplacement {
        val copy = localSources.acquire(track, key)
        val binding = LeaseBinding(offlineToken = copy.lease, media3PinToken = copy.pin)
        try {
            validate(copy.stream)
            val reservation = java.util.UUID.randomUUID().toString()
            synchronized(leaseLock) {
                if (closed) throw TrackUnavailable("播放器已关闭")
                localReservations[reservation] = binding
            }
            return LocalSpatialReplacement(copy.stream.copy(manual = true), reservation)
        } catch (error: Throwable) {
            releaseBindings(listOf(binding))
            throw error
        }
    }

    fun isLocalSpatialAdaptationResource(resourceId: String): Boolean = synchronized(resolved) {
        resourceId in localOnlyResourceIds
    }

    fun releaseLocalSpatialReplacement(replacement: LocalSpatialReplacement) {
        val binding = synchronized(leaseLock) { localReservations.remove(replacement.reservationId) } ?: return
        releaseBindings(listOf(binding))
    }

    fun prepareLocalSpatialReplacement(resourceId: String, replacement: LocalSpatialReplacement) {
        releaseUncommittedLocalReplacement(resourceId)
        val evicted = mutableListOf<LeaseBinding>()
        // Move a reservation into the prepared set atomically with respect to close().
        synchronized(leaseLock) {
            val binding = localReservations.remove(replacement.reservationId)
                ?: throw TrackUnavailable("本地替代资源租约已失效")
            synchronized(resolved) {
                prepared[resourceId] = replacement.stream
                preparedBindings[resourceId] = binding
                localOnlyResourceIds += resourceId
                while (prepared.size > 8) {
                    val oldest = prepared.keys.first()
                    prepared.remove(oldest)
                    preparedBindings.remove(oldest)?.let(evicted::add)
                    localOnlyResourceIds.remove(oldest)
                }
            }
        }
        releaseBindings(evicted)
    }

    fun releaseUncommittedLocalReplacement(resourceId: String) {
        val binding = synchronized(resolved) {
            if (resourceId !in localOnlyResourceIds) return@synchronized null
            val pending = preparedBindings.remove(resourceId)
            prepared.remove(resourceId)
            localOnlyResourceIds.remove(resourceId)
            pending
        }
        binding?.let { releaseBindings(listOf(it)) }
    }

    private fun takePreparedBinding(resourceId: String): LeaseBinding? = synchronized(resolved) {
        preparedBindings.remove(resourceId)
    }

    fun validate(stream: ResolvedPlayback) {
        if (stream.deviceDownload && stream.offline && stream.origin.local && stream.audio.url.scheme == "file") return
        stream.audio.pluginMedia?.check()
        // LX playback uses the script's own enabled state and network grant.
        if (stream.origin.scriptId == null) {
            val provider = if (stream.origin.local) {
                stream.audio.sourcePlatform?.let(CustomSourceScript::provider) ?: stream.origin.track.playbackProvider
            } else stream.origin.track.playbackProvider
            if (provider in readPlatformDirectory(preferences).disabled) throw TrackUnavailable("播放平台已停用")
        }
        if (!stream.hasCurrentAuthority()) {
            throw TrackUnavailable("播放账号已切换")
        }
        if (stream.origin.local && stream.origin.scriptId != null) {
            val platform = stream.audio.sourcePlatform?.let(CustomSourceScript::provider)
            if (stream.audio.url.scheme != "file" || stream.audio.sourceId != stream.origin.scriptId ||
                stream.origin.customProvider != platform ||
                stream.origin.matchedTrackId != null && stream.audio.matchedTrackId != stream.origin.matchedTrackId ||
                stream.origin.resourceIdentity != null && audioResourceIdentity(stream.audio) != stream.origin.resourceIdentity ||
                stream.origin.requestedToken != null && stream.audio.requestedToken != stream.origin.requestedToken ||
                !customOfflineSourceAuthorityMatches(
                    sourceId = stream.audio.sourceId,
                    sourceRevision = stream.audio.sourceRevision,
                    sourcePlatform = platform,
                    matchedTrackId = stream.audio.matchedTrackId,
                    enabledSources = offlineSourceSnapshot(),
                    currentSourceRevision = lx::sourceRevision,
                )) {
                throw TrackUnavailable("离线第三方音源已停用或授权范围已变更")
            }
            return
        }
        stream.origin.scriptId?.let { id ->
            if (stream.audio.sourceId != id || stream.audio.sourceRevision == null ||
                stream.audio.sourceRevision != lx.sourceRevision(id) ||
                stream.audio.requestedToken != stream.origin.requestedToken && stream.origin.requestedToken != null) {
                throw TrackUnavailable("自定义音源版本或精确资源身份已变更")
            }
            val actualPlatform = stream.audio.sourcePlatform?.let(CustomSourceScript::provider)
                ?: stream.origin.customProvider
                ?: throw TrackUnavailable("自定义音源缺少可驗證的平台身份")
            if (stream.origin.customProvider != null && actualPlatform != stream.origin.customProvider) {
                throw TrackUnavailable("自定义音源平台与请求身份不一致")
            }
            val actualMatchedTrack = stream.audio.matchedTrackId
                ?: throw TrackUnavailable("自定义音源缺少匹配曲目身份")
            if (stream.origin.matchedTrackId != null && actualMatchedTrack != stream.origin.matchedTrackId) {
                throw TrackUnavailable("自定义音源匹配曲目与请求不一致")
            }
            if (stream.origin.resourceIdentity != null && audioResourceIdentity(stream.audio) != stream.origin.resourceIdentity) {
                throw TrackUnavailable("自定义音源资源身份与请求不一致")
            }
            if (stream.offline && stream.audio.url.scheme == PICKER_CACHE_SCHEME) {
                val cacheKey = stream.cacheKey
                if (cacheKey == null || !audioCache.isCompletelyCached(cacheKey) ||
                    !customOfflineSourceAuthorityMatches(id, stream.audio.sourceRevision, actualPlatform,
                        actualMatchedTrack, offlineSourceSnapshot(), lx::sourceRevision)) {
                    throw TrackUnavailable("缓存已失效")
                }
            } else lx.checkMediaAddress(id, stream.audio.url)
        }
    }

    private fun liveRequest(resourceId: String, requestId: String?) = synchronized(leaseLock) {
        !closed && requestId != null && liveRequests[resourceId] == requestId
    }

    fun authorizeMediaRequest(context: PlaybackDataSourceContext, uri: URI) {
        val scope = context.requestScope ?: throw TrackUnavailable("播放请求缺少身份校验信息")
        if (!liveRequest(context.resourceId, scope.requestContext?.requestId)) throw TrackUnavailable("播放请求已失效")
        val stream = lookup(context.resourceId) ?: throw TrackUnavailable("播放资源已过期")
        if (scope.kind != SourceResumeKind.Playback || scope.trackId != stream.origin.track.id ||
            scope.sourceId != stream.origin.scriptId ||
            scope.customProvider != (stream.audio.sourcePlatform?.let(CustomSourceScript::provider) ?: stream.origin.customProvider) ||
            scope.resourceIdentity != audioResourceIdentity(stream.audio) ||
            scope.requestedQuality != (stream.audio.requestedQuality ?: stream.origin.requestedQuality) ||
            scope.requestedToken != (stream.audio.requestedToken ?: stream.origin.requestedToken) ||
            scope.requestContext?.resourceId != context.resourceId ||
            scope.requestContext != stream.origin.requestContext) {
            throw TrackUnavailable("播放资源身份已变更")
        }
        validate(stream)
        scope.sourceId?.let { lx.checkMediaAddress(it, uri, scope) }
    }

    private fun describeLocalPlayback(request: DataSpec, document: JSONObject) {
        val id = document.string(RESOURCE_KEY) ?: return
        if (synchronized(resolved) { resolved.containsKey(id) }) return
        val track = runCatching { Track.fromJson(document) }.getOrNull() ?: return
        val url = runCatching { URI(request.uri.toString()) }.getOrNull() ?: return
        val bytes = runCatching {
            context.contentResolver.openAssetFileDescriptor(request.uri, "r")?.use { it.length.takeIf { length -> length > 0 } }
        }.getOrNull()
        rememberResolved(id, ResolvedPlayback(PlaybackOrigin(track, local = true), OfficialAudio(url, null, bytes)))
    }

    private fun rememberResolved(id: String, stream: ResolvedPlayback) = synchronized(resolved) {
        resolved[id] = stream
        while (resolved.size > 64) {
            val oldest = resolved.keys.first()
            resolved.remove(oldest)
            provisionalBindings.remove(oldest)
            resolutionRequests.remove(oldest)
        }
        Unit
    }

    /**
     * Writes an inspection result observed during playback back onto the resource it was observed on.
     *
     * Only the resolution that is still serving [resourceId] may be confirmed, and only for the
     * request that produced it, so a newer song, resource or playback request keeps its own state.
     * The short-term lookup cache only receives the confirmation for the very request that produced
     * this resource. Returns the confirmed resource, or null when nothing was confirmed.
     */
    fun confirmPlayback(
        resourceId: String,
        observed: ResolvedPlayback,
        requestId: String?,
        evidence: PlaybackMediaEvidence,
    ): ResolvedPlayback? {
        if (!liveRequest(resourceId, requestId) || !observed.hasCurrentAuthority()) return null
        val confirmed = if (observed.audio.verification.inspected) {
            val specification = observed.audio.specification ?: return null
            if (observed.audio.quality != evidence.quality || specification.mime != evidence.mime ||
                specification.sampleRate != evidence.sampleRate.coerceAtLeast(0) ||
                specification.bitsPerSample != evidence.bitsPerSample.coerceAtLeast(0) ||
                specification.channels != evidence.channels.coerceAtLeast(0) ||
                observed.audio.durationMs != evidence.measuredDurationMs?.takeIf { it > 0L }) return null
            observed.audio
        } else observed.audio.confirmedBy(evidence) ?: return null
        val updated = observed.copy(audio = confirmed)
        val (binding, request) = synchronized(resolved) {
            val current = resolved[resourceId]
            if (!playbackConfirmationMatchesCurrentRequest(current, observed, requestId)) return null
            resolved[resourceId] = updated
            if (prepared[resourceId] === observed) prepared[resourceId] = updated
            provisionalBindings[resourceId] to resolutionRequests[resourceId]
        }
        val sourceId = confirmed.sourceId ?: updated.origin.scriptId
        val stillCurrent = {
            val bound = synchronized(resolved) {
                resolved[resourceId] === updated &&
                    (binding == null || provisionalBindings[resourceId] === binding) &&
                    playbackConfirmationMatchesCurrentRequest(resolved[resourceId], updated, requestId)
            }
            bound && liveRequest(resourceId, requestId) && runCatching { validate(updated) }.isSuccess
        }
        var certified = false
        if (binding != null) {
            certified = try {
                val promoted = certifyProvisionalCache(binding.key, binding.scope, binding.trackId, confirmed, binding.identity.copy(
                    verifiedQuality = confirmed.quality,
                    durationMs = confirmed.durationMs,
                    durationEvidence = confirmed.durationEvidence,
                    integrityVerified = confirmed.verified &&
                        confirmed.isFullFor(updated.origin.track, requireProof = sourceId != null),
                    preview = confirmed.preview,
                ), stillCurrent)
                // certify() may swallow metadata-write failures; trust persisted state, not only its return value.
                promoted && !audioCache.isProvisional(binding.key)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Playback evidence remains valid even when cache I/O fails; leave its provisional
                // binding intact so this failure cannot erase the resource-to-entry association.
                LxLog.failure("playback", null, error)
                false
            }
        }
        if (!stillCurrent()) {
            if (binding != null) {
                val detached = synchronized(resolved) {
                    if (provisionalBindings[resourceId] === binding) {
                        provisionalBindings.remove(resourceId)
                        true
                    } else false
                }
                if (detached) audioCache.discard(binding.key)
            }
            return null
        }
        if (certified && binding != null) {
            val detached = synchronized(resolved) {
                // Keep the pending binding through the final current-resource check above. Removing it
                // earlier makes [stillCurrent] reject the very certification that just succeeded.
                if (resolved[resourceId] === updated && provisionalBindings[resourceId] === binding &&
                    playbackConfirmationMatchesCurrentRequest(resolved[resourceId], updated, requestId)) {
                    provisionalBindings.remove(resourceId)
                    true
                } else false
            }
            if (!detached) {
                val staleBindingDetached = synchronized(resolved) {
                    if (provisionalBindings[resourceId] === binding) {
                        provisionalBindings.remove(resourceId)
                        true
                    } else false
                }
                if (staleBindingDetached) audioCache.discard(binding.key)
                return null
            }
        }
        scheduler.confirm(observed, updated, request)
        return updated
    }

    private fun officialCacheScope(track: Track, account: PlaybackAccount): String? = officialAudioCacheScope(track.playbackProvider, account)

    private fun bindLeases(
        resourceId: String?,
        offlineToken: String?,
        qishuiPinToken: String?,
        media3PinToken: String?,
    ): LeaseBinding? {
        if (offlineToken == null && qishuiPinToken == null && media3PinToken == null) return null
        val key = resourceId ?: offlineToken ?: qishuiPinToken ?: media3PinToken ?: return null
        return synchronized(leaseLock) {
            val prev = leasesByResourceId[key]
            val merged = LeaseBinding(
                offlineToken = offlineToken ?: prev?.offlineToken,
                qishuiPinToken = qishuiPinToken ?: prev?.qishuiPinToken,
                media3PinToken = media3PinToken ?: prev?.media3PinToken,
            )
            leasesByResourceId[key] = merged
            LeaseBinding(
                offlineToken = prev?.offlineToken?.takeIf { offlineToken != null && it != offlineToken },
                qishuiPinToken = prev?.qishuiPinToken?.takeIf { qishuiPinToken != null && it != qishuiPinToken },
                media3PinToken = prev?.media3PinToken?.takeIf { media3PinToken != null && it != media3PinToken },
            ).takeIf { it.offlineToken != null || it.qishuiPinToken != null || it.media3PinToken != null }
        }
    }

    private fun releaseBindings(bindings: List<LeaseBinding>, defer: Boolean = false) {
        if (bindings.isEmpty()) return
        if (!defer) {
            releaseBindingsNow(bindings)
            return
        }
        deferredReleases.enqueue(bindings)
    }

    private fun releaseBindingsNow(bindings: List<LeaseBinding>) {
        val needsOfflineStore = bindings.any { it.offlineToken != null }
        val store = if (needsOfflineStore) try {
            offlineStoreFor(context)
        } catch (error: Exception) {
            LxLog.failure("playback", null, error)
            null
        } else null
        for (binding in bindings) {
            if (store != null) runCatching { binding.offlineToken?.let(store::releaseLease) }
                .onFailure { LxLog.failure("playback", null, it) }
            runCatching { binding.qishuiPinToken?.let(qishuiAudio::releasePin) }
                .onFailure { LxLog.failure("playback", null, it) }
            runCatching { binding.media3PinToken?.let(audioCache::releasePin) }
                .onFailure { LxLog.failure("playback", null, it) }
        }
    }

    fun selected(id: String?): ResolvedPlayback? = synchronized(resolved) { resolved[id] ?: prepared[id] }

    fun lookup(id: String?): ResolvedPlayback? = synchronized(resolved) { resolved[id] }

    fun prepare(id: String, stream: ResolvedPlayback) {
        releaseUncommittedLocalReplacement(id)
        val evicted = mutableListOf<LeaseBinding>()
        synchronized(resolved) {
            prepared[id] = stream
            while (prepared.size > 8) {
                val oldest = prepared.keys.first()
                prepared.remove(oldest)
                preparedBindings.remove(oldest)?.let(evicted::add)
                localOnlyResourceIds.remove(oldest)
            }
        }
        releaseBindings(evicted)
    }

    companion object {
        /**
         * Determines whether a locally downloaded offline file satisfies the user's
         * current playback quality preference without blocking higher online tiers.
         *
         * - Offline: any verified complete offline download is accepted.
         * - Online + special tier requested (Spatial/Effect): requires exact tier match.
         * - Online + alwaysHighest: requires reaching the top tier in the provider's policy order.
         * - Online + fixed quality: accepts exact preference group or higher non-special tier;
         *   NEVER lets a lower-quality download (e.g. Standard) block a higher online tier (e.g. Lossless/HiRes).
         */
        internal fun offlineDownloadMeetsPreference(
            actual: AudioQuality?,
            requested: AudioQuality,
            highest: Boolean,
            provider: MusicProvider?,
            offline: Boolean,
            preferSpatialAudio: Boolean = false,
        ): Boolean {
            if (offline) return true
            if (actual == null) return false
            if (preferSpatialAudio && provider != null) return actual == AudioQuality.Spatial
            if (requested.isSpecial && !highest) return actual == requested
            val order = AudioQualityPolicy.order(provider, requested, highest)
            val top = order.firstOrNull() ?: return false
            return if (highest) {
                actual == top || (!actual.isSpecial && !top.isSpecial && audioRank(actual) >= audioRank(top))
            } else {
                !actual.isSpecial && (
                    actual.preferenceGroup == requested.preferenceGroup ||
                        audioRank(actual) >= audioRank(requested.preferenceGroup)
                    )
            }
        }

        /**
         * When an online fetch returns a quality equal to or lower than an already-downloaded
         * verified offline copy, prefer the local offline copy to avoid redundant network streaming.
         */
        internal fun shouldPreferOfflineOverOnline(offlineQuality: AudioQuality?, onlineQuality: AudioQuality?): Boolean {
            if (offlineQuality == null) return false
            if (onlineQuality == null) return true
            if (offlineQuality.isSpecial != onlineQuality.isSpecial) return false
            return audioRank(offlineQuality) >= audioRank(onlineQuality)
        }
    }
}
