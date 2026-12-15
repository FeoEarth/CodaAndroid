// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

/** Restriction and tier mapping apply to the requested token. The transfer
 * independently checks the quality actually measured for that token. */
internal fun downloadTiers(
    claims: List<DetectedQuality>, requested: AudioQuality, highest: Boolean, pinned: AudioQuality? = null,
): List<AudioQuality> {
    if (claims.isEmpty()) return if (highest && pinned == null) AudioQualityPolicy.highest else listOf(pinned ?: requested)
    val allowed = claims.filter { it.restriction.isNullOrBlank() }
    if (pinned != null) return listOf(pinned).filter { tier -> allowed.any { it.quality == tier } }
    return allowed.filter { highest || (it.offeredQuality ?: it.quality).preferenceGroup == requested.preferenceGroup }
        .sortedByDescending { audioRank(it.offeredQuality ?: it.quality) }
        .map { it.quality }.distinct()
}

internal fun resolvePluginDownload(
    origin: PlaybackOrigin, requested: AudioQuality, highest: Boolean, selection: DownloadSourceSelection,
    cache: QishuiAudioCache, probe: Boolean,
): OfficialAudio {
    val provider = origin.track.playbackProvider ?: throw TrackUnavailable()
    val pinned = selection.requestedToken?.takeIf { selection.isExact }?.let {
        AudioQuality.parse(it) ?: throw TrackUnavailable("所选资源的音质标识无效")
    }
    val claims = PluginAudio.options(origin)
    val tiers = downloadTiers(claims, requested, highest, pinned)
    if (tiers.isEmpty()) {
        if (claims.any { !it.restriction.isNullOrBlank() && (highest || it.quality == (pinned ?: requested)) })
            throw DownloadNotAuthorizedException("平台限制下载所选音质")
        throw DownloadQualityUnavailable(requested, claims.filter { it.restriction.isNullOrBlank() }
            .maxByOrNull { audioRank(it.quality) }?.quality)
    }
    var best: OfficialAudio? = null
    var failure: TrackUnavailable? = null
    for (tier in tiers) {
        val offered = claims.firstOrNull { it.quality == tier }?.offeredQuality ?: tier
        if (highest && best != null && audioRank(best.quality) >= audioRank(offered)) break
        checkAudioRequest()
        val audio = try {
            PluginAudio.resolve(origin, tier, false, false, cache, RejectedAudio(), streaming = probe, download = true).audio
        } catch (error: TrackUnavailable) {
            if (probe || !provider.canProbeAudio()) throw error
            failure = error
            continue
        }
        if (!highest && audio.quality?.preferenceGroup == requested.preferenceGroup) return audio
        if (best == null || audioRank(audio.quality) > audioRank(best.quality)) best = audio
        if (probe || !provider.canProbeAudio() || claims.isEmpty()) break
    }
    return best ?: throw (failure ?: TrackUnavailable())
}
