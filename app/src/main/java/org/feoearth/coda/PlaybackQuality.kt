// SPDX-License-Identifier: AGPL-3.0-or-later
// Labels and quality selection follow Coda v0.1.4's NowPlayingQualityControl.
package org.feoearth.coda

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

internal data class PlaybackRequestContext(
    val resourceId: String,
    val queueSlotId: String?,
    val requestId: String,
)

internal data class PlaybackOrigin(
    val track: Track, val attempt: PlaybackAttempt = PlaybackAttempt.Official, val local: Boolean = false,
    val scriptId: String? = null, val customProvider: MusicProvider? = null,
    val matchedTrackId: String? = null, val requestedQuality: AudioQuality? = null,
    val requestedToken: String? = null, val verifiedQuality: AudioQuality? = null,
    val customPlatforms: List<MusicProvider> = emptyList(),
    val resourceDiscovery: Boolean = false,
    val requestPriority: LxRequestPriority = LxRequestPriority.Playback,
    internal val sharedRequestPriority: LxRequestPriorityState? = null,
    val resourceIdentity: String? = null,
    val requestContext: PlaybackRequestContext? = null,
    /** Whether this lookup may hand an uninspected resource straight to the player. */
    val verification: AudioVerificationPolicy = AudioVerificationPolicy.Strict,
    val foreignTrack: Track? = null,
) {
    val external get() = attempt == PlaybackAttempt.Custom || attempt == PlaybackAttempt.Plugin
}

internal data class PlaybackPreference(
    val quality: AudioQuality,
    val highest: Boolean,
    val exact: Boolean = false,
    val sourceMode: PlaybackSourceMode = PlaybackSourceMode.Automatic,
    val preferSpatialAudio: Boolean = false,
)

internal data class ResolvedPlayback(
    val origin: PlaybackOrigin, val audio: OfficialAudio, val referer: String? = null, val cacheKey: String? = null,
    val accepted: List<AudioQuality>? = null, val account: String? = null,
    val preference: PlaybackPreference? = null,
    val accountRevision: PlaybackAccount? = null,
    val previousFailures: Map<String, String> = emptyMap(),
    val offline: Boolean = false,
    val deviceDownload: Boolean = false,
    val manual: Boolean = false,
)

internal data class PlaybackQualityState(
    val item: String? = null,
    val trackId: String? = null,
    val origin: PlaybackOrigin? = null,
    val served: DetectedQuality? = null,
    val badge: DetectedQuality? = null,
    val switching: Boolean = false,
    val resource: PlaybackResourceFacts? = null,
    val sourceFailure: String? = null,
) {
    fun loading(item: String?, trackId: String?) = if (trackId == null) PlaybackQualityState()
        else PlaybackQualityState(item, trackId, badge = badge)

    fun resolved(origin: PlaybackOrigin, option: DetectedQuality?) = copy(
        origin = origin, served = option, badge = option,
    )
}

internal object PlayerQuality {
    val state = MutableStateFlow(PlaybackQualityState())
    val updates = state.asStateFlow()

    fun label(option: DetectedQuality): String {
        val title = option.pluginTitle ?: option.quality.label
        val bitrate = option.bitrate?.takeIf { it > 0 } ?: return title
        val rate = String.format(Locale.ROOT, "%.1f", bitrate / 1000.0).removeSuffix(".0")
        return "$title · " + (if (option.estimated) "约" else "") + "$rate kbps"
    }

    fun specDetail(option: DetectedQuality): String? = listOfNotNull(
        audioFormatLabel(option.mime),
        formatSampleRate(option.sampleRate),
        option.bitDepth?.takeIf { it > 0 }?.let { "$it bit" },
    ).joinToString(" · ").takeIf { it.isNotEmpty() }

    fun menuOptions(available: List<DetectedQuality>, served: DetectedQuality?): List<DetectedQuality> {
        val items = available.associateBy(DetectedQuality::quality).toMutableMap()
        if (served != null) {
            val existing = items[served.quality]
            if (existing == null || served.bitrate != null) {
                items[served.quality] = served.copy(
                    mime = served.mime ?: existing?.mime,
                    sampleRate = served.sampleRate ?: existing?.sampleRate,
                    bitDepth = served.bitDepth ?: existing?.bitDepth,
                )
            }
        }
        if (AudioQuality.Extra in items) items.remove(AudioQuality.Higher)
        return items.values.sortedBy { AudioQualityPolicy.settings.indexOf(it.quality.preferenceGroup) }
    }
}

