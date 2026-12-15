// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.SharedPreferences
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Coordinates the session's capability snapshot. No script runtime is started by inventory(). */
@UnstableApi
internal class PlaybackPickerCatalog(
    private val preferences: SharedPreferences,
    private val routing: PlaybackRouting,
    private val scripts: LxSource,
    private val resources: PlaybackResourceResolver,
    private val options: PlaybackSourceOptions,
) {
    private fun platforms(track: Track): List<MusicProvider> {
        val directory = readPlatformDirectory(preferences)
        val candidates = if (track.canMatchPlaybackSource()) {
            listOfNotNull(track.playbackProvider) + MusicProvider.entries + PluginHub.providers(matching = true)
        } else listOfNotNull(track.playbackProvider)
        return candidates.distinct().filter { it !in directory.disabled && it.providesAudio() &&
            !it.previewOnly() && !PlaybackAccounts.version(it).expired }
    }

    suspend fun inventory(track: Track): List<PlaybackSourceOption> = runInterruptible(Dispatchers.IO) {
        val local = resources.localSources.options(track).filter { it.facts?.cached != true || it.facts.sourceId != null ||
            selectionPlatform(it) !in readPlatformDirectory(preferences).disabled }
        val online = platforms(track).flatMap { provider ->
            when {
                !provider.canProbeAudio() -> listOf(PlaybackSourceOption(provider.label,
                    PlaybackSelection.Platform(provider), error = "插件未获音质查询权限",
                    state = PlaybackSourceState.AuthorizationRequired))
                // Platform metadata is the counterpart of the original official/platform sections.
                // Standalone sources and LX always start from local declarations, even for metadata.
                !provider.foreignAudio() && PluginHub.supports(provider, "playback.audio@1", "qualityOptions") ->
                    listOf(PlaybackSourceOption(provider.label, PlaybackSelection.Platform(provider)))
                else -> {
                    val tiers = provider.declaredQualities().map { it.quality }
                    tiers.ifEmpty { listOf(null) }.map { tier ->
                        options.known(track, provider, tier) ?: PlaybackSourceOption(provider.label,
                            PlaybackSelection.Platform(provider, tier),
                            state = PlaybackSourceState.Unqueried, requestedQuality = tier)
                    }
                }
            }
        }
        val custom = if (RuntimeSafety.mode.extensions) scripts.tierInventory(track, routing.customPlatforms())
            else emptyList()
        local + online + custom
    }

    suspend fun platform(
        track: Track, provider: MusicProvider, grant: ResolvedPlayback?, preference: PlaybackPreference,
        detailed: Boolean, tier: AudioQuality?,
    ): List<PlaybackSourceOption> {
        if (provider !in platforms(track) || !provider.canProbeAudio()) return emptyList()
        val claims = if (detailed) {
            val origin = if (provider.foreignAudio()) PlaybackOrigin(track.copy(sourceId = provider.sourceId), foreignTrack = track)
                else PlaybackOrigin(routing.version(track, provider))
            platformTierClaims(origin)
        } else emptyList()
        if (detailed) {
            val offered = claims.ifEmpty { provider.declaredQualities() }
            val known = offered.mapNotNull { claim ->
                if (claim.restriction.isNullOrBlank()) options.known(track, provider, claim.quality) else null
            }
            // Listing tiers must never implicitly issue getAudioSource, which can be billed.
            return known + declaredTierRows(provider, offered, known)
        }
        val current = grant?.takeIf { it.origin.track.playbackProvider == provider &&
            it.audio.provesCompleteAudio(track) }
        if (current != null && (tier == null || tier == (current.audio.requestedQuality ?: current.audio.quality))) {
            return listOf(playbackSourceOption(current, provider.label))
        }
        return options.inspectPlatform(track, provider, null, preference.copy(highest = tier == null,
            preferSpatialAudio = tier == null && preference.preferSpatialAudio), requestQuality = tier)
    }
}

internal suspend fun platformTierClaims(origin: PlaybackOrigin): List<DetectedQuality> = try {
    runInterruptible(Dispatchers.IO) { PluginAudio.options(origin).distinctBy { it.quality } }
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    CodaLogger.event(LogModule.SOURCE, "tiers.metadata.failed", LogLevel.WARN)
    emptyList()
}

internal fun declaredTierRows(
    provider: MusicProvider, claims: List<DetectedQuality>, results: List<PlaybackSourceOption>,
): List<PlaybackSourceOption> = claims.filter { claim -> results.none { it.requestedQuality == claim.quality } }
    .map { claim ->
        val restricted = !claim.restriction.isNullOrBlank()
        PlaybackSourceOption(provider.label, PlaybackSelection.Platform(provider, claim.quality),
            error = claim.restriction, requestedQuality = claim.quality,
            offeredQuality = claim.offeredQuality ?: claim.quality,
            state = if (restricted) PlaybackSourceState.AuthorizationRequired else PlaybackSourceState.Unqueried)
    }
