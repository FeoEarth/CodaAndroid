// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda 1e8deb62 AppleMusicWebCatalog.swift and MotionCoverTests.swift.
package org.feoearth.coda

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import okhttp3.HttpUrl
import java.io.DataInputStream
import java.io.File

/** Apple editorial video is a VOD playlist over a single fragmented MP4. */
internal object MotionCoverPlaylist {
    const val MAX_FILE_BYTES = 30L * 1024 * 1024
    private const val MAX_WIDTH = 1100
    private const val MAX_HEIGHT = 2048
    private const val STREAM = "#EXT-X-STREAM-INF:"
    private const val MAP = "#EXT-X-MAP:"
    private const val RANGE = "#EXT-X-BYTERANGE:"

    data class MediaFile(val url: HttpUrl, val length: Long)
    data class Rendition(
        val url: HttpUrl,
        val width: Int,
        val height: Int,
        val bandwidth: Int,
        val codec: String,
        val frameRate: Double?,
    ) {
        val hevc get() = codec.substringBefore('.') == "hvc1"
    }

    enum class Decoder { HARDWARE, SOFTWARE, NONE }

    private val codecs by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

    private val decoders by lazy { codecs.codecInfos.filterNot { it.isEncoder }.associateBy { it.name } }

    fun variant(master: String, base: HttpUrl, context: Context): HttpUrl? {
        val lowRam = context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == true
        return select(master, base, lowRam) { video ->
            val mime = if (video.hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val format = MediaFormat.createVideoFormat(mime, video.width, video.height)
            video.frameRate?.let { format.setFloat(MediaFormat.KEY_FRAME_RATE, it.toFloat()) }
            if (video.hevc && video.codec.substringAfter('.').substringBefore('.') == "2") {
                format.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
            }
            if (!video.hevc && video.codec.startsWith("avc1.64")) {
                format.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
            }
            decoder(format)
        }
    }

    internal fun select(
        master: String,
        base: HttpUrl,
        lowRam: Boolean,
        decoderFor: (Rendition) -> Decoder,
    ): HttpUrl? {
        val lines = lines(master) ?: return null
        val choices = mutableListOf<Rendition>()
        for (line in lines) {
            if (!line.startsWith(STREAM) || !lines.hasNext()) continue
            val address = lines.next()
            val attributes = attributes(line) ?: continue
            if ((attributes["VIDEO-RANGE"] ?: "SDR") != "SDR") continue
            val codec = attributes["CODECS"]?.substringBefore(',') ?: continue
            if (codec.substringBefore('.') !in listOf("hvc1", "avc1")) continue
            val size = attributes["RESOLUTION"] ?: continue
            val width = size.substringBefore('x').toIntOrNull() ?: continue
            val height = size.substringAfter('x', "").toIntOrNull() ?: continue
            // Upstream caps the average when available. Apple's 4.75 Mbps AVC peaks at 5.11 Mbps.
            val bandwidth = (attributes["AVERAGE-BANDWIDTH"] ?: attributes["BANDWIDTH"])?.toIntOrNull() ?: continue
            if (width !in 1..MAX_WIDTH || height !in 1..MAX_HEIGHT || bandwidth !in 1..5_000_000) continue
            if (lowRam && (width > 840 || height > 1280 || bandwidth > 3_000_000)) continue
            val rate = attributes["FRAME-RATE"]?.toDoubleOrNull()
            if ("FRAME-RATE" in attributes && (rate == null || rate !in 1.0..60.0)) continue
            val url = resolve(base, address) ?: continue
            choices += Rendition(url, width, height, bandwidth, codec, rate)
            if (choices.size > 256) return null
        }
        // 1078 and 1080 carry effectively the same picture. Probe in preference order.
        choices.sortWith(compareByDescending<Rendition> { it.width / 50 }
            .thenByDescending { it.hevc }.thenByDescending { it.bandwidth })
        var fallback: HttpUrl? = null
        for (video in choices) {
            when (decoderFor(video)) {
                Decoder.HARDWARE -> return video.url
                Decoder.SOFTWARE -> if (fallback == null && softwareSafe(video.hevc, video.width, video.height) &&
                    video.bandwidth <= 2_500_000 && (video.frameRate ?: 30.0) <= 30.0) {
                    fallback = video.url
                }
                Decoder.NONE -> Unit
            }
        }
        return fallback
    }

    fun mediaFile(playlist: String, base: HttpUrl): MediaFile? {
        val lines = lines(playlist) ?: return null
        var name: String? = null
        var end = 0L
        var pending: String? = null
        var hasMedia = false
        for (line in lines) {
            when {
                line.startsWith(MAP) -> {
                    if (name != null) return null
                    val map = attributes(line) ?: return null
                    name = map["URI"] ?: return null
                    end = rangeEnd(map["BYTERANGE"] ?: return null, 0) ?: return null
                }
                line.startsWith(RANGE) -> {
                    if (name == null || pending != null) return null
                    pending = line.removePrefix(RANGE)
                }
                line == "#EXT-X-ENDLIST" -> {
                    if (lines.hasNext() || !hasMedia || pending != null) return null
                    return MediaFile(resolve(base, name ?: return null) ?: return null, end)
                }
                line.startsWith("#EXT-X-KEY:") || line.startsWith(STREAM) ||
                    line == "#EXT-X-GAP" || line == "#EXT-X-DISCONTINUITY" -> return null
                !line.startsWith('#') -> {
                    if (line != name) return null
                    end = rangeEnd(pending ?: return null, end) ?: return null
                    pending = null
                    hasMedia = true
                }
            }
        }
        return null
    }

    private fun rangeEnd(range: String, start: Long): Long? {
        if (range.any { it !in '0'..'9' && it != '@' }) return null
        val length = range.substringBefore('@').toLongOrNull() ?: return null
        if (length !in 1..(MAX_FILE_BYTES - start)) return null
        if ('@' in range && range.substringAfter('@').toLongOrNull() != start) return null
        return start + length
    }

    private fun resolve(base: HttpUrl, address: String): HttpUrl? {
        if (address.isBlank() || address.startsWith('#')) return null
        return base.resolve(address)?.takeIf {
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty()
        }
    }

    private fun lines(text: String): Iterator<String>? {
        if (text.length > 1024 * 1024) return null
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.iterator()
        return lines.takeIf { it.hasNext() && it.next() == "#EXTM3U" }
    }

    // Quoted CODECS and signed URIs can themselves contain commas.
    private val attribute = Regex("""([A-Z0-9_-]+)=("[^"]*"|[^",]+)(,|$)""")

    private fun attributes(line: String): Map<String, String>? {
        val result = mutableMapOf<String, String>()
        var offset = line.indexOf(':') + 1
        while (offset < line.length) {
            val match = attribute.matchAt(line, offset) ?: return null
            val key = match.groupValues[1]
            if (result.put(key, match.groupValues[2].removeSurrounding("\"")) != null) return null
            offset = match.range.last + 1
        }
        return result
    }

    // Playback uses the system default decoder. A later hardware entry may never be selected.
    private fun decoder(format: MediaFormat): Decoder {
        return try {
            val name = codecs.findDecoderForFormat(format) ?: return Decoder.NONE
            val info = decoders[name] ?: return Decoder.NONE
            val hardware = if (Build.VERSION.SDK_INT >= 29) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                legacyHardware(name)
            }
            if (hardware) Decoder.HARDWARE else Decoder.SOFTWARE
        } catch (_: RuntimeException) {
            Decoder.NONE
        }
    }

