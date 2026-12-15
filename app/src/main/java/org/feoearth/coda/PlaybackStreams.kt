package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.io.InterruptedIOException

internal data class PlaybackAccount(val id: String?, val credentialFingerprint: String, val epoch: Long = 0) {
    fun acceptsResolution(provider: MusicProvider?, current: PlaybackAccount) = this == current
}

internal object PlaybackStreams {
    fun accountScope(provider: MusicProvider?): String? = accountRevision(provider).id

    fun accountRevision(provider: MusicProvider?): PlaybackAccount = synchronized(PlaybackAccounts) {
        PlaybackAccount(provider?.let(PluginHub::accountId), provider?.let(PluginHub::revision).orEmpty(),
            PlaybackAccounts.version(provider).epoch)
    }

    fun resolve(
        origin: PlaybackOrigin, quality: AudioQuality, highest: Boolean, lx: LxSource, qishuiCache: QishuiAudioCache,
        output: AudioOutputCapabilities = PlaybackOutput.current, rejected: RejectedAudio = RejectedAudio(), exactCustom: Boolean = false,
        preferSpatialAudio: Boolean = false,
        mediaHttpClient: okhttp3.OkHttpClient = lxMediaClient,
        qishuiStreaming: Boolean = true,
    ): ResolvedPlayback {
        return loggedOperation(LogModule.PLAYBACK, "stream.resolve") {
            resolveInternal(origin, quality, highest, lx, qishuiCache, output, rejected, exactCustom, preferSpatialAudio,
                mediaHttpClient, qishuiStreaming)
        }
    }

