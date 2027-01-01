// SPDX-License-Identifier: AGPL-3.0-or-later
// Stream validation and CDN selection adapted from Coda v0.1.4.
package org.feoearth.coda

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.MpegAudioUtil
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class AudioProbeFailure(message: String) : IOException(message)

internal enum class AudioBitrateSource(val wire: String) {
    MediaHeader("media-header"), MediaExtractor("media-extractor"), FileEstimate("file-estimate"),
    ProviderMetadata("provider-metadata"), PlaybackFormat("playback-format"), Unknown("unknown");

    val trustRank: Int get() = when (this) {
        MediaHeader, MediaExtractor -> 5
        ProviderMetadata -> 4
        PlaybackFormat -> 3
        FileEstimate -> 1
        Unknown -> 0
    }

    companion object {
        fun parse(value: String?): AudioBitrateSource = entries.firstOrNull { it.wire == value } ?: Unknown
    }
}

/**
 * How far a resource's quality claim has actually been confirmed.
 *
 * A platform or custom source asserting a tier is not evidence that the bytes carry that tier, so
 * [Declared] is deliberately distinct from [Verified]. Only an inspected state may satisfy the
 * strict gates (verified cache writes, manual and automatic downloads, offline integrity
 * certification).
 *
 * The axis here is claim accuracy, not resource validity: a [Mismatch] resource was inspected and
 * is a complete, playable audio that simply serves a different tier than its source declared.
 * Callers that need "is this resource verified" must use [OfficialAudio.verified]; callers that
 * need "was the claim true" must use [OfficialAudio.claimAccurate].
 */
internal enum class AudioVerification {
    /** The source asserted a tier; the media itself has not been inspected. */
    Declared,

    /** The media was inspected and agrees with the asserted tier. */
    Verified,

    /** The media was inspected and contradicts the asserted tier. */
    Mismatch,

    /** Inspection was attempted but inconclusive, or no tier was asserted. */
    Unknown;

    /** Whether the media bytes were actually inspected to reach this state. */
    val inspected: Boolean get() = this == Verified || this == Mismatch
}

/** Classifies an inspected resource against the tier its source claimed. */
internal fun audioVerification(inspected: Boolean, declared: AudioQuality?, actual: AudioQuality?): AudioVerification = when {
    !inspected -> if (declared != null) AudioVerification.Declared else AudioVerification.Unknown
    declared == null || actual == null || declared == actual -> AudioVerification.Verified
    else -> AudioVerification.Mismatch
}

/**
 * A strong entity tag, or null when the server sent none or only a weak one.
 *
 * A weak tag explicitly allows the bytes behind it to differ, so it may never stand in for a
 * content identity; only a quoted, non-weak tag is taken as evidence of what the bytes are.
 */
internal fun strongEtag(value: String?): String? {
    val tag = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= 256 } ?: return null
    if (tag.length < 2 || !tag.startsWith("\"") || !tag.endsWith("\"")) return null
    if (tag.startsWith("W/") || tag.startsWith("w/")) return null
    return tag
}

internal data class OfficialAudio(
    val url: URI, val quality: AudioQuality?, val bytes: Long? = null, val bitrate: Int? = null,
    val fileId: String? = null, val verification: AudioVerification = AudioVerification.Unknown, val tierCode: String? = null,
    val estimatedBitrate: Boolean = false,
    val preview: Boolean = false,
    val specification: AudioSpecification? = null,
    val durationMs: Long? = null,
    val responseMs: Long? = null,
    val bitrateSource: AudioBitrateSource = if (bitrate != null) AudioBitrateSource.ProviderMetadata else AudioBitrateSource.Unknown,
    val durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
    val sourceId: String? = null,
    val sourcePlatform: String? = null,
    val matchedTrackId: String? = null,
    val sourceRevision: String? = null,
    val requestedToken: String? = null,
    val requestedQuality: AudioQuality? = null,
    val requestMappings: List<CustomAudioToken> = emptyList(),
    val resourceIdentity: String? = null,
    /** Server-declared resource expiry in epoch milliseconds; null means unknown, never infinite. */
    val expiresAtMs: Long? = null,
    /** Tier the platform or custom source asserted, before any media inspection. */
    val declaredQuality: AudioQuality? = null,
    /**
     * Identity the server itself vouches for, naming the bytes rather than the address that served
     * them. Null means nothing verifiable is known about the content, and buffered bytes may then
     * only ever be keyed by the exact request that produced them.
     */
    val contentIdentity: String? = null,
    val pluginMedia: PluginMedia? = null,
    val pluginTitle: String? = null,
) {
    /**
     * Whether the media itself was inspected and confirmed to be a complete, playable resource.
     *
     * This is deliberately independent of whether the source's tier claim turned out to be true:
     * a [AudioVerification.Mismatch] resource is still a verified resource, it simply serves a
     * different tier than its source declared. Verified cache writes, downloads, offline
     * certification and source optimisation keep using this gate.
     */
    val verified: Boolean get() = verification.inspected

    /** Whether the tier the source asserted matched the media that was actually served. */
    val claimAccurate: Boolean get() = verification != AudioVerification.Mismatch

    /** The tier a source claimed, falling back to whatever tier is recorded. */
    val claimedQuality: AudioQuality? get() = declaredQuality ?: quality

    /** Tier confirmed from the media itself; null while the resource is uninspected. */
    val actualQuality: AudioQuality? get() = if (verification.inspected) quality else null

    /** Whether the player may take this resource without a separate up-front probe. */
    val trustedForPlayback: Boolean get() = (verification.inspected || verification == AudioVerification.Declared) && !preview
}

