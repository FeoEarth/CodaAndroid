// SPDX-License-Identifier: AGPL-3.0-or-later
// Audio tier identifiers follow Coda's unified audio-quality settings.
package org.feoearth.coda

import java.io.IOException
import java.io.InterruptedIOException

enum class AudioQuality(val wire: String, val label: String) {
    Standard("standard", "标准"),
    Higher("higher", "高品质"),
    Extra("exhigh", "高品质"),
    Lossless("lossless", "无损"),
    HiRes("hires", "高解析度无损"),
    Effect("jyeffect", "高清臻音"),
    Spatial("sky", "沉浸环绕声"),
    Master("jymaster", "超清母带");

    companion object {
        internal fun parse(value: String?) = entries.firstOrNull { it.wire == value }
        fun fromWire(value: String?) = parse(value) ?: Standard
    }
}

internal val AudioQuality.preferenceGroup get() = if (this == AudioQuality.Higher) AudioQuality.Extra else this

internal fun AudioQuality.fulfilledBy(actual: AudioQuality?): Boolean {
    if (actual == null) return false
    val order = AudioQualityPolicy.highest
    val want = order.indexOf(this)
    val got = order.indexOf(actual)
    return want >= 0 && got >= 0 && got <= want
}
internal val AudioQuality.isSpecial get() = when (this) {
    AudioQuality.Master, AudioQuality.Spatial, AudioQuality.Effect -> true
    else -> false
}

internal object AudioQualityPolicy {
    val basic = listOf(AudioQuality.HiRes, AudioQuality.Lossless, AudioQuality.Extra, AudioQuality.Higher, AudioQuality.Standard)
    val highest = listOf(AudioQuality.Master, AudioQuality.Spatial, AudioQuality.Effect) + basic
    val settings = highest.asReversed().filterNot { it == AudioQuality.Higher }

    fun order(
        provider: MusicProvider?, quality: AudioQuality, alwaysHighest: Boolean,
        preferSpatialAudio: Boolean = false,
    ): List<AudioQuality> {
        val order = order(quality, alwaysHighest, preferSpatialAudio)
        return if (provider == null) order.filterNot(AudioQuality::isSpecial) else order
    }

    fun order(quality: AudioQuality, alwaysHighest: Boolean, preferSpatialAudio: Boolean) =
        when {
            quality == AudioQuality.Spatial -> listOf(AudioQuality.Spatial) + basic
            preferSpatialAudio -> listOf(AudioQuality.Spatial) + if (alwaysHighest) {
                highest.filterNot { it == AudioQuality.Spatial }
            } else if (quality.isSpecial) {
                listOf(quality) + basic
            } else {
                basic.dropWhile { it != quality.preferenceGroup }
            }
            alwaysHighest -> highest
            quality.isSpecial -> listOf(quality) + basic
            else -> basic.dropWhile { it != quality.preferenceGroup }
        }
}

internal data class RejectedAudio(
    val variants: Set<String> = emptySet(),
    val files: Set<String> = emptySet(),
) {
    fun without(audio: OfficialAudio): RejectedAudio =
        RejectedAudio(variants + listOfNotNull(audio.tierCode), files + audio.identity)

    fun accepts(audio: OfficialAudio): Boolean = audio.tierCode !in variants && audio.identity !in files

    private val OfficialAudio.identity get() = fileId ?: url.rawPath.orEmpty().ifBlank { url.toASCIIString() }
}

internal fun checkAudioRequest() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("音质请求已取消")
}