    // Android 8–9 has no acceleration flag. Treat unknown or software components conservatively.
    internal fun legacyHardware(name: String): Boolean {
        val id = name.lowercase()
        return (id.startsWith("omx.") || id.startsWith("c2.")) &&
            !id.startsWith("omx.google.") && !id.startsWith("omx.ffmpeg.") &&
            !id.startsWith("c2.android.") && !id.startsWith("c2.google.") &&
            !id.contains(".sw.") && !id.contains(".sw_") && !id.contains(".software.") &&
            id != "omx.qcom.video.decoder.hevcswvdec"
    }

    private fun softwareSafe(hevc: Boolean, width: Int, height: Int) =
        !hevc && width <= 720 && height <= 960

    fun validate(file: File): Boolean {
        if (!file.isFile || file.length() !in 1..MAX_FILE_BYTES) return false
        return try {
            val extractor = MediaExtractor()
            try {
                file.inputStream().use { input ->
                    val header = DataInputStream(input)
                    if (header.readInt() !in 16L..file.length() || header.readInt() != 0x66747970) return false // ftyp
                    extractor.setDataSource(input.fd, 0, file.length())
                }
                if (extractor.trackCount != 1) return false
                val format = extractor.getTrackFormat(0)
                val hevc = when (format.getString(MediaFormat.KEY_MIME)) {
                    MediaFormat.MIMETYPE_VIDEO_AVC -> false
                    MediaFormat.MIMETYPE_VIDEO_HEVC -> true
                    else -> return false
                }
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                if (width !in 1..MAX_WIDTH || height !in 1..MAX_HEIGHT) return false
                when (decoder(format)) {
                    Decoder.NONE -> return false
                    Decoder.SOFTWARE -> if (!softwareSafe(hevc, width, height)) return false
                    Decoder.HARDWARE -> Unit
                }
                if (Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    when (format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                        MediaFormat.COLOR_TRANSFER_ST2084, MediaFormat.COLOR_TRANSFER_HLG -> return false
                    }
                }
                // fMP4 may declare zero duration. Verify a real, clear sync sample instead.
                extractor.selectTrack(0)
                extractor.sampleTrackIndex == 0 &&
                    extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0 &&
                    extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0
            } finally {
                extractor.release()
            }
        } catch (_: Exception) {
            false
        }
    }
}