/** Exact script requests that were empirically verified to return this same media resource. */
internal data class CustomAudioToken(
    val platform: String,
    val token: String,
    val matchedTrackId: String,
)

internal data class DetectedQuality(
    val quality: AudioQuality,
    val bitrate: Int? = null,
    val estimated: Boolean = false,
    val mime: String? = null,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val bitrateSource: AudioBitrateSource = AudioBitrateSource.Unknown,
    val channels: Int? = null,
    val codecs: String? = null,
    val resourceIdentity: String? = null,
    val requestMappings: List<CustomAudioToken> = emptyList(),
    val pluginTitle: String? = null,
    val restriction: String? = null,
    val offeredQuality: AudioQuality? = null,
) {
    val label: String get() = bitrate?.takeIf { it > 0 }?.let {
        quality.label + (if (estimated) " · 约 " else " · ") + (it / 1000) + " kbps"
    } ?: quality.label
}

internal data class AudioSpecification(
    val mime: String,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val channels: Int = 0,
    val bitrate: Int? = null,
    val codecs: String? = null,
) {
    val lossless: Boolean get() = mime in setOf("audio/flac", "audio/alac", "audio/raw")

    fun tier(rate: Int?): AudioQuality? = if (lossless) {
        if (sampleRate > 48_000 || bitsPerSample > 16) AudioQuality.HiRes else AudioQuality.Lossless
    } else (rate ?: bitrate)?.let(AudioHeader::lossyTier)
}

@OptIn(UnstableApi::class)
internal object AudioHeader {
    internal enum class DurationEvidence { Actual, Estimated, Unknown }
    internal data class DurationReading(val milliseconds: Long?, val evidence: DurationEvidence)
    private data class FlacStreamInfo(val sampleRate: Int, val bitsPerSample: Int, val channels: Int, val totalSamples: Long) {
        val durationMs: Long? get() = totalSamples.takeIf { it > 0 }?.let { it * 1_000 / sampleRate }
    }
    private fun bits(value: Byte) = value.toInt() and 255

    fun tier(data: ByteArray, mime: String?, rate: Int? = null): AudioQuality? {
        val specification = specification(data)
        if (specification != null) return specification.tier(rate)
        return rate?.takeIf { it > 0 && isLossy(data, mime) }?.let(::lossyTier)
    }

