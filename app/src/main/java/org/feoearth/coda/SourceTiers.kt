// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

/** Inventory is a local operation, even for scripts that charge for a failed lookup. */
internal fun customTierRows(
    track: Track, sources: List<CustomAudioSource>, providers: List<MusicProvider>,
    cached: (String, MusicProvider, String) -> OfficialAudio? = { _, _, _ -> null },
): List<PlaybackSourceOption> {
    if (track.privateCloud || track.localUri != null) return emptyList()
    return sources.filter(CustomAudioSource::enabled).flatMap { source ->
        providers.distinct().sortedBy { it != track.playbackProvider }.flatMap { provider ->
            val platform = CustomSourceScript.platform(provider)
            val tokens = CustomSourceScript.declaredTokens(source.capabilities[platform].orEmpty())
            tokens.map { token ->
                val tier = CustomSourceScript.qualityOf(token)
                val audio = cached(source.id, provider, token)
                if (audio != null && audio.verified && !audio.preview && audio.sourceId == source.id &&
                    audio.sourcePlatform == platform && audio.requestedToken == token && audio.isFullFor(track, true)) {
                    customTierResult(track, source.name, source.id, provider, token, audio)
                } else PlaybackSourceOption(source.name,
                    PlaybackSelection.Script(source.id, provider, tier, token, resourceDiscovery = true),
                    state = PlaybackSourceState.Unqueried, requestedQuality = tier)
            }
        }
    }
}

internal fun LxSource.tierInventory(track: Track, providers: List<MusicProvider>): List<PlaybackSourceOption> {
    val enabled = sources.value.filter { it.enabled && !isIsolated(it.id) }
    val revisions = enabled.associate { it.id to sourceRevision(it.id) }
    return customTierRows(track, enabled, providers) { id, provider, token ->
        revisions[id]?.let { cachedTier(track, id, it, provider, token) }
    }
}

internal fun customTierResult(
    track: Track, title: String, id: String, provider: MusicProvider, token: String, audio: OfficialAudio,
): PlaybackSourceOption {
    val stream = ResolvedPlayback(PlaybackOrigin(track, PlaybackAttempt.Custom, scriptId = id,
        customProvider = provider, requestedToken = token, resourceDiscovery = true), audio)
    return playbackSourceDiscoveryOption(title, id, provider, token,
        CustomSourceScript.qualityOf(token), audio.quality, stream.facts())
}

internal fun PlaybackSourceOption.isCustomTier() =
    selection is PlaybackSelection.Script || selection is PlaybackSelection.Platform && selection.provider.foreignAudio()

/** A platform can resolve the requested tier directly. Billed custom tiers remain query-first. */
internal fun PlaybackSourceOption.directPlatformChoice(): Boolean =
    selection is PlaybackSelection.Platform && !selection.provider.foreignAudio() &&
        selection.localKey == null && (state == PlaybackSourceState.Unqueried ||
        requestedQuality == null && state in setOf(PlaybackSourceState.Failed, PlaybackSourceState.NoMatch,
            PlaybackSourceState.Timeout, PlaybackSourceState.AuthorizationRequired))

internal val PlaybackSourceOption.localKey get() = (selection as? PlaybackSelection.Platform)?.localKey

internal val PlaybackSourceOption.canQuery get() = state in setOf(
    PlaybackSourceState.Unqueried, PlaybackSourceState.Failed, PlaybackSourceState.Timeout,
    PlaybackSourceState.RateLimited, PlaybackSourceState.NoMatch,
)

internal fun PlaybackSourceOption.sameTier(other: PlaybackSourceOption): Boolean {
    if (selectionSourceId(selection) != selectionSourceId(other.selection) ||
        selectionPlatform(this) != selectionPlatform(other)) return false
    val token = (selection as? PlaybackSelection.Script)?.token
    return if (token != null) token == (other.selection as? PlaybackSelection.Script)?.token ||
        token in other.facts?.requestedTokens.orEmpty() else requestedQuality == other.requestedQuality
}