internal class AudioCandidates(
    val order: List<AudioQuality>, private val rejected: RejectedAudio,
    private val supportsDecoder: (AudioSpecification) -> Boolean = AudioSpecification::hasDecoder,
) {
    private var rank = Int.MAX_VALUE
    private var best: OfficialAudio? = null
    private var lastError: IOException? = null

    fun offer(audio: OfficialAudio?, fallback: Boolean = false) {
        if (audio == null || !rejected.accepts(audio) || audio.specification?.let(supportsDecoder) == false) return
        val actual = audio.quality
        val index = when {
            actual == null && fallback -> order.size
            actual == null -> -1
            else -> order.indexOfFirst { requested -> requested.fulfilledBy(actual) }
        }
        if (index in 0 until rank) {
            rank = index
            best = audio
        }
    }

    fun tryResource(fetch: () -> OfficialAudio?): OfficialAudio? {
        checkAudioRequest()
        return try {
            fetch()
        } catch (error: IOException) {
            checkAudioRequest()
            if (lastError !is SourceHttpBlocked && (error !is TrackUnavailable || lastError == null)) lastError = error
            null
        }
    }

    fun canStop(requested: AudioQuality): Boolean = rank <= order.indexOf(requested)
    fun result(): OfficialAudio = best ?: throw (lastError ?: TrackUnavailable())
}

internal fun Iterable<OfficialAudio>.qualityOptions(
    supportsDecoder: (AudioSpecification) -> Boolean = AudioSpecification::hasDecoder,
): List<DetectedQuality> {
    val merged = linkedMapOf<List<Any?>, DetectedQuality>()
    for ((index, audio) in withIndex()) {
        if (!audio.verified || audio.preview || audio.specification?.let(supportsDecoder) == false) continue
        val quality = audio.quality ?: continue
        val spec = audio.specification
        val mappings = if (audio.requestMappings.isNotEmpty()) audio.requestMappings else listOfNotNull(
            if (audio.sourcePlatform != null && audio.requestedToken != null && audio.matchedTrackId != null) {
                CustomAudioToken(audio.sourcePlatform, audio.requestedToken, audio.matchedTrackId)
            } else null,
        )
        val sourceIdentity = (mappings.map { it.platform to it.matchedTrackId } + listOfNotNull(
            if (audio.sourcePlatform != null || audio.matchedTrackId != null) {
                audio.sourcePlatform.orEmpty() to audio.matchedTrackId.orEmpty()
            } else null,
        )).distinct().sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
        val detected = DetectedQuality(
            quality = quality,
            bitrate = audio.bitrate,
            estimated = audio.estimatedBitrate,
            mime = spec?.mime,
            sampleRate = spec?.sampleRate?.takeIf { it > 0 },
            bitDepth = spec?.bitsPerSample?.takeIf { it > 0 },
            bitrateSource = audio.bitrateSource,
            channels = spec?.channels?.takeIf { it > 0 },
            codecs = spec?.codecs,
            resourceIdentity = audio.fileId ?: audio.url.toASCIIString().ifBlank { "unidentified:$index" },
            requestMappings = mappings,
        )
        val key = listOf(
            detected.resourceIdentity, sourceIdentity, detected.quality, detected.mime, detected.codecs, detected.sampleRate,
            detected.bitDepth, detected.channels, detected.bitrate, detected.estimated, detected.bitrateSource,
        )
        val existing = merged[key]
        merged[key] = if (existing == null) detected else existing.copy(
            requestMappings = (existing.requestMappings + detected.requestMappings).distinct(),
        )
    }
    return merged.values.sortedWith(
        compareBy<DetectedQuality> { AudioQualityPolicy.highest.indexOf(it.quality).takeIf { rank -> rank >= 0 } ?: Int.MAX_VALUE }
            .thenBy { it.mime.orEmpty() }
            .thenByDescending { it.sampleRate ?: 0 }
            .thenByDescending { it.bitDepth ?: 0 }
            .thenByDescending { it.channels ?: 0 }
            .thenByDescending { it.bitrateSource.trustRank }
            .thenByDescending { it.bitrate ?: 0 }
            .thenBy { option ->
                option.requestMappings.map { it.platform to it.matchedTrackId }
                    .distinct()
                    .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
                    .joinToString("\u0000") { (platform, matchedTrackId) ->
                        "${platform.length}:$platform${matchedTrackId.length}:$matchedTrackId"
                    }
            }
            .thenBy { it.resourceIdentity.orEmpty() },
    )
}

// Some providers have playback but do not implement the editable cloud library.
internal val Track.playbackProvider: MusicProvider?
    get() = if (localUri != null) null else when {
        sourceId != null -> MusicProvider.decode(sourceId)
        else -> legacyTrackProvider(id)
    }