    fun specification(data: ByteArray): AudioSpecification? {
        flacStreamInfo(data)?.let { return AudioSpecification("audio/flac", it.sampleRate, it.bitsPerSample, it.channels) }
        if (data.size >= 12 && data.startsWithAscii("RIFF") && data.startsWithAscii("WAVE", 8)) {
            fun readLE(offset: Int, bytes: Int) =
                (0 until bytes).sumOf { bits(data[offset + it]) shl (it * 8) }
            var offset = 12
            while (offset <= data.size - 8) {
                val size = readLE(offset + 4, 4)
                val fmt = data.startsWithAscii("fmt ", offset)
                val start = offset + 8
                if (size < 0 || size > data.size - start) return null
                if (fmt && size >= 16) {
                    val type = readLE(start, 2)
                    val encoding = if (type == 0xfffe && size >= 40) readLE(start + 24, 2) else type
                    val pcm = encoding == 1 || encoding == 3
                    return AudioSpecification("audio/raw", readLE(start + 4, 4), readLE(start + 14, 2), readLE(start + 2, 2))
                        .takeIf { pcm && it.sampleRate > 0 && it.channels in 1..32 }
                }
                offset = start + size + size % 2
            }
        }
        var offset = 0
        if (data.size >= 10 && data.startsWithAscii("ID3")) {
            if ((6..9).any { bits(data[it]) and 0x80 != 0 }) return null
            offset = 10 + (6..9).fold(0) { size, index -> (size shl 7) or (bits(data[index]) and 127) }
            if (bits(data[5]) and 0x10 != 0) offset += 10
            if (offset > data.size - 7) return null
        }
        if (offset > data.size - 7) return null
        if (bits(data[offset]) == 0xff && bits(data[offset + 1]) and 0xf6 == 0xf0) {
            val first = adtsFrame(data, offset) ?: return null
            val next = adtsFrame(data, offset + first.frameLength)
            val averageBitrate = next?.takeIf { it.sampleRate == first.sampleRate && it.channels == first.channels }
                ?.let { ((first.frameLength + it.frameLength).toLong() * 8 * first.sampleRate /
                    (first.samples + it.samples)).toInt().takeIf { rate -> rate > 0 } }
            return AudioSpecification("audio/mp4a-latm", first.sampleRate, channels = first.channels,
                bitrate = averageBitrate, codecs = "mp4a.40.${first.profile + 1}")
        }
        if (bits(data[offset]) == 0x0b && bits(data[offset + 1]) == 0x77 && data.size - offset >= 16) {
            return runCatching {
                val header = ParsableBitArray(data).apply { position = offset * 8 }
                val info = Ac3Util.parseAc3SyncframeInfo(header)
                AudioSpecification(info.mimeType ?: return null, info.sampleRate, channels = info.channelCount,
                    bitrate = info.bitrate.takeIf { it > 0 })
            }.getOrNull()
        }
        val header = (offset until offset + 4).fold(0) { value, index -> (value shl 8) or bits(data[index]) }
        return MpegAudioUtil.Header().takeIf { it.setForHeaderData(header) }?.let {
            val first = mp3Frame(data, offset)
            val averageBitrate = first?.let { frame -> mp3VbrInfo(data, frame)?.averageBitrate(frame) }
            AudioSpecification(it.mimeType ?: "audio/mpeg", it.sampleRate, channels = it.channels,
                bitrate = averageBitrate ?: it.bitrate)
        }
    }

    fun isLossy(data: ByteArray, mime: String?): Boolean =
        data.size >= 4 && (data.copyOfRange(0, 3).contentEquals("ID3".toByteArray()) ||
            bits(data[0]) == 255 && (bits(data[1]) and 224) == 224 ||
            data.copyOfRange(0, 4).contentEquals("OggS".toByteArray())) ||
            mime?.substringBefore(';') in setOf("audio/mpeg", "audio/mp4", "audio/aac", "audio/ogg")

    fun duration(data: ByteArray, length: Long?): DurationReading {
        flacDurationMs(data)?.let { return DurationReading(it, DurationEvidence.Actual) }
        mp3DurationMs(data, length)?.let { return it }
        adtsDurationEstimate(data, length)?.let { return DurationReading(it, DurationEvidence.Estimated) }
        return DurationReading(null, DurationEvidence.Unknown)
    }

    fun containerDurationMs(data: ByteArray, length: Long?): Long? = duration(data, length).milliseconds

    fun flacDurationMs(data: ByteArray): Long? {
        return flacStreamInfo(data)?.durationMs
    }

    private fun flacStreamInfo(data: ByteArray): FlacStreamInfo? {
        var signature = 0
        if (data.startsWithAscii("ID3")) {
            if (data.size < 10 || (6..9).any { bits(data[it]) and 0x80 != 0 }) return null
            val tagSize = (6..9).fold(0) { size, index -> (size shl 7) or bits(data[index]) }
            signature = 10 + tagSize + if (bits(data[5]) and 0x10 != 0) 10 else 0
        }
        if (signature > data.size - 8 || !data.startsWithAscii("fLaC", signature)) return null
        var offset = signature + 4
        var blocks = 0
        while (offset <= data.size - 4 && blocks++ < 128) {
            val header = bits(data[offset])
            val blockType = header and 0x7f
            val size = (bits(data[offset + 1]) shl 16) or (bits(data[offset + 2]) shl 8) or bits(data[offset + 3])
            val start = offset + 4
            if (size > data.size - start) return null
            if (blockType == 0) {
                if (size != 34) return null
                var packed = 0L
                for (index in 0 until 8) packed = (packed shl 8) or bits(data[start + 10 + index]).toLong()
                val sampleRate = (packed ushr 44).toInt()
                val channels = ((packed ushr 41) and 0x7).toInt() + 1
                val depth = ((packed ushr 36) and 0x1f).toInt() + 1
                val samples = packed and 0xFFFFFFFFFL
                if (sampleRate !in 1..655_350 || channels !in 1..8 || depth !in 4..32) return null
                return FlacStreamInfo(sampleRate, depth, channels, samples)
            }
            offset = start + size
            if (header and 0x80 != 0) return null
        }
        return null
    }