    private fun resolveInternal(
        origin: PlaybackOrigin, quality: AudioQuality, highest: Boolean, lx: LxSource, qishuiCache: QishuiAudioCache,
        output: AudioOutputCapabilities, rejected: RejectedAudio, exactCustom: Boolean, preferSpatialAudio: Boolean,
        mediaHttpClient: okhttp3.OkHttpClient, qishuiStreaming: Boolean,
    ): ResolvedPlayback {
        val started = System.nanoTime()
        val track = origin.track
        if (origin.attempt == PlaybackAttempt.Custom) {
            val script = origin.scriptId ?: throw TrackUnavailable()
            if (origin.resourceDiscovery) {
                val audio = lx.audioResource(script, track, quality, exact = true,
                    pinnedProvider = origin.customProvider, pinnedToken = origin.requestedToken,
                    allowedProviders = origin.customPlatforms.toSet(), allowActualQualityMismatch = true,
                    resourceDiscovery = origin.resourceDiscovery,
                    requestPriority = origin.sharedRequestPriority?.current() ?: origin.requestPriority,
                    sharedRequestPriority = origin.sharedRequestPriority,
                    requiredResourceIdentity = origin.resourceIdentity, requestContext = origin.requestContext,
                    mediaHttpClient = mediaHttpClient)
                    ?: throw TrackUnavailable("所選資源目前不可用")
                val preciseOrigin = origin.copy(
                    customProvider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.customProvider,
                    matchedTrackId = audio.matchedTrackId,
                    requestedQuality = audio.requestedQuality,
                    requestedToken = audio.requestedToken,
                    verifiedQuality = audio.quality,
                    resourceIdentity = origin.resourceIdentity ?: audioResourceIdentity(audio),
                )
                return ResolvedPlayback(preciseOrigin, audio.copy(
                    responseMs = (System.nanoTime() - started) / 1_000_000,
                ), accepted = listOfNotNull(audio.quality))
            }
            if ((highest || preferSpatialAudio) && !exactCustom && origin.requestedToken == null &&
                origin.resourceIdentity == null
            ) {
                // Highest and spatial-preference modes compare one complete declared-token set.
                // Do not repeat that scan for every outer quality tier below.
                val audio = lx.audioResource(script, track, quality, exact = false,
                    highest = highest || preferSpatialAudio,
                    pinnedProvider = origin.customProvider, allowedProviders = origin.customPlatforms.toSet(),
                    allowActualQualityMismatch = true, requestPriority = origin.sharedRequestPriority?.current() ?: origin.requestPriority,
                    sharedRequestPriority = origin.sharedRequestPriority, rejected = rejected,
                    preferSpatialAudio = preferSpatialAudio, requestContext = origin.requestContext,
                    mediaHttpClient = mediaHttpClient)
                    ?: throw TrackUnavailable("所选自定义音源目前没有可用资源")
                val preciseOrigin = origin.copy(
                    customProvider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.customProvider,
                    matchedTrackId = audio.matchedTrackId,
                    requestedQuality = audio.requestedQuality ?: quality,
                    requestedToken = audio.requestedToken,
                    verifiedQuality = audio.quality,
                )
                return ResolvedPlayback(
                    preciseOrigin,
                    audio.copy(
                        tierCode = "lx/$script/${audio.quality?.wire ?: quality.wire}",
                        responseMs = (System.nanoTime() - started) / 1_000_000,
                    ),
                    accepted = AudioQualityPolicy.order(origin.customProvider, quality, highest, preferSpatialAudio),
                )
            }
            val order = if (exactCustom) listOf(quality) else if (highest || preferSpatialAudio) {
                AudioQualityPolicy.order(origin.customProvider, quality, highest, preferSpatialAudio)
            } else {
                val start = AudioQualityPolicy.basic.indexOf(quality.preferenceGroup)
                AudioQualityPolicy.basic.drop(if (start < 0) AudioQualityPolicy.basic.lastIndex else start)
            }
            val stagedQualityPlayback = !exactCustom && !highest && !preferSpatialAudio &&
                !origin.resourceDiscovery && origin.requestedToken == null && origin.resourceIdentity == null
            val boundResourcePlayback = !exactCustom && (origin.requestedToken != null || origin.resourceIdentity != null)
            if (stagedQualityPlayback || boundResourcePlayback) {
                val audio = lx.audioResource(
                    script, track, quality, exact = exactCustom,
                    pinnedProvider = origin.customProvider,
                    pinnedToken = origin.requestedToken,
                    allowedProviders = origin.customPlatforms.toSet(),
                    allowActualQualityMismatch = if (boundResourcePlayback) customActualQualityMismatchAllowed(origin) else true,
                    requestPriority = origin.sharedRequestPriority?.current() ?: origin.requestPriority,
                    sharedRequestPriority = origin.sharedRequestPriority,
                    rejected = rejected,
                    requiredResourceIdentity = origin.resourceIdentity,
                    requestContext = origin.requestContext,
                    mediaHttpClient = mediaHttpClient,
                    verification = origin.verification,
                ) ?: throw TrackUnavailable("所选自定义音源目前没有可用资源")
                val selected = audio.copy(
                    tierCode = "lx/$script/${audio.quality?.wire ?: quality.wire}",
                    responseMs = audio.responseMs ?: (System.nanoTime() - started) / 1_000_000,
                )
                val preciseOrigin = origin.copy(
                    customProvider = selected.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.customProvider,
                    matchedTrackId = selected.matchedTrackId,
                    requestedQuality = selected.requestedQuality ?: quality,
                    requestedToken = selected.requestedToken,
                    verifiedQuality = selected.quality,
                    resourceIdentity = audioResourceIdentity(selected),
                )
                return ResolvedPlayback(preciseOrigin, selected, accepted = order)
            }
            val choices = AudioCandidates(order, rejected)
            for (tier in order) {
                if ("lx/$script/${tier.wire}" in rejected.variants) continue
                choices.offer(choices.tryResource {
                    // Tokens request a resource; the media probe, not the token label, determines its quality.
                    // Exact selected tokens remain strict unless a verified resource identity pins the row.
                    lx.audioResource(script, track, tier, exact = exactCustom,
                        pinnedProvider = origin.customProvider, pinnedToken = origin.requestedToken,
                        allowedProviders = origin.customPlatforms.toSet(),
                        allowActualQualityMismatch = customActualQualityMismatchAllowed(origin),
                        resourceDiscovery = origin.resourceDiscovery,
                        requestPriority = origin.sharedRequestPriority?.current() ?: origin.requestPriority,
                    sharedRequestPriority = origin.sharedRequestPriority,
                        preferSpatialAudio = preferSpatialAudio,
                        requiredResourceIdentity = origin.resourceIdentity, requestContext = origin.requestContext,
                        mediaHttpClient = mediaHttpClient, verification = origin.verification)
                        ?.copy(tierCode = "lx/$script/${tier.wire}")
                }, fallback = tier == AudioQuality.Standard)
                if (choices.canStop(tier)) break
            }
            val audio = choices.result()
            val preciseOrigin = origin.copy(
                customProvider = audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.customProvider,
                matchedTrackId = audio.matchedTrackId,
                requestedQuality = audio.requestedQuality ?: quality,
                requestedToken = audio.requestedToken,
                verifiedQuality = audio.quality,
                resourceIdentity = origin.resourceIdentity ?: audioResourceIdentity(audio),
            )
            return ResolvedPlayback(preciseOrigin, audio.copy(responseMs = (System.nanoTime() - started) / 1_000_000), accepted = order)
        }
        if (track.playbackProvider?.let(PluginHub::isScript) != true)
            throw TrackUnavailable("来源未启用，请在「设置 → 插件」中安装或启用对应插件")
        return PluginAudio.resolve(origin, quality, highest, preferSpatialAudio, qishuiCache, rejected, qishuiStreaming)
    }

