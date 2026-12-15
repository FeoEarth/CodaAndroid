// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** A playback URL does not confer download rights. Resolve the same tier in the download scope. */
internal class DownloadPickerCatalog(
    private val context: Context, private val track: Track, private val scripts: LxSource,
    private val preference: DownloadQualityPreference,
) : PlaybackSourceQueryPort {
    private val directory by lazy { readPlatformDirectory(Library(context).preferences) }
    private val routing by lazy {
        PlaybackRouting(platformOrder = { directory.order },
            usable = { it !in directory.disabled && it.providesAudio() }) { _, _, _ ->
            error("Only recording matching is available in the download catalog")
        }
    }

    suspend fun inventory(): List<PlaybackSourceOption> = runInterruptible(Dispatchers.IO) {
        if (track.localUri != null || track.privateCloud) return@runInterruptible emptyList()
        val official = (listOfNotNull(track.playbackProvider) + directory.order).distinct().mapNotNull { provider ->
            if (provider in directory.disabled || provider.foreignAudio() || !provider.providesAudio() ||
                provider.previewOnly()) return@mapNotNull null
            val authorized = PlatformDownloadAuthorization.activeDownloadScope(context, provider) != null
            val restriction = when {
                !provider.allowsDownload() -> "插件未授权下载或平台限制保存"
                !authorized -> "当前账号没有下载权限"
                !provider.canProbeAudio() -> "插件未授权音质查询"
                else -> null
            }
            PlaybackSourceOption(provider.label, PlaybackSelection.Platform(provider),
                error = restriction, state = if (restriction != null) PlaybackSourceState.AuthorizationRequired
                    else PlaybackSourceState.Loading)
        }
        official + scripts.tierInventory(track, CustomSourceScript.platformProviders.toList())
    }

    override suspend fun query(request: PlaybackSourceQueryRequest): PlaybackSourceQueryResponse {
        val selection = request.detail
        if (selection is PlaybackSelection.Script) {
            return PlaybackSourceQueryResponse(listOfNotNull(scripts.downloadTier(track, selection)))
        }
        val provider = (selection as PlaybackSelection.Platform).provider
        val pending = PlaybackSourceOption(provider.label, selection, requestedQuality = request.requestQuality)
        var claims = emptyList<DetectedQuality>()
        val result = querySingleTier(pending) {
            val scope = PlatformDownloadAuthorization.activeDownloadScope(context, provider)
                ?: throw TrackUnavailable("下载授权已失效")
            val match = routing.version(track, provider)
            if (!isSafeOfficialDownloadMatch(track, provider, match)) throw TrackUnavailable("未找到同一录音")
            if (request.detailed) claims = platformTierClaims(PlaybackOrigin(match))
            val allowed = claims.filter { it.restriction.isNullOrBlank() }
            if (claims.isNotEmpty() && allowed.isEmpty()) return@querySingleTier null
            val requested = request.requestQuality ?: if (preference.alwaysHighest)
                allowed.maxByOrNull { audioRank(it.quality) }?.quality else preference.quality
            runInterruptible(Dispatchers.IO) {
                val resource = DownloadExecutor.resolveResource(context, provider, scope, match,
                    requested ?: preference.quality, alwaysHighest = requested == null && preference.alwaysHighest,
                    selection = DownloadSourceSelection(DownloadSelectionMode.Source, provider = provider,
                        matchedTrackId = match.id), probe = true)
                val tier = resource.quality ?: return@runInterruptible null
                val identity = downloadResourceIdentity(resource)
                val facts = PlaybackResourceFacts(provider, null, DetectedQuality(tier, resource.bitrate,
                    resource.estimatedBitrate, mime = resource.mime, sampleRate = resource.sampleRate,
                    bitDepth = resource.bitDepth, channels = resource.channels), resource.mime,
                    resource.bytes.takeIf { it > 0 }, null, sampleRate = resource.sampleRate,
                    bitDepth = resource.bitDepth, channels = resource.channels, durationMs = resource.durationMs,
                    requestedToken = resource.requestedToken ?: tier.wire, requestedQuality = requested ?: tier, verifiedQuality = tier,
                    matchedTrackId = resource.matchedTrackId ?: match.id, resourceIdentity = identity,
                    fileId = resource.fileId ?: resource.md5,
                    resourceIdentityStable = hasStableDownloadResourceIdentity(resource))
                PlaybackSourceOption(provider.label, PlaybackSelection.Platform(provider, tier, identity), facts)
            }
        }
        val resolved = if (claims.isNotEmpty() && claims.all { !it.restriction.isNullOrBlank() }) emptyList()
            else listOf(result)
        return PlaybackSourceQueryResponse(resolved + declaredTierRows(provider, claims, resolved))
    }
}