    private data class Mp3Frame(val offset: Int, val length: Int, val sampleRate: Int, val bitrate: Int,
        val samples: Int, val version: Int, val channelMode: Int)

    private data class Mp3VbrInfo(val frames: Long?, val bytes: Long?) {
        fun averageBitrate(frame: Mp3Frame): Int? {
            val frameCount = frames?.takeIf { it > 0 } ?: return null
            val byteCount = bytes?.takeIf { it > 0 } ?: return null
            val value = byteCount * 8L * frame.sampleRate / (frameCount * frame.samples)
            return value.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
        }
    }

    private data class AdtsFrame(val frameLength: Int, val sampleRate: Int, val channels: Int,
        val samples: Int, val profile: Int)

    private fun adtsFrame(data: ByteArray, offset: Int): AdtsFrame? {
        if (offset < 0 || offset > data.size - 7 || bits(data[offset]) != 0xff || bits(data[offset + 1]) and 0xf6 != 0xf0) return null
        val rates = intArrayOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350)
        val sampleRate = rates.getOrNull((bits(data[offset + 2]) shr 2) and 15) ?: return null
        val channels = ((bits(data[offset + 2]) and 1) shl 2) or (bits(data[offset + 3]) shr 6)
        val channelCount = if (channels == 7) 8 else channels
        if (channelCount !in 1..8) return null
        val frameLength = ((bits(data[offset + 3]) and 3) shl 11) or (bits(data[offset + 4]) shl 3) or
            (bits(data[offset + 5]) shr 5)
        val headerLength = if (bits(data[offset + 1]) and 1 == 0) 9 else 7
        if (frameLength < headerLength || frameLength > data.size - offset) return null
        val samples = 1024 * ((bits(data[offset + 6]) and 3) + 1)
        return AdtsFrame(frameLength, sampleRate, channelCount, samples, bits(data[offset + 2]) shr 6 and 3)
    }

    private fun adtsDurationEstimate(data: ByteArray, length: Long?): Long? {
        if (length == null || length <= 0) return null
        var offset = 0
        if (data.size >= 10 && data.startsWithAscii("ID3")) {
            if ((6..9).any { bits(data[it]) and 0x80 != 0 }) return null
            offset = 10 + (6..9).fold(0) { size, index -> (size shl 7) or bits(data[index]) }
            if (bits(data[5]) and 0x10 != 0) offset += 10
        }
        var cursor = offset
        var frameBytes = 0L
        var samples = 0L
        var count = 0
        var sampleRate = 0
        while (cursor <= data.size - 7 && count < 64) {
            val frame = adtsFrame(data, cursor) ?: break
            if (sampleRate != 0 && frame.sampleRate != sampleRate) break
            sampleRate = frame.sampleRate
            frameBytes += frame.frameLength
            samples += frame.samples
            count++
            cursor += frame.frameLength
        }
        if (count < 2 || frameBytes <= 0 || sampleRate <= 0 || length <= offset) return null
        val audioBytes = length - offset
        val scale = samples * 1_000L
        if (audioBytes > Long.MAX_VALUE / scale) return null
        return (audioBytes * scale / (frameBytes * sampleRate)).takeIf { it > 0 }
    }

    private fun mp3VbrInfo(data: ByteArray, first: Mp3Frame): Mp3VbrInfo? {
        fun marker(at: Int, text: String) = at >= 0 && at + text.length <= data.size &&
            data.copyOfRange(at, at + text.length).contentEquals(text.toByteArray())
        fun uint32(at: Int): Long? = if (at < 0 || at > data.size - 4) null else
            (bits(data[at]).toLong() shl 24) or (bits(data[at + 1]).toLong() shl 16) or
                (bits(data[at + 2]).toLong() shl 8) or bits(data[at + 3]).toLong()
        val xing = first.offset + 4 + if (first.version == 1) if (first.channelMode == 3) 17 else 32
            else if (first.channelMode == 3) 9 else 17
        if (marker(xing, "Xing") || marker(xing, "Info")) {
            val flags = uint32(xing + 4) ?: return null
            var cursor = xing + 8
            val frames = if (flags and 1L != 0L) uint32(cursor).also { cursor += 4 } else null
            val bytes = if (flags and 2L != 0L) uint32(cursor) else null
            return Mp3VbrInfo(frames, bytes)
        }
        val vbri = first.offset + 36
        if (marker(vbri, "VBRI")) {
            val bytes = uint32(vbri + 10)
            val frames = uint32(vbri + 14)
            if (bytes != null && frames != null) return Mp3VbrInfo(frames, bytes)
        }
        return null
    }

    private fun mp3Frame(data: ByteArray, offset: Int): Mp3Frame? {
        if (offset < 0 || offset + 4 > data.size) return null
        val b0 = bits(data[offset]); val b1 = bits(data[offset + 1]); val b2 = bits(data[offset + 2]); val b3 = bits(data[offset + 3])
        if (b0 != 0xff || b1 and 0xe0 != 0xe0 || b1 ushr 1 and 3 != 1) return null
        val version = when (b1 ushr 3 and 3) { 3 -> 1; 2 -> 2; 0 -> 25; else -> return null }
        val rates = when (version) {
            1 -> intArrayOf(44_100, 48_000, 32_000)
            2 -> intArrayOf(22_050, 24_000, 16_000)
            else -> intArrayOf(11_025, 12_000, 8_000)
        }
        val rate = rates.getOrNull(b2 ushr 2 and 3) ?: return null
        val table = if (version == 1) intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
        else intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
        val kbps = table.getOrNull(b2 ushr 4 and 15) ?: 0
        if (kbps <= 0) return null
        val samples = if (version == 1) 1152 else 576
        val length = if (version == 1) 144 * kbps * 1000 / rate else 72 * kbps * 1000 / rate
        return Mp3Frame(offset, length + (b2 ushr 1 and 1), rate, kbps * 1000, samples, version, b3 ushr 6 and 3)
    }

    private fun mp3DurationMs(data: ByteArray, length: Long?): DurationReading? {
        var offset = 0
        if (data.size >= 10 && data.startsWithAscii("ID3")) {
            if ((6..9).any { bits(data[it]) and 0x80 != 0 }) return null
            offset = 10 + (6..9).fold(0) { size, index -> (size shl 7) or (bits(data[index]) and 127) }
            if (bits(data[5]) and 0x10 != 0) offset += 10
        }
        val first = mp3Frame(data, offset) ?: return null
        val frameCount = mp3VbrInfo(data, first)?.frames?.takeIf { it > 0 }
        if (frameCount != null) return DurationReading(frameCount * first.samples * 1000 / first.sampleRate, DurationEvidence.Actual)
        val second = mp3Frame(data, first.offset + first.length)
        if (length != null && length > 0 && second != null && second.sampleRate == first.sampleRate && second.bitrate == first.bitrate) {
            if (length > Long.MAX_VALUE / 8_000L) return DurationReading(null, DurationEvidence.Unknown)
            return DurationReading(length * 8_000 / first.bitrate, DurationEvidence.Estimated)
        }
        return DurationReading(null, DurationEvidence.Unknown)
    }

    fun lossyTier(bitrate: Int?): AudioQuality = when {
        bitrate != null && bitrate >= 256_000 -> AudioQuality.Extra
        bitrate != null && bitrate >= 160_000 -> AudioQuality.Higher
        else -> AudioQuality.Standard
    }
}