internal fun audioFormatLabel(mime: String?): String? = when (mime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)) {
    null, "" -> null
    "audio/flac" -> "FLAC"
    "audio/alac" -> "ALAC"
    "audio/mp4a-latm", "audio/aac", "audio/mp4" -> "AAC"
    "audio/mpeg" -> "MP3"
    "audio/opus" -> "OPUS"
    "audio/vorbis", "audio/ogg" -> "OGG"
    "audio/raw", "audio/wav", "audio/x-wav" -> "WAV"
    "audio/x-aiff" -> "AIFF"
    "audio/eac3", "audio/eac3-joc" -> "Dolby"
    "audio/ac3" -> "AC3"
    else -> mime.substringAfterLast('/').uppercase(Locale.ROOT)
}

internal fun formatSampleRate(sampleRate: Int?): String? = sampleRate?.takeIf { it > 0 }?.let { hz ->
    val khz = String.format(Locale.ROOT, "%.1f", hz / 1000.0).removeSuffix(".0")
    "$khz kHz"
}

internal val AudioQuality.showsPlaybackWave: Boolean get() = isSpecial || this == AudioQuality.HiRes || this == AudioQuality.Lossless

internal fun bitrateBps(raw: Long?): Int? = raw?.takeIf { it > 0 }?.let {
    (if (it < 1_000) it * 1_000 else it).takeIf { rate -> rate <= Int.MAX_VALUE }?.toInt()
}

internal fun estimatedBitrate(bytes: Long?, duration: Long): Int? = if (bytes != null && bytes > 0 && duration > 0) {
    (bytes.toDouble() * 8_000 / duration).takeIf { it in 1.0..Int.MAX_VALUE.toDouble() }?.toInt()
} else null

internal fun decodedQuality(
    advertised: OfficialAudio?, mime: String?, sampleRate: Int, bitDepth: Int, bitrate: Int, duration: Long, channels: Int = 0,
): DetectedQuality? {
    val verified = advertised?.takeIf { it.verified }
    val specification = verified?.specification
    val reported = verified?.bitrate?.takeIf { it > 0 }
    val formatRate = bitrate.takeIf { it > 0 }
    val estimated = estimatedBitrate(advertised?.bytes, duration)
    val rate = formatRate ?: reported ?: estimated
    val lossless = mime in setOf("audio/flac", "audio/alac", "audio/raw", "audio/x-wav", "audio/wav", "audio/x-aiff")
    val special = verified?.quality?.takeIf {
        it.isSpecial && specification != null && when (it) {
            AudioQuality.Master -> lossless && specification.lossless
            AudioQuality.Spatial -> specification.mime == mime &&
                (channels <= 0 || channels == specification.channels)
            else -> specification.mime == mime || lossless && specification.lossless
        }
    }
    val resolvedDepth = (if (bitDepth > 0) bitDepth else specification?.bitsPerSample ?: 0).takeIf { it > 0 }
    val resolvedSampleRate = (if (sampleRate > 0) sampleRate else specification?.sampleRate ?: 0).takeIf { it > 0 }
    val tier = when {
        special != null -> special
        lossless -> {
            if ((resolvedSampleRate ?: 0) > 48_000 || (resolvedDepth ?: 0) > 16) AudioQuality.HiRes else AudioQuality.Lossless
        }
        mime in setOf("audio/mpeg", "audio/mp4a-latm", "audio/aac", "audio/opus", "audio/vorbis", "audio/ac3", "audio/eac3", "audio/eac3-joc") ->
            rate?.let(AudioHeader::lossyTier)
        else -> specification?.takeIf { it.mime == mime }?.tier(rate)
    } ?: return null
    return DetectedQuality(
        quality = tier,
        bitrate = rate,
        estimated = formatRate == null && (reported == null && estimated != null || advertised?.estimatedBitrate == true),
        mime = mime ?: specification?.mime,
        sampleRate = resolvedSampleRate,
        bitDepth = resolvedDepth,
        bitrateSource = when {
            formatRate != null -> AudioBitrateSource.PlaybackFormat
            reported != null -> verified?.bitrateSource ?: AudioBitrateSource.ProviderMetadata
            estimated != null -> AudioBitrateSource.FileEstimate
            else -> AudioBitrateSource.Unknown
        },
        pluginTitle = verified?.pluginTitle?.takeIf { tier == verified.quality },
        channels = channels.takeIf { it > 0 } ?: specification?.channels?.takeIf { it > 0 },
    )
}