internal suspend fun querySingleTier(
    pending: PlaybackSourceOption, resolve: suspend () -> PlaybackSourceOption?,
): PlaybackSourceOption {
    val result = try {
        withTimeoutOrNull(16_000) {
            resolve() ?: pending.copy(state = PlaybackSourceState.NoMatch, error = "暂无可用整曲")
        } ?: pending.copy(state = PlaybackSourceState.Timeout, error = "查询超时")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val reason = redactSecrets(playbackFailureMessage(error).take(160))
        val state = when (error) {
            is LxServiceLimit -> PlaybackSourceState.RateLimited
            is LxRequestTimeout, is java.net.SocketTimeoutException -> PlaybackSourceState.Timeout
            is CustomSourceApprovalRequired, is CustomSourceAccessDenied -> PlaybackSourceState.AuthorizationRequired
            else -> playbackSourceState(reason)
        }
        pending.copy(state = state, error = reason)
    }
    CodaLogger.event(LogModule.SOURCE, "tier.query", value = result.state.ordinal.toLong())
    return result
}

/** Download access is checked in the download scope. Never convert a playback grant to a download grant. */
internal suspend fun LxSource.downloadTier(track: Track, selection: PlaybackSelection.Script): PlaybackSourceOption? {
    val pin = CustomSourcePin.from(selection) ?: return null
    val source = find(pin.sourceId)?.takeIf { it.enabled } ?: return null
    return runInterruptible(Dispatchers.IO) {
        val audio = audioResource(pin.sourceId, track, pin.quality ?: AudioQuality.Standard, exact = true,
            pinnedProvider = pin.platform, pinnedToken = pin.token, allowedProviders = setOf(pin.platform),
            resourceDiscovery = true, allowActualQualityMismatch = true, requestPriority = LxRequestPriority.Download)
            ?: return@runInterruptible null
        if (!audio.verified || audio.preview || audio.quality == null || audio.sourceId != pin.sourceId ||
            audio.requestedToken != pin.token || audio.sourceRevision != sourceRevision(pin.sourceId) ||
            audio.sourcePlatform != CustomSourceScript.platform(pin.platform) || audio.matchedTrackId.isNullOrBlank()) {
            throw TrackUnavailable("下载资源身份或音质已变更")
        }
        customTierResult(track, source.name, pin.sourceId, pin.platform, pin.token, audio)
    }
}

internal fun PlaybackSourceOption.downloadOption(): DownloadProbeOption? {
    val choice = selection as? PlaybackSelection.Script
    val detail = facts ?: return null
    if (state != PlaybackSourceState.Available || detail.preview || error != null) return null
    return DownloadProbeOption(quality = detail.verifiedQuality ?: return null, bitrate = detail.quality?.bitrate,
        estimatedBitrate = detail.quality?.estimated == true, mime = detail.mime, sampleRate = detail.sampleRate,
        bitDepth = detail.bitDepth, bytes = detail.bytes, sourceId = choice?.id, sourceName = title,
        provider = selectionPlatform(this), sourceRevision = detail.sourceRevision, matchedTrackId = detail.matchedTrackId,
        requestedToken = choice?.token ?: detail.requestedToken, requestedTokens = detail.requestedTokens.toSet(),
        resourceIdentity = detail.resourceIdentity, channels = detail.channels,
        durationMs = detail.durationMs, fileId = detail.fileId, exactSelectable = detail.resourceIdentityStable)
}

/** Media3 can confirm a tier after the picker opened or after its signed URL has expired.
 * Display that fact only for the matching recording and token. It grants no download rights. */
internal fun PlaybackSourceQueryTree.showPlaying(playing: PlaybackResourceFacts?): PlaybackSourceQueryTree {
    val provider = playing?.platform ?: return this
    if (playing.local || playing.cached || playing.preview) return this
    val source = playing.scriptId ?: "${PlaybackSourceQueryTree.OFFICIAL_SOURCE_PREFIX}${provider.name}"
    val group = platform(source, provider) ?: return this
    val existing = group.rows.map { it.option }
    val index = existing.indexOfFirst { it.matchesCurrentPlayback(playing) }
    if (index < 0 && (playing.resourceIdentity == null || group.state == PlaybackSourceState.Loading)) return this
    val current = existing.getOrNull(index)
    val requested = playing.requestedQuality ?: current?.requestedQuality ?: playing.verifiedQuality
    val selection = if (playing.scriptId == null) {
        PlaybackSelection.Platform(provider, playing.verifiedQuality, playing.resourceIdentity)
    } else {
        PlaybackSelection.Script(playing.scriptId, provider, playing.verifiedQuality, playing.requestedToken,
            resourceDiscovery = true, resourceIdentity = playing.resourceIdentity)
    }
    val row = PlaybackSourceOption(group.title, selection, playing, requestedQuality = requested)
    val rows = existing.toMutableList()
    if (index < 0) rows += row else rows[index] = row
    return replacePlatform(generation, source, provider, rows)
}