private fun ByteArray.startsWithAscii(text: String, offset: Int = 0): Boolean =
    offset >= 0 && size - offset >= text.length && text.indices.all { this[offset + it].toInt() == text[it].code }

internal object OfficialAudioProbe {
    internal enum class Result { Playable, Forbidden, Unknown }
    internal data class Response(
        val result: Result, val tier: AudioQuality? = null, val length: Long? = null,
        val specification: AudioSpecification? = null, val bitrate: Int? = null, val estimated: Boolean = false,
        val duration: Long? = null,
        val durationEvidence: AudioHeader.DurationEvidence = AudioHeader.DurationEvidence.Unknown,
        val bitrateSource: AudioBitrateSource = AudioBitrateSource.Unknown,
        val responseMs: Long? = null,
        val failure: String? = null,
        val detail: String = "",
        /** Strong entity tag the server attached to the bytes it just served, if any. */
        val etag: String? = null,
    )
    private val client = SharedHttp.base.newBuilder().callTimeout(6, TimeUnit.SECONDS).followRedirects(false)
        .followSslRedirects(false).build()
    private val pool = Executors.newFixedThreadPool(12) { task -> Thread(task, "Coda audio probe").apply { isDaemon = true } }

    private fun call(uri: URI, referer: String): Call = client.newCall(Request.Builder().url(uri.toASCIIString())
        .header("Range", "bytes=0-4095").header("Referer", referer).build())