internal data class PlaybackResourceFacts(
    val platform: MusicProvider?,
    val scriptId: String?,
    val quality: DetectedQuality?,
    val mime: String?,
    val bytes: Long?,
    val responseMs: Long?,
    val preview: Boolean = false,
    val local: Boolean = false,
    val cached: Boolean = false,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
    val durationMs: Long? = null,
    val sourceId: String? = null,
    val sourcePlatform: String? = null,
    val matchedTrackId: String? = null,
    val sourceRevision: String? = null,
    val requestedQuality: AudioQuality? = null,
    val requestedToken: String? = null,
    val verifiedQuality: AudioQuality? = null,
    val durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
    val resourceIdentity: String? = null,
    val requestedTokens: List<String> = emptyList(),
    val fileId: String? = null,
    val resourceIdentityStable: Boolean = false,
    val declaredQuality: AudioQuality? = null,
)

internal fun ResolvedPlayback.facts(detected: DetectedQuality? = null): PlaybackResourceFacts =
    PlaybackResourceFacts(
        audio.sourcePlatform?.let(CustomSourceScript::provider) ?: origin.customProvider ?: origin.track.playbackProvider,
        origin.scriptId,
        detected ?: audio.quality?.let {
            DetectedQuality(
                quality = it,
                pluginTitle = audio.pluginTitle,
                bitrate = audio.bitrate,
                estimated = audio.estimatedBitrate,
                mime = audio.specification?.mime,
                sampleRate = audio.specification?.sampleRate?.takeIf { rate -> rate > 0 },
                bitDepth = audio.specification?.bitsPerSample?.takeIf { depth -> depth > 0 },
                bitrateSource = audio.bitrateSource,
                channels = audio.specification?.channels?.takeIf { channelCount -> channelCount > 0 },
            )
        },
        audio.specification?.mime,
        audio.bytes,
        audio.responseMs,
        audio.preview,
        origin.local,
        offline && cacheKey != null,
        audio.specification?.sampleRate?.takeIf { it > 0 },
        audio.specification?.bitsPerSample?.takeIf { it > 0 },
        audio.specification?.channels?.takeIf { it > 0 },
        audio.durationMs?.takeIf { it > 0 },
        sourceId = audio.sourceId ?: origin.scriptId,
        sourcePlatform = audio.sourcePlatform,
        matchedTrackId = audio.matchedTrackId ?: origin.matchedTrackId,
        sourceRevision = audio.sourceRevision,
        requestedQuality = audio.requestedQuality ?: origin.requestedQuality,
        requestedToken = audio.requestedToken ?: origin.requestedToken,
        // Only an inspected resource may report a verified tier; an uninspected one reports none.
        verifiedQuality = if (audio.verification.inspected) detected?.quality ?: audio.quality ?: origin.verifiedQuality else null,
        declaredQuality = audio.declaredQuality,
        durationEvidence = audio.durationEvidence,
        resourceIdentity = audioResourceIdentity(audio),
        requestedTokens = listOfNotNull(audio.requestedToken ?: origin.requestedToken),
        fileId = audio.fileId,
        resourceIdentityStable = hasStableDownloadResourceIdentity(audio),
    )

internal fun hasStableDownloadResourceIdentity(audio: OfficialAudio): Boolean {
    val normalizedUrl = audio.url.normalize()
    val identity = audio.resourceIdentity?.trim()?.takeIf(String::isNotBlank)
    if (identity != null) return identity != customPlaybackResourceId(normalizedUrl) &&
        identity != normalizedUrl.toASCIIString() && identity != normalizedUrl.rawPath
    val fileId = audio.fileId?.trim()?.takeIf(String::isNotBlank) ?: return false
    return fileId != customPlaybackResourceId(normalizedUrl) &&
        fileId != normalizedUrl.toASCIIString() && fileId != normalizedUrl.rawPath
}

internal fun audioResourceIdentity(audio: OfficialAudio): String {
    audio.resourceIdentity?.let { return it }
    val spec = audio.specification
    val media = listOf(
        spec?.mime.orEmpty(), spec?.codecs.orEmpty(), spec?.sampleRate ?: 0,
        spec?.bitsPerSample ?: 0, spec?.channels ?: 0, spec?.bitrate ?: 0,
        audio.bytes ?: 0, audio.durationMs ?: 0,
    ).joinToString("|")
    return Hashing.sha256Hex("${audio.fileId ?: audio.url.toASCIIString()}|$media".toByteArray())
}