    fun options(
        origin: PlaybackOrigin,
        lx: LxSource,
        qishuiCache: QishuiAudioCache,
        output: AudioOutputCapabilities,
        mediaHttpClient: okhttp3.OkHttpClient = lxMediaClient,
    ): List<DetectedQuality> {
        if (origin.local) return emptyList()
        if (origin.attempt == PlaybackAttempt.Custom) {
            val script = origin.scriptId ?: return emptyList()
            val provider = origin.customProvider ?: return emptyList()
            val tokens = lx.declaredTokens(script, provider).take(MAX_CUSTOM_RESOURCE_TOKENS)
            if (tokens.isEmpty()) return emptyList()
            val sourceRevision = lx.sourceRevision(script) ?: throw IOException("无法确认音源版本")
            val found = collectCustomAudioCandidates(tokens, sourceRevision, { lx.sourceRevision(script) }) { token ->
                val quality = CustomSourceScript.qualityOf(token) ?: AudioQuality.Standard
                lx.audioResource(script, origin.track, quality, exact = true,
                    pinnedProvider = provider, pinnedToken = token, allowedProviders = setOf(provider),
                    allowActualQualityMismatch = true, resourceDiscovery = true,
                    requestPriority = LxRequestPriority.Probe, mediaHttpClient = mediaHttpClient)
            }
            return found.qualityOptions(AudioSpecification::hasDecoder)
        }
        return PluginAudio.options(origin)
    }

    internal fun probeOptions(
        tiers: List<AudioQuality>, resolve: (AudioQuality) -> OfficialAudio?,
        supportsDecoder: (AudioSpecification) -> Boolean = AudioSpecification::hasDecoder,
    ): List<DetectedQuality> {
        var failure: Exception? = null
        val found = mutableListOf<OfficialAudio>()
        for (tier in tiers) {
            if (Thread.currentThread().isInterrupted) throw LxQueryCancelled()
            try {
                val audio = resolve(tier)
                if (audio != null) found += audio
            } catch (error: LxServiceLimit) {
                failure = error
                break
            } catch (error: LxServiceUnavailable) {
                failure = error
                break
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: LxQueryCancelled) {
                throw error
            } catch (error: CustomSourceApprovalRequired) {
                throw error
            } catch (error: CustomSourceAccessDenied) {
                throw error
            } catch (error: InterruptedIOException) {
                if (classifyPlaybackFailure(error) == PlaybackFailureKind.Cancelled) throw LxQueryCancelled()
                failure = error
                break
            } catch (error: LxRequestTimeout) {
                failure = error
                break
            } catch (_: TrackUnavailable) {
                continue
            } catch (error: Exception) {
                failure = error
            }
        }
        if (found.isEmpty()) failure?.let { throw it }
        return found.qualityOptions(supportsDecoder)
    }
}

internal fun <T> collectCustomAudioCandidates(
    tokens: List<String>,
    sourceRevision: String,
    currentSourceRevision: () -> String?,
    resolve: (String) -> T?,
): List<T> {
    val found = mutableListOf<T>()
    var failure: Exception? = null
    for (token in tokens) {
        if (Thread.currentThread().isInterrupted) throw LxQueryCancelled()
        try {
            resolve(token)?.let(found::add)
        } catch (error: LxServiceLimit) {
            failure = error
            break
        } catch (error: LxServiceUnavailable) {
            failure = error
            break
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: LxQueryCancelled) {
            throw error
        } catch (error: InterruptedIOException) {
            if (classifyPlaybackFailure(error) == PlaybackFailureKind.Cancelled) throw LxQueryCancelled()
            failure = error
            break
        } catch (error: LxRequestTimeout) {
            failure = error
            break
        } catch (error: CustomSourceApprovalRequired) {
            if (currentSourceRevision() != sourceRevision) throw IOException("音源版本或授权已变更", error)
            failure = error
        } catch (error: CustomSourceAccessDenied) {
            if (currentSourceRevision() != sourceRevision) throw IOException("音源版本或授权已变更", error)
            failure = error
        } catch (error: Exception) {
            if (currentSourceRevision() != sourceRevision) throw IOException("音源版本或授权已变更", error)
            failure = error
        }
    }
    if (currentSourceRevision() != sourceRevision) throw IOException("音源版本或授权已变更")
    if (found.isEmpty()) failure?.let { throw it }
    return found
}

internal const val MAX_CUSTOM_RESOURCE_TOKENS = 16

internal fun customActualQualityMismatchAllowed(origin: PlaybackOrigin): Boolean =
    origin.resourceDiscovery || origin.resourceIdentity != null || origin.requestedToken == null

internal fun customQualityProbeTiers(tiers: List<AudioQuality>): List<AudioQuality> =
    tiers.distinctBy(CustomSourceScript::wantedToken).take(4)