    private fun probe(call: Call, bitrate: Int? = null, duration: Long = 0, requireDuration: Boolean = false,
        followUpClient: OkHttpClient = client, ranges: PluginByteRanges? = null): Response {
        val start = System.nanoTime()
        val parsed = try {
            call.execute().use { answer ->
                val type = answer.header("Content-Type")
                val etag = strongEtag(answer.header("ETag"))
                val rangeHeader = answer.header("Content-Range")
                val length = rangeHeader?.substringAfterLast('/')?.toLongOrNull()
                    ?: answer.header("Content-Length")?.toLongOrNull()?.takeIf { answer.code == 200 }
                val detail = "status=${answer.code} type=${type ?: "-"} length=${length ?: 0} range=${rangeHeader ?: "-"}"
                if (answer.code == 429) {
                    val address = runCatching { URI(call.request().url.toString()) }.getOrNull()
                    if (address != null) LxServiceCooldown.note(address, 429, answer.header("Retry-After"))
                    throw LxServiceLimit(address?.host ?: "", 429, "CDN 限流 HTTP 429")
                }
                if (answer.code in listOf(401, 403, 404, 410)) return@use Response(Result.Forbidden, failure = "CDN 拒绝访问 HTTP ${answer.code}", detail = detail)
                if (answer.code in 502..504) {
                    val address = runCatching { URI(call.request().url.toString()) }.getOrNull()
                    if (address != null) LxServiceCooldown.note(address, answer.code, answer.header("Retry-After"))
                    return@use Response(Result.Unknown, failure = "服务暂时不可用 HTTP ${answer.code}", detail = detail)
                }
                if (!answer.isSuccessful) return@use Response(Result.Unknown, failure = "音频请求失败 HTTP ${answer.code}", detail = detail)
                val header = answer.body?.byteStream()?.let { stream ->
                    val buffer = ByteArray(ranges?.initialBytes ?: 4096)
                    var read = 0
                    while (read < buffer.size) {
                        val count = stream.read(buffer, read, buffer.size - read)
                        if (count < 0) break
                        read += count
                    }
                    if (read == buffer.size) buffer else buffer.copyOf(read)
                } ?: return@use Response(Result.Unknown, failure = "音频服务器没有返回数据", detail = detail)
                ranges?.seed(header)
                val headerReading = AudioHeader.duration(header, length)
                val needsContainer = requireDuration && headerReading.evidence != AudioHeader.DurationEvidence.Actual ||
                    headerReading.milliseconds == null && (header.startsWithAscii("ftyp", 4) ||
                        header.startsWithAscii("OggS") || header.startsWithAscii("ID3") && AudioHeader.specification(header) == null)
                val notes = ProbeNotes()
                val extracted = if (needsContainer) {
                    extractRemote(call.request(), header, length, followUpClient, start + TimeUnit.SECONDS.toNanos(6), notes)
                        ?.takeIf { it.specification.mime.startsWith("audio/") }
                } else null
                val headerSpecification = AudioHeader.specification(header)
                val info = extracted?.specification ?: headerSpecification
                val mediaDuration = extracted?.duration ?: headerReading.milliseconds
                val durationEvidence = if (extracted?.duration != null) AudioHeader.DurationEvidence.Actual else headerReading.evidence
                val estimated = if (info?.bitrate == null) estimatedBitrate(length, mediaDuration ?: 0) else null
                val rate = info?.bitrate ?: estimated ?: bitrate
                val bitrateSource = when {
                    extracted?.specification?.bitrate != null -> AudioBitrateSource.MediaExtractor
                    headerSpecification?.bitrate != null -> AudioBitrateSource.MediaHeader
                    estimated != null -> AudioBitrateSource.FileEstimate
                    bitrate != null -> AudioBitrateSource.ProviderMetadata
                    else -> AudioBitrateSource.Unknown
                }
                val tier = info?.tier(rate)
                val described = "$detail codec=${info?.mime ?: "-"} sampleRate=${info?.sampleRate ?: 0} bitDepth=${info?.bitsPerSample ?: 0} channels=${info?.channels ?: 0} bitrate=${rate ?: 0} bitrateSource=${bitrateSource.wire} mediaMs=${mediaDuration ?: 0} durationEvidence=$durationEvidence expectedMs=$duration ranges=${notes.ranges} rangeBytes=${notes.rangeBytes} budgetExhausted=${notes.budgetExhausted}"
                val failure = when {
                    notes.rangeRejected && extracted == null -> "音频范围请求不被支持"
                    notes.budgetExhausted && extracted == null -> "音频容器探测超出时间/字节/请求预算"
                    info == null -> "无法解析音频"
                    requireDuration && (mediaDuration == null || durationEvidence != AudioHeader.DurationEvidence.Actual) -> "无法读取音频时长（媒体未提供可验证时长）"
                    duration > 0 && mediaDuration != null && !PlaybackDuration.matches(duration, mediaDuration) -> "音频时长与歌曲不符"
                    else -> null
                }
                if (info != null && failure == null) {
                    Response(Result.Playable, tier, length?.takeIf { it > 0 }, info, rate,
                        estimated = info.bitrate == null && estimated != null, duration = mediaDuration,
                        durationEvidence = durationEvidence, bitrateSource = bitrateSource, failure = null, detail = described,
                        etag = etag)
                } else Response(Result.Unknown, tier, length?.takeIf { it > 0 }, info, rate,
                    duration = mediaDuration, durationEvidence = durationEvidence, bitrateSource = bitrateSource,
                    failure = failure, detail = described, etag = etag)
            }
        } catch (error: CustomSourceApprovalRequired) {
            throw error
        } catch (error: CustomSourceAccessDenied) {
            throw error
        } catch (error: LxServiceLimit) {
            throw error
        } catch (error: SocketTimeoutException) {
            Response(Result.Unknown, failure = "连接超时", detail = error.javaClass.simpleName)
        } catch (_: IOException) { Response(Result.Unknown, failure = "网络故障") }
        return parsed.copy(responseMs = (System.nanoTime() - start) / 1_000_000)
    }

    fun remote(
        url: URI, referer: String?, duration: Long, bitrate: Int? = null,
        importedClient: OkHttpClient? = null, declared: AudioQuality? = null, ranges: PluginByteRanges? = null,
    ): OfficialAudio? {
        val end = (ranges?.initialBytes ?: 4096) - 1
        val request = Request.Builder().url(url.toASCIIString()).header("Range", "bytes=0-$end").apply {
            referer?.let { header("Referer", it) }
        }.build()
        val http = importedClient ?: client
        LxServiceCooldown.block(url)
        val call = http.newCall(request)
        val untrackCancellation = LxRequestCancellation.track { call.cancel() }
        val response = try {
            probe(call, bitrate, duration, requireDuration = importedClient != null, followUpClient = http, ranges = ranges)
        } finally {
            untrackCancellation()
        }
        if (importedClient != null && response.failure != null) {
            LxTrace.record("", "verify", "fail")
            throw AudioProbeFailure(response.failure)
        }
        if (response.result == Result.Forbidden) return null
        if (duration > 0 && response.duration?.let { !PlaybackDuration.matches(duration, it) } == true) return null
        if (importedClient != null && (response.result != Result.Playable || response.duration == null ||
                response.durationEvidence != AudioHeader.DurationEvidence.Actual || duration <= 0)) {
            throw AudioProbeFailure(response.failure ?: "无法读取音频时长")
        }
        return OfficialAudio(url, response.tier, response.length, response.bitrate,
            verification = audioVerification(response.result == Result.Playable, declared, response.tier),
            estimatedBitrate = response.estimated,
            specification = response.specification, durationMs = response.duration, responseMs = response.responseMs,
            bitrateSource = response.bitrateSource, durationEvidence = response.durationEvidence,
            declaredQuality = declared, contentIdentity = response.etag?.let { "etag:$it" })
    }

    fun local(url: URI, expectedDuration: Long): OfficialAudio? {
        val file = java.io.File(url)
        if (!file.isFile || file.length() <= 0) return null
        val info = extract { setDataSource(file.path) } ?: return null
        if (expectedDuration > 0 && info.duration?.let { !PlaybackDuration.matches(expectedDuration, it) } == true) return null
        val header = runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                var read = 0
                while (read < buffer.size) {
                    val count = input.read(buffer, read, buffer.size - read)
                    if (count < 0) break
                    read += count
                    if (read >= 4096 && !buffer.startsWithAscii("ftyp", 4)) break
                }
                val slice = buffer.copyOf(read)
                AudioHeader.specification(slice) ?: QishuiAudio.inspectHeader(slice, file.length())?.specification
            }
        }.getOrNull()
        val spec = if (header != null) {
            info.specification.copy(
                mime = if (header.lossless && !info.specification.lossless) header.mime else info.specification.mime,
                sampleRate = info.specification.sampleRate.takeIf { it > 0 } ?: header.sampleRate,
                bitsPerSample = info.specification.bitsPerSample.takeIf { it > 0 } ?: header.bitsPerSample,
                channels = info.specification.channels.takeIf { it > 0 } ?: header.channels,
                bitrate = info.specification.bitrate ?: header.bitrate,
            )
        } else info.specification
        val knownRate = spec.bitrate
        val bitrate = knownRate ?: estimatedBitrate(file.length(), info.duration ?: 0L)
        val bitrateSource = when {
            info.specification.bitrate != null -> AudioBitrateSource.MediaExtractor
            header?.bitrate != null -> AudioBitrateSource.MediaHeader
            bitrate != null -> AudioBitrateSource.FileEstimate
            else -> AudioBitrateSource.Unknown
        }
        return OfficialAudio(url, spec.tier(bitrate), file.length(), bitrate,
            verification = AudioVerification.Verified,
            estimatedBitrate = knownRate == null && bitrate != null, specification = spec, durationMs = info.duration,
            bitrateSource = bitrateSource)
    }

    internal data class Extracted(val specification: AudioSpecification, val duration: Long?)

    internal fun document(context: android.content.Context, uri: android.net.Uri): Extracted? =
        extract { setDataSource(context, uri, null) }

    private fun extract(open: MediaExtractor.() -> Unit): Extracted? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.open()
            val format = (0 until extractor.trackCount).asSequence().map(extractor::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            fun integer(key: String) = if (format.containsKey(key)) format.getInteger(key) else 0
            val pcmEncoding = if (android.os.Build.VERSION.SDK_INT >= 24) integer(MediaFormat.KEY_PCM_ENCODING) else 0
            val bitDepth = integer("bits-per-sample").takeIf { it > 0 } ?: when (pcmEncoding) {
                android.media.AudioFormat.ENCODING_PCM_8BIT -> 8
                android.media.AudioFormat.ENCODING_PCM_16BIT -> 16
                android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
                android.media.AudioFormat.ENCODING_PCM_32BIT, android.media.AudioFormat.ENCODING_PCM_FLOAT -> 32
                else -> 0
            }
            val spec = AudioSpecification(requireNotNull(format.getString(MediaFormat.KEY_MIME)),
                integer(MediaFormat.KEY_SAMPLE_RATE), bitDepth, integer(MediaFormat.KEY_CHANNEL_COUNT),
                integer(MediaFormat.KEY_BIT_RATE).takeIf { it > 0 })
            Extracted(spec, if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else null)
        } finally {
            extractor.release()
        }
    }.getOrNull()

    private class ProbeNotes {
        var ranges = 0
        var rangeBytes = 0L
        var rangeRejected = false
        var budgetExhausted = false
    }

    private fun extractRemote(request: Request, prefix: ByteArray, length: Long?, http: OkHttpClient, deadlineNs: Long, notes: ProbeNotes): Extracted? {
        if (length == null || length <= 0) return null
        // Inspect container headers without fetching the whole song. The
        // extractor may seek to the end of an MP4 to locate its sample table.
        val blocked = java.util.concurrent.atomic.AtomicReference<SourceHttpBlocked?>()
        fun fetchRange(position: Long, end: Long): ByteArray? {
            val next = request.newBuilder().header("Range", "bytes=$position-$end").build()
            val rangeCall = http.newCall(next)
            val untrackCancellation = LxRequestCancellation.track { rangeCall.cancel() }
            return try {
                val remaining = deadlineNs - System.nanoTime()
                if (remaining < 50_000_000) return null
                rangeCall.timeout().timeout(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtMost(2_000), TimeUnit.MILLISECONDS)
                rangeCall.execute().use { answer ->
                    if (answer.code != 206 || !answer.header("Content-Range").orEmpty().startsWith("bytes $position-")) {
                        notes.rangeRejected = true
                        return null
                    }
                    val input = answer.body?.byteStream() ?: return null
                    val chunk = ByteArray((end - position + 1).toInt())
                    var count = 0
                    while (count < chunk.size) {
                        val read = input.read(chunk, count, chunk.size - count)
                        if (read <= 0) break
                        count += read
                    }
                    notes.rangeBytes += count
                    chunk.copyOf(count)
                }
            } catch (error: SourceHttpBlocked) {
                // MediaExtractor translates read failures into a generic format error.
                blocked.set(error)
                null
            } catch (_: IOException) { null } finally { untrackCancellation() }
        }
        val reader = BoundedAudioRangeReader(prefix, length, deadlineNs, ::fetchRange)
        val data = object : MediaDataSource() {
            override fun getSize() = length
            override fun close() = Unit
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                reader.readAt(position, buffer, offset, size)
        }
        val extracted = data.use { extract { setDataSource(it) } }
        blocked.get()?.let { throw it }
        notes.ranges = reader.rangeRequests
        notes.budgetExhausted = reader.budgetExhausted
        return extracted
    }

}
