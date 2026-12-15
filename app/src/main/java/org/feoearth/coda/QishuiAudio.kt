// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from Coda's QishuiAudio.swift and libresoda, with attribution in ThirdPartyNotices.
package org.feoearth.coda

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.URI
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal data class QishuiStream(
    val url: URI,
    val bitrate: Long,
    val playAuth: String?,
    val quality: AudioQuality? = null,
    val bytes: Long? = null,
    val durationMs: Long = 0,
    val backupUrls: List<URI> = emptyList(),
    val format: String? = null,
    val qualityName: String? = null,
    val sampleRate: Int = 0,
    val bitDepth: Int = 0,
    val expiresAtMs: Long? = null,
    val pluginMedia: PluginMedia? = null,
) {
    val allUrls: List<URI> get() = (listOf(url) + backupUrls).distinct()
}

internal data class QishuiHeaderInfo(
    val specification: AudioSpecification,
    val durationMs: Long? = null,
    val totalBytes: Long? = null,
)

internal object QishuiAudio {

    fun key(playAuth: String): ByteArray {
        val input = runCatching { Base64.getDecoder().decode(playAuth.trim()) }.getOrNull() ?: throw InvalidAudio()
        if (input.size < 3 || input.size > 4096) throw InvalidAudio()
        val padding = (input[0].unsigned() xor input[1].unsigned() xor input[2].unsigned()) - 48
        if (padding !in 0..input.size - 2) throw InvalidAudio()
        val encoded = input.copyOfRange(1, input.size - padding)
        val bytes = encoded.mapIndexed { index, value ->
            val previous = when (index) { 0 -> 0xfa; 1 -> 0x55; else -> encoded[index - 2].unsigned() }
            val decoded = (value.unsigned() xor previous) - Integer.bitCount(index) - 21
            val normalized = if (decoded < 0) decoded + 255 else decoded
            if (normalized !in 0..255) throw InvalidAudio()
            normalized.toChar()
        }
        val skip = bytes.firstOrNull()?.digitToIntOrNull(36) ?: throw InvalidAudio()
        if (bytes.size - skip != 33) throw InvalidAudio()
        return ByteArray(16) { index ->
            val high = bytes[1 + index * 2].digitToIntOrNull(16) ?: throw InvalidAudio()
            val low = bytes[2 + index * 2].digitToIntOrNull(16) ?: throw InvalidAudio()
            ((high shl 4) or low).toByte()
        }
    }

    /**
     * Returns byte length from file start through the end of `moov` when `moov`
     * precedes `mdat` (fast-start MP4/M4A), or null if more bytes are needed.
     */
    fun headerLength(bytes: ByteArray): Int? {
        var cursor = 0
        while (cursor + 8 <= bytes.size) {
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (size == 1L) {
                if (cursor + 16 > bytes.size) return null
                size = read(bytes, cursor + 8, 8)
            }
            if (size < header || size > Int.MAX_VALUE) return null
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val end = cursor + size.toInt()
            if (type == "moov") return if (end <= bytes.size) end else null
            if (type == "mdat") return null
            cursor = end
        }
        return null
    }

    /**
     * Returns the byte offset where `moov` ends based on box headers at the
     * start of `bytes`, even if the full `moov` has not been fetched yet.
     */
    fun moovEnd(bytes: ByteArray): Int? {
        var cursor = 0
        while (cursor + 8 <= bytes.size) {
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (size == 1L) {
                if (cursor + 16 > bytes.size) return null
                size = read(bytes, cursor + 8, 8)
            }
            if (size < header || size > Int.MAX_VALUE) return null
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val end = cursor + size.toInt()
            if (type == "moov") return end
            if (type == "mdat") return null
            if (end > bytes.size) return null
            cursor = end
        }
        return null
    }

    /**
     * Inspects an unencrypted MP4/M4A header (`ftyp` + `moov`)—works on both
     * encrypted (`enca` + `sinf/frma`) and decrypted Qishui streams without
     * downloading or decrypting the `mdat` payload.
     */
    fun inspectHeader(bytes: ByteArray, totalBytes: Long? = null): QishuiHeaderInfo? = runCatching {
        val length = headerLength(bytes) ?: return null
        val top = boxes(bytes, 0, length)
        val movie = top.findType("moov") ?: return null
        val movieChildren = boxes(bytes, movie.payload, movie.end)
        val durationMs = parseMovieDurationMs(bytes, movieChildren)
        val track = movieChildren.findType("trak") ?: return null
        val media = boxes(bytes, track.payload, track.end).findType("mdia") ?: return null
        val mediaChildren = boxes(bytes, media.payload, media.end)
        val resolvedDuration = durationMs ?: parseMediaDurationMs(bytes, mediaChildren)
        val minf = mediaChildren.findType("minf") ?: return null
        val stbl = boxes(bytes, minf.payload, minf.end).findType("stbl") ?: return null
        val stsd = boxes(bytes, stbl.payload, stbl.end).findType("stsd") ?: return null
        if (stsd.payloadLength < 8) return null
        val entry = boxes(bytes, stsd.payload + 8, stsd.end).firstOrNull() ?: return null
        if (entry.payloadLength < 28) return null
        val entryChannels = read(bytes, entry.payload + 16, 2).toInt().takeIf { it in 1..32 } ?: 0
        val entrySampleSize = read(bytes, entry.payload + 18, 2).toInt().takeIf { it in 8..32 } ?: 0
        val entrySampleRate = read(bytes, entry.payload + 24, 2).toInt().takeIf { it > 0 } ?: 0
        val children = boxes(bytes, entry.payload + 28, entry.end)
        val protection = children.findType("sinf")
        val protectionChildren = protection?.let { boxes(bytes, it.payload, it.end) }.orEmpty()
        val original = protectionChildren.firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
            ?.let { String(bytes, it.payload, 4, Charsets.US_ASCII) }
            ?: entry.type

        val spec = when (original) {
            "fLaC" -> {
                val config = children.findType("dfLa") ?: return null
                // dfLa: 4-byte fullbox header + 4-byte metadata block header + 34-byte STREAMINFO
                if (config.payloadLength < 42) return null
                val info = config.payload + 8
                val packed = read(bytes, info + 10, 8)
                val sampleRate = (packed ushr 44).toInt()
                val channels = (((packed ushr 41) and 0x7L).toInt() + 1)
                val depth = (((packed ushr 36) and 0x1fL).toInt() + 1)
                AudioSpecification("audio/flac", sampleRate, depth, channels).takeIf { sampleRate > 0 }
            }
            "alac" -> {
                val config = children.findType("alac") ?: return null
                // alac: 4-byte fullbox header + 24-byte ALACSpecificConfig
                if (config.payloadLength < 28) return null
                val base = config.payload + 4
                val depth = bytes[base + 5].unsigned()
                val channels = bytes[base + 9].unsigned().takeIf { it in 1..32 } ?: entryChannels
                val sampleRate = read(bytes, base + 20, 4).toInt()
                AudioSpecification("audio/alac", sampleRate, depth, channels).takeIf { sampleRate > 0 && depth > 0 }
            }
            "mp4a" -> {
                val esds = children.findType("esds")?.let { parseEsds(bytes, it.payload, it.end) }
                val sampleRate = esds?.sampleRate?.takeIf { it > 0 } ?: entrySampleRate
                val channels = esds?.channels?.takeIf { it in 1..32 } ?: entryChannels
                AudioSpecification("audio/mp4a-latm", sampleRate, 0, channels, esds?.avgBitrate)
                    .takeIf { sampleRate > 0 }
            }
            "ec-3" -> AudioSpecification("audio/eac3", entrySampleRate, 0, entryChannels).takeIf { entrySampleRate > 0 }
            "ac-3" -> AudioSpecification("audio/ac3", entrySampleRate, 0, entryChannels).takeIf { entrySampleRate > 0 }
            "Opus" -> AudioSpecification("audio/opus", 48_000, 0, entryChannels.takeIf { it > 0 } ?: 2)
            "lpcm", "sowt", "twos" -> AudioSpecification("audio/raw", entrySampleRate, entrySampleSize, entryChannels)
                .takeIf { entrySampleRate > 0 }
            else -> null
        } ?: return null

        QishuiHeaderInfo(spec, resolvedDuration, totalBytes)
    }.getOrNull()

    /**
     * Byte-exact map of one authorized Qishui MP4 whose `moov` precedes its `mdat`.
     *
     * Decryption rewrites nothing but the sample-entry type, so every offset of the decrypted file
     * is the same offset of the encrypted file: [mediaStart]..[mediaEnd] holds the samples and each
     * sample is decrypted on its own with the IV `senc` stores for it. Building the map proves the
     * declared sample table fills `mdat` exactly and that `senc` covers exactly those samples, so a
     * resource that maps here is as structurally complete as the whole-file decrypt would find it.
     */
    internal class QishuiLayout(
        private val header: ByteArray,
        val totalBytes: Long,
        val mediaStart: Long,
        val mediaEnd: Long,
        private val typePatchAt: Long,
        private val originalType: ByteArray,
        private val offsets: IntArray,
        private val sencStart: Int,
        private val sencEntries: IntArray,
        private val ivLength: Int,
        private val subsamples: Boolean,
    ) {
        val headerBytes: Int get() = header.size
        val sampleCount: Int get() = offsets.size - 1

        fun sampleSize(index: Int): Int = offsets[index + 1] - offsets[index]

        fun sampleStart(index: Int): Long = mediaStart + offsets[index]

        /** The sample that owns [position], which the caller has already placed inside the payload. */
        fun sampleIndexAt(position: Long): Int {
            val found = java.util.Arrays.binarySearch(offsets, (position - mediaStart).toInt())
            if (found >= 0) return found.coerceAtMost(sampleCount - 1)
            return (-found - 2).coerceIn(0, sampleCount - 1)
        }

        fun sampleIv(index: Int): ByteArray {
            val at = entryOffset(index)
            return ByteArray(16).also { header.copyInto(it, 0, at, at + ivLength) }
        }

        /** Clear/protected byte runs of one sample, or an empty array when it carries no subsamples. */
        fun sampleSubsamples(index: Int): IntArray {
            if (!subsamples) return IntArray(0)
            val at = entryOffset(index) + ivLength
            val parts = readU16(at)
            val entries = IntArray(parts * 2)
            var info = at + 2
            for (part in 0 until parts) {
                entries[part * 2] = readU16(info)
                entries[part * 2 + 1] = readU32(info + 2)
                info += 6
            }
            return entries
        }

        /** Rewrites the encrypted sample-entry type of a clear window that contains it. */
        fun applyTypePatch(window: ByteArray, windowStart: Long) {
            val at = typePatchAt - windowStart
            if (at < 0 || at + 4 > window.size) return
            originalType.copyInto(window, at.toInt())
        }

        /** Bytes of the header the probe already fetched, for a window that lies inside it. */
        fun headerWindow(from: Long, to: Long): ByteArray? {
            if (from < 0 || from >= to || to > header.size) return null
            return header.copyOfRange(from.toInt(), to.toInt())
        }

        private fun entryOffset(index: Int) = if (subsamples) sencEntries[index] else sencStart + index * ivLength

        private fun readU16(at: Int): Int = ((header[at].toInt() and 255) shl 8) or (header[at + 1].toInt() and 255)

        private fun readU32(at: Int): Int = ((header[at].toInt() and 255) shl 24) or
            ((header[at + 1].toInt() and 255) shl 16) or ((header[at + 2].toInt() and 255) shl 8) or
            (header[at + 3].toInt() and 255)
    }

    /**
     * Maps one authorized Qishui MP4 so its samples can be decrypted piecewise instead of only
     * after a whole-file download. Returns null whenever the header does not prove a complete,
     * fast-start layout, which keeps the whole-file download as the fallback.
     */
    fun layout(header: ByteArray, totalBytes: Long?): QishuiLayout? = runCatching {
        val total = totalBytes?.takeIf { it in 1..MAX_STREAM_BYTES } ?: return null
        val movieEnd = headerLength(header) ?: return null
        val movie = boxes(header, 0, movieEnd).findType("moov") ?: return null
        val media = mediaBoxAt(header, movieEnd, total) ?: return null
        val mediaStart = media.first
        val mediaLength = media.second - mediaStart
        if (mediaLength <= 0 || mediaLength > Int.MAX_VALUE) return null

        val movieChildren = boxes(header, movie.payload, movie.end)
        val table = listOf("trak", "mdia", "minf", "stbl").fold(movie) { box, type ->
            boxes(header, box.payload, box.end).require(type)
        }
        val children = boxes(header, table.payload, table.end)
        val sizes = children.require("stsz")
        val description = children.require("stsd")
        val encryption = (children + movieChildren).require("senc")
        if (sizes.payloadLength < 12 || description.payloadLength < 8 || encryption.payloadLength < 8) return null

        val fixedSize = read(header, sizes.payload + 4)
        val sampleCount = read(header, sizes.payload + 8)
        val flags = read(header, encryption.payload) and 0xff_ffff
        if (flags and 2L.inv() != 0L || sampleCount !in 1..MAX_STREAM_SAMPLES.toLong() ||
            sampleCount != read(header, encryption.payload + 4) ||
            fixedSize == 0L && sampleCount > (sizes.payloadLength - 12) / 4) return null
        val count = sampleCount.toInt()

        val entry = boxes(header, description.payload + 8, description.end).require("enca")
        if (entry.payloadLength < 28) return null
        val entryChildren = boxes(header, entry.payload + 28, entry.end)
        val protection = (entryChildren + children).findType("sinf")
        val protectionChildren = protection?.let { boxes(header, it.payload, it.end) }.orEmpty()
        val format = (protectionChildren + entryChildren).firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
        val original = format?.let { header.copyOfRange(it.payload, it.payload + 4) } ?: "mp4a".toByteArray()
        val scheme = protectionChildren.findType("schi")
        val encryptionBox = scheme?.let { boxes(header, it.payload, it.end).findType("tenc") }
        val ivLength = encryptionBox?.takeIf { it.payloadLength >= 8 }?.let { header[it.payload + 7].unsigned() } ?: 8
        if (ivLength !in listOf(8, 16) || count > (encryption.end - encryption.payload - 8) / ivLength) return null

        val offsets = IntArray(count + 1)
        var cursor = 0L
        for (sample in 0 until count) {
            val size = if (fixedSize > 0) fixedSize else read(header, sizes.payload + 12 + sample * 4)
            if (size !in 1..(mediaLength - cursor)) return null
            offsets[sample] = cursor.toInt()
            cursor += size
        }
        if (cursor != mediaLength) return null
        offsets[count] = cursor.toInt()

        val subsamples = flags and 2L != 0L
        val sencStart = encryption.payload + 8
        val sencEntries = if (subsamples) IntArray(count) else IntArray(0)
        var info = sencStart
        for (sample in 0 until count) {
            if (ivLength > encryption.end - info) return null
            if (subsamples) sencEntries[sample] = info
            info += ivLength
            if (!subsamples) continue
            if (encryption.end - info < 2) return null
            val parts = read(header, info, 2).toInt()
            info += 2
            if (parts > (encryption.end - info) / 6) return null
            var remaining = offsets[sample + 1] - offsets[sample]
            repeat(parts) {
                val clear = read(header, info, 2).toInt()
                val protectedLength = read(header, info + 2).toInt()
                info += 6
                if (clear > remaining || protectedLength > remaining - clear) return null
                remaining -= clear + protectedLength
            }
        }
        if (info != encryption.end) return null

        QishuiLayout(
            header = header, totalBytes = total, mediaStart = mediaStart, mediaEnd = media.second,
            typePatchAt = (entry.start + 4).toLong(), originalType = original, offsets = offsets,
            sencStart = sencStart, sencEntries = sencEntries, ivLength = ivLength, subsamples = subsamples,
        )
    }.getOrNull()

    /** Reads the `mdat` box header that follows `moov`; only an immediately adjacent `mdat` is mapped. */
    private fun mediaBoxAt(header: ByteArray, at: Int, total: Long): Pair<Long, Long>? {
        if (at < 0 || at + 8 > header.size) return null
        var size = read(header, at)
        val head = if (size == 1L) 16 else 8
        if (size == 1L) {
            if (at + 16 > header.size) return null
            size = read(header, at + 8, 8)
        } else if (size == 0L) {
            size = total - at
        }
        if (String(header, at + 4, 4, Charsets.US_ASCII) != "mdat") return null
        if (size < head || at + size > total) return null
        return (at + head).toLong() to (at + size)
    }

    /**
     * Probes an encrypted or unencrypted Qishui MP4/M4A stream by fetching only
     * its unencrypted `ftyp` + `moov` header via HTTP Range requests.
     */

    internal data class QishuiProbe(val audio: OfficialAudio, val header: ByteArray, val totalBytes: Long?)

    fun probe(
        stream: QishuiStream,
        http: OkHttpClient,
    ): QishuiProbe? {
        val started = System.nanoTime()
        for (candidateUrl in stream.allUrls) {
            checkAudioRequest()
            val fetched = fetchHeaderBytes(candidateUrl, http) ?: continue
            val (headerBytes, totalBytes) = fetched
            val info = inspectHeader(headerBytes, totalBytes) ?: continue
            if (stream.pluginMedia != null && info.durationMs == null) continue
            val duration = info.durationMs ?: stream.durationMs.takeIf { it > 0 }
            if (stream.durationMs > 0 && info.durationMs != null && !PlaybackDuration.matches(stream.durationMs, info.durationMs)) {
                continue
            }
            val size = totalBytes ?: stream.bytes
            val knownBitrate = info.specification.bitrate?.takeIf { it > 0 }
            val estimated = estimatedBitrate(size, duration ?: 0L)
            val fallbackBitrate = bitrateBps(stream.bitrate)
            val rate = knownBitrate ?: estimated ?: fallbackBitrate
            val tier = info.specification.tier(rate) ?: continue
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            return QishuiProbe(
                OfficialAudio(
                    url = candidateUrl,
                    quality = tier,
                    bytes = size,
                    bitrate = rate,
                    fileId = candidateUrl.rawPath,
                    verification = AudioVerification.Verified,
                    tierCode = "qishui/${candidateUrl.rawPath}",
                    estimatedBitrate = knownBitrate == null && estimated != null,
                    specification = info.specification,
                    durationMs = duration,
                    responseMs = elapsedMs,
                ),
                headerBytes,
                totalBytes,
            )
        }
        return null
    }

    private fun fetchHeaderBytes(url: URI, http: OkHttpClient): Pair<ByteArray, Long?>? {
        fun range(upperExclusive: Int): Pair<ByteArray, Long?>? {
            checkAudioRequest()
            val request = Request.Builder()
                .url(url.toASCIIString())
                .header("Range", "bytes=0-${upperExclusive - 1}")
                .build()
            return try {
                http.newCall(request).execute().use { response ->
                    if (response.code != 206 && response.code != 200) return@use null
                    val total = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?: response.header("Content-Length")?.toLongOrNull()?.takeIf { response.code == 200 }
                    val data = response.body?.byteStream()?.use { input ->
                        val buffer = ByteArray(upperExclusive)
                        var read = 0
                        while (read < buffer.size) {
                            checkAudioRequest()
                            val count = input.read(buffer, read, buffer.size - read)
                            if (count < 0) break
                            read += count
                        }
                        buffer.copyOf(read)
                    } ?: return@use null
                    data to total?.takeIf { it > 0 }
                }
            } catch (_: java.net.SocketTimeoutException) {
                null
            } catch (interrupted: InterruptedIOException) {
                throw interrupted
            } catch (_: IOException) {
                null
            }
        }
        val initial = range(INITIAL_HEADER_BYTES + BOX_HEADER_BYTES) ?: return null
        var (data, total) = initial
        val needed = moovEnd(data) ?: return null
        if (needed + BOX_HEADER_BYTES > data.size) {
            if (needed + BOX_HEADER_BYTES > MAX_HEADER_BYTES) return null
            // Read past `moov` as well, so the `mdat` header that follows it is available.
            val expanded = range(needed + BOX_HEADER_BYTES) ?: return null
            data = expanded.first
            total = expanded.second ?: total
        }
        return if (headerLength(data) != null) data to total else null
    }

    private fun parseMovieDurationMs(bytes: ByteArray, movieChildren: List<Box>): Long? {
        val mvhd = movieChildren.findType("mvhd") ?: return null
        if (mvhd.payloadLength < 20) return null
        val version = bytes[mvhd.payload].unsigned()
        val (timescale, duration) = if (version == 1) {
            if (mvhd.payloadLength < 32) return null
            read(bytes, mvhd.payload + 20, 4) to read(bytes, mvhd.payload + 24, 8)
        } else {
            read(bytes, mvhd.payload + 12, 4) to read(bytes, mvhd.payload + 16, 4)
        }
        return if (timescale > 0 && duration > 0) (duration * 1000L) / timescale else null
    }

    private fun parseMediaDurationMs(bytes: ByteArray, mediaChildren: List<Box>): Long? {
        val mdhd = mediaChildren.findType("mdhd") ?: return null
        if (mdhd.payloadLength < 20) return null
        val version = bytes[mdhd.payload].unsigned()
        val (timescale, duration) = if (version == 1) {
            if (mdhd.payloadLength < 32) return null
            read(bytes, mdhd.payload + 20, 4) to read(bytes, mdhd.payload + 24, 8)
        } else {
            read(bytes, mdhd.payload + 12, 4) to read(bytes, mdhd.payload + 16, 4)
        }
        return if (timescale > 0 && duration > 0) (duration * 1000L) / timescale else null
    }

    private data class EsdsInfo(val sampleRate: Int, val channels: Int, val avgBitrate: Int?)

    private fun parseEsds(bytes: ByteArray, start: Int, end: Int): EsdsInfo? {
        // FullBox header = 4 bytes
        var cursor = start + 4
        if (cursor >= end) return null
        var avgBitrate: Int? = null
        var sampleRate = 0
        var channels = 0
        val aacRates = intArrayOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050, 16_000, 12_000, 11_025, 8_000, 7_350)
        fun readDescrLen(): Int {
            var size = 0
            repeat(4) {
                if (cursor >= end) return -1
                val b = bytes[cursor++].unsigned()
                size = (size shl 7) or (b and 0x7f)
                if ((b and 0x80) == 0) return size
            }
            return size
        }
        while (cursor < end) {
            val tag = bytes[cursor++].unsigned()
            val len = readDescrLen()
            if (len < 0 || cursor + len > end) break
            when (tag) {
                0x03 -> { // ES_Descriptor
                    if (len < 3) break
                    cursor += 2
                    val flags = bytes[cursor++].unsigned()
                    if ((flags and 0x80) != 0) cursor += 2
                    if ((flags and 0x40) != 0 && cursor < end) cursor += 1 + bytes[cursor].unsigned()
                    if ((flags and 0x20) != 0) cursor += 2
                }
                0x04 -> { // DecoderConfigDescriptor
                    if (len < 13) break
                    // objectTypeIndication(1) + streamType(1) + bufferSizeDB(3) + maxBitrate(4) + avgBitrate(4)
                    avgBitrate = read(bytes, cursor + 9, 4).toInt().takeIf { it > 0 }
                    cursor += 13
                }
                0x05 -> { // DecoderSpecificInfo (AudioSpecificConfig)
                    if (len >= 2) {
                        val b0 = bytes[cursor].unsigned()
                        val b1 = bytes[cursor + 1].unsigned()
                        val freqIdx = ((b0 and 0x07) shl 1) or (b1 ushr 7)
                        sampleRate = aacRates.getOrNull(freqIdx) ?: 0
                        val ch = (b1 ushr 3) and 0x0f
                        channels = if (ch == 7) 8 else ch
                    }
                    cursor += len
                }
                else -> cursor += len
            }
        }
        return if (sampleRate > 0 || avgBitrate != null) EsdsInfo(sampleRate, channels, avgBitrate) else null
    }

    fun decrypt(bytes: ByteArray, output: OutputStream, key: ByteArray) {
        if (key.size != 16) throw InvalidAudio()
        val top = boxes(bytes, 0, bytes.size)
        val movie = top.require("moov")
        val media = top.require("mdat")
        val table = listOf("trak", "mdia", "minf", "stbl").fold(movie) { box, type ->
            boxes(bytes, box.payload, box.end).require(type)
        }
        val children = boxes(bytes, table.payload, table.end)
        val sizes = children.require("stsz")
        val description = children.require("stsd")
        val encryption = (children + boxes(bytes, movie.payload, movie.end)).require("senc")
        if (sizes.payloadLength < 12 || description.payloadLength < 8 || encryption.payloadLength < 8) throw InvalidAudio()

        val fixedSize = read(bytes, sizes.payload + 4)
        val sampleCount = read(bytes, sizes.payload + 8)
        var info = encryption.payload
        val flags = read(bytes, info) and 0xff_ffff
        if (flags and 2L.inv() != 0L || sampleCount !in 1..4_194_304 ||
            sampleCount != read(bytes, info + 4) ||
            fixedSize == 0L && sampleCount > (sizes.payloadLength - 12) / 4
        ) throw InvalidAudio()
        info += 8

        val entry = boxes(bytes, description.payload + 8, description.end).require("enca")
        if (entry.payloadLength < 28) throw InvalidAudio()
        val entryChildren = boxes(bytes, entry.payload + 28, entry.end)
        val protection = (entryChildren + children).findType("sinf")
        val protectionChildren = protection?.let { boxes(bytes, it.payload, it.end) }.orEmpty()
        val format = (protectionChildren + entryChildren).firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
        val original = format?.let { bytes.copyOfRange(it.payload, it.payload + 4) } ?: "mp4a".toByteArray()
        val scheme = protectionChildren.findType("schi")
        val encryptionBox = scheme?.let { boxes(bytes, it.payload, it.end).findType("tenc") }
        val ivLength = encryptionBox?.takeIf { it.payloadLength >= 8 }?.let { bytes[it.payload + 7].unsigned() } ?: 8
        if (ivLength !in listOf(8, 16) || sampleCount > (encryption.end - info) / ivLength) throw InvalidAudio()

        fun writeClear(start: Int, end: Int) {
            val type = entry.start + 4
            if (type in start until end) {
                output.write(bytes, start, type - start)
                output.write(original)
                output.write(bytes, type + 4, end - (type + 4))
            } else output.write(bytes, start, end - start)
        }

        writeClear(0, media.payload)
        var position = media.payload
        for (sample in 0 until sampleCount.toInt()) {
            if (sample % 256 == 0 && Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("汽水音频解码已取消")
            }
            val size = if (fixedSize > 0) fixedSize else read(bytes, sizes.payload + 12 + sample * 4)
            if (size !in 1..(media.end - position).toLong() || ivLength > encryption.end - info) throw InvalidAudio()
            val end = position + size.toInt()
            val iv = ByteArray(16)
            bytes.copyInto(iv, 0, info, info + ivLength)
            info += ivLength
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            }
            if (flags and 2 == 0L) {
                output.write(cipher.doFinal(bytes, position, size.toInt()))
                position = end
                continue
            }
            if (encryption.end - info < 2) throw InvalidAudio()
            val parts = read(bytes, info, 2).toInt()
            info += 2
            if (parts > (encryption.end - info) / 6) throw InvalidAudio()
            repeat(parts) {
                val clear = read(bytes, info, 2).toInt()
                val protected = read(bytes, info + 2)
                info += 6
                if (clear > end - position || protected > end - position - clear) throw InvalidAudio()
                output.write(bytes, position, clear)
                position += clear
                if (protected > 0) output.write(cipher.update(bytes, position, protected.toInt()))
                position += protected.toInt()
            }
            if (cipher.doFinal().isNotEmpty()) throw InvalidAudio()
            output.write(bytes, position, end - position)
            position = end
        }
        if (position != media.end || info != encryption.end) throw InvalidAudio()
        writeClear(media.end, bytes.size)
    }

    /**
     * Streaming file-backed MP4 sample decryption using RandomAccessFile.
     * Reads only box headers / `moov` metadata into memory and streams `mdat`
     * sample-by-sample, keeping peak heap usage under a few megabytes even for
     * 100+ MB Hi-Res files.
     */
    fun decryptFile(source: File, output: OutputStream, key: ByteArray) {
        if (key.size != 16 || !source.isFile) throw InvalidAudio()
        val fileLength = source.length()
        if (fileLength < 16 || fileLength > MAX_DECRYPT_FILE_BYTES) throw InvalidAudio()
        java.io.RandomAccessFile(source, "r").use { raf ->
            val top = scanTopBoxes(raf, fileLength)
            val movie = top.firstOrNull { it.type == "moov" } ?: throw InvalidAudio()
            val media = top.firstOrNull { it.type == "mdat" } ?: throw InvalidAudio()
            if (movie.length > MAX_MOOV_BYTES) throw InvalidAudio()

            val movieBytes = ByteArray(movie.length.toInt())
            raf.seek(movie.start)
            raf.readFully(movieBytes)

            val movieHeader = (movie.payload - movie.start).toInt()
            val table = listOf("trak", "mdia", "minf", "stbl").fold(Box("moov", 0, movieHeader, movieBytes.size)) { box, type ->
                boxes(movieBytes, box.payload, box.end).require(type)
            }
            val children = boxes(movieBytes, table.payload, table.end)
            val sizes = children.require("stsz")
            val description = children.require("stsd")
            val encryption = (children + boxes(movieBytes, movieHeader, movieBytes.size)).require("senc")
            if (sizes.payloadLength < 12 || description.payloadLength < 8 || encryption.payloadLength < 8) throw InvalidAudio()

            val fixedSize = read(movieBytes, sizes.payload + 4)
            val sampleCount = read(movieBytes, sizes.payload + 8)
            var info = encryption.payload
            val flags = read(movieBytes, info) and 0xff_ffff
            if (flags and 2L.inv() != 0L || sampleCount !in 1..4_194_304 ||
                sampleCount != read(movieBytes, info + 4) ||
                fixedSize == 0L && sampleCount > (sizes.payloadLength - 12) / 4
            ) throw InvalidAudio()
            info += 8

            val entry = boxes(movieBytes, description.payload + 8, description.end).require("enca")
            if (entry.payloadLength < 28) throw InvalidAudio()
            val entryChildren = boxes(movieBytes, entry.payload + 28, entry.end)
            val protection = (entryChildren + children).findType("sinf")
            val protectionChildren = protection?.let { boxes(movieBytes, it.payload, it.end) }.orEmpty()
            val format = (protectionChildren + entryChildren).firstOrNull { it.type == "frma" && it.payloadLength >= 4 }
            val original = format?.let { movieBytes.copyOfRange(it.payload, it.payload + 4) } ?: "mp4a".toByteArray()
            val scheme = protectionChildren.findType("schi")
            val encryptionBox = scheme?.let { boxes(movieBytes, it.payload, it.end).findType("tenc") }
            val ivLength = encryptionBox?.takeIf { it.payloadLength >= 8 }?.let { movieBytes[it.payload + 7].unsigned() } ?: 8
            if (ivLength !in listOf(8, 16) || sampleCount > (encryption.end - info) / ivLength) throw InvalidAudio()

            val entryTypeAbsolute = movie.start + entry.start + 4L
            val copyBuf = ByteArray(64 * 1024)
            fun streamClear(startPos: Long, endPos: Long) {
                var cursor = startPos
                while (cursor < endPos) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    if (entryTypeAbsolute in cursor until endPos) {
                        if (entryTypeAbsolute > cursor) {
                            streamRaw(raf, cursor, entryTypeAbsolute - cursor, copyBuf, output)
                        }
                        output.write(original)
                        cursor = entryTypeAbsolute + 4L
                    } else {
                        val count = endPos - cursor
                        streamRaw(raf, cursor, count, copyBuf, output)
                        cursor = endPos
                    }
                }
            }

            streamClear(0L, media.payload)
            raf.seek(media.payload)
            var position = media.payload
            val keySpec = SecretKeySpec(key, "AES")
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            val iv = ByteArray(16)
            val sampleBuf = ByteArray(64 * 1024)
            val plainBuf = ByteArray(sampleBuf.size + 16)

            fun streamClearSample(length: Int) {
                var left = length
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    val count = minOf(copyBuf.size, left)
                    raf.readFully(copyBuf, 0, count)
                    output.write(copyBuf, 0, count)
                    left -= count
                    position += count
                }
            }

            fun decryptProtectedSample(length: Int) {
                var left = length
                while (left > 0) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException("汽水音频解码已取消")
                    val count = minOf(sampleBuf.size, left)
                    raf.readFully(sampleBuf, 0, count)
                    val written = cipher.update(sampleBuf, 0, count, plainBuf, 0)
                    if (written > 0) output.write(plainBuf, 0, written)
                    left -= count
                    position += count
                }
            }

            for (sample in 0 until sampleCount.toInt()) {
                if (sample % 256 == 0 && Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("汽水音频解码已取消")
                }
                val size = if (fixedSize > 0) fixedSize else read(movieBytes, sizes.payload + 12 + sample * 4)
                if (size !in 1..(media.end - position) || ivLength > encryption.end - info) throw InvalidAudio()
                val sampleSize = size.toInt()

                iv.fill(0)
                movieBytes.copyInto(iv, 0, info, info + ivLength)
                info += ivLength
                cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv))

                if (flags and 2 == 0L) {
                    decryptProtectedSample(sampleSize)
                    val finalBytes = cipher.doFinal(plainBuf, 0)
                    if (finalBytes > 0) output.write(plainBuf, 0, finalBytes)
                    continue
                }
                if (encryption.end - info < 2) throw InvalidAudio()
                val parts = read(movieBytes, info, 2).toInt()
                info += 2
                if (parts > (encryption.end - info) / 6) throw InvalidAudio()
                var consumed = 0
                repeat(parts) {
                    val clear = read(movieBytes, info, 2).toInt()
                    val protectedLen = read(movieBytes, info + 2).toInt()
                    info += 6
                    if (clear < 0 || protectedLen < 0 || clear > sampleSize - consumed ||
                        protectedLen > sampleSize - consumed - clear
                    ) {
                        throw InvalidAudio()
                    }
                    if (clear > 0) streamClearSample(clear)
                    if (protectedLen > 0) decryptProtectedSample(protectedLen)
                    consumed += clear + protectedLen
                }
                if (cipher.doFinal(plainBuf, 0) != 0) throw InvalidAudio()
                if (consumed < sampleSize) streamClearSample(sampleSize - consumed)
            }
            if (position != media.end || info != encryption.end) throw InvalidAudio()
            streamClear(media.end, fileLength)
        }
    }

    private data class FileBox(val type: String, val start: Long, val payload: Long, val end: Long) {
        val length: Long get() = end - start
    }

    private fun scanTopBoxes(raf: java.io.RandomAccessFile, fileLength: Long): List<FileBox> {
        val result = mutableListOf<FileBox>()
        var cursor = 0L
        val headerBuf = ByteArray(16)
        while (cursor < fileLength) {
            val remaining = fileLength - cursor
            if (remaining < 8L || result.size >= 8192) throw InvalidAudio()
            raf.seek(cursor)
            raf.readFully(headerBuf, 0, 8)
            var size = read(headerBuf, 0)
            val headerLen = if (size == 1L) 16L else 8L
            if (remaining < headerLen) throw InvalidAudio()
            if (size == 1L) {
                raf.readFully(headerBuf, 8, 8)
                size = read(headerBuf, 8, 8)
            } else if (size == 0L) {
                size = remaining
            }
            if (size < headerLen || size > remaining) throw InvalidAudio()
            val type = String(headerBuf, 4, 4, Charsets.US_ASCII)
            result.add(FileBox(type, cursor, cursor + headerLen, cursor + size))
            cursor += size
        }
        return result
    }

    private fun streamRaw(raf: java.io.RandomAccessFile, start: Long, length: Long, buffer: ByteArray, output: OutputStream) {
        raf.seek(start)
        var remaining = length
        while (remaining > 0L) {
            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
            val read = raf.read(buffer, 0, toRead)
            if (read <= 0) throw InvalidAudio()
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    private data class Box(val type: String, val start: Int, val payload: Int, val end: Int) {
        val payloadLength get() = end - payload
    }

    private fun boxes(bytes: ByteArray, start: Int, end: Int): List<Box> {
        val boxes = mutableListOf<Box>()
        var cursor = start
        while (cursor < end) {
            val remaining = end - cursor
            if (remaining < 8 || boxes.size >= 8192) throw InvalidAudio()
            var size = read(bytes, cursor)
            val header = if (size == 1L) 16 else 8
            if (remaining < header) throw InvalidAudio()
            if (size == 1L) size = read(bytes, cursor + 8, 8) else if (size == 0L) size = remaining.toLong()
            if (size < header || size > remaining) throw InvalidAudio()
            val type = String(bytes, cursor + 4, 4, Charsets.US_ASCII)
            val next = cursor + size.toInt()
            boxes.add(Box(type, cursor, cursor + header, next))
            cursor = next
        }
        return boxes
    }

    private fun List<Box>.findType(type: String) = firstOrNull { it.type == type }
    private fun List<Box>.require(type: String) = findType(type) ?: throw InvalidAudio()

    private fun read(bytes: ByteArray, start: Int, length: Int = 4): Long {
        var result = 0L
        for (index in start until start + length) result = (result shl 8) or bytes[index].unsigned().toLong()
        return result
    }

    private fun Byte.unsigned() = toInt() and 255

    private const val MAX_DECRYPT_FILE_BYTES = 512L * 1024 * 1024
    private const val MAX_MOOV_BYTES = 32L * 1024 * 1024

    /** Streaming reads never cover more than the whole-file path accepts as an authorized audio. */
    private const val MAX_STREAM_BYTES = 160L * 1024 * 1024

    /** Bounds the per-sample offset table a streaming session keeps in memory. */
    private const val MAX_STREAM_SAMPLES = 1_048_576

    private const val INITIAL_HEADER_BYTES = 64 * 1024
    private const val BOX_HEADER_BYTES = 16
    private const val MAX_HEADER_BYTES = 4 * 1024 * 1024

    private class InvalidAudio : IOException("无法解码汽水音乐授权音频")
}

internal class EncryptedAudioAccess(
    val identity: String,
    val http: OkHttpClient,
    val check: () -> Unit,
)

internal class QishuiAudioCache internal constructor(
    private val cacheDir: File,
    private val access: (QishuiStream) -> EncryptedAudioAccess = { stream ->
        val media = stream.pluginMedia ?: throw TrackUnavailable("加密音频缺少插件授权")
        EncryptedAudioAccess("plugin/${media.provider.sourceId}/${media.revision}/${media.url}", media.client, media::check)
    },
) {
    private val locks = List(4) { Any() }
    private val folder get() = File(cacheDir, "qishui-audio")
    @Volatile private var maxBytes: Long = DEFAULT_MAX_BYTES
    private val pinLock = Any()
    private val pins = LinkedHashMap<String, String>() // token -> canonical file path
    private val deferredDeletes = LinkedHashSet<String>() // canonical file paths pending unlink after pin release
    private val streamLock = Any()
    private val streamSessions = LinkedHashMap<String, QishuiStreamSession>(8, .75f, true)
    private val streamFailures = LinkedHashMap<String, Long>(8, .75f, true)
    private val downloadMonitor = Any()
    private val downloadsInFlight = LinkedHashSet<String>()
    private val cachedBytes = java.util.concurrent.atomic.AtomicLong(-1L)
    private fun resourceId(stream: QishuiStream, key: ByteArray): String =
        digestOf(access(stream).identity.toByteArray() + key)

    fun resolve(stream: QishuiStream, streaming: Boolean, allowWholeFile: Boolean): OfficialAudio {
        val local = findPrepared(stream)
        if (local == null && streaming && streamingAvailable(stream)) {
            val probe = QishuiAudio.probe(stream, access(stream).http)
            if (probe != null) {
                val address = prepareStreaming(stream, probe.header, probe.totalBytes, probe.audio.url)
                if (address != null) return probe.audio.copy(url = address, durationEvidence = AudioHeader.DurationEvidence.Actual)
            }
        }
        if (local == null && !allowWholeFile) throw TrackUnavailable("预查找不下载加密整曲")
        val file = local?.toURI() ?: prepare(stream)
        return OfficialAudioProbe.local(file, stream.durationMs)?.takeIf { it.durationMs != null }
            ?: throw TrackUnavailable("无法校验解密后的音频")
    }

    private fun downloadInFlight(id: String): Boolean = synchronized(downloadMonitor) { id in downloadsInFlight }

    fun prepare(stream: QishuiStream): URI = prepare(stream, maxDownloadBytes = null)

    private fun prepare(stream: QishuiStream, maxDownloadBytes: Long?): URI {
        val auth = stream.playAuth ?: return stream.url
        val checkAccount = access(stream).check
        checkAccount()
        val key = QishuiAudio.key(auth)
        val id = resourceId(stream, key)
        return synchronized(locks[(id.hashCode() and Int.MAX_VALUE) % locks.size]) {
            checkAccount()
            prepareFile(stream, key, id, checkAccount, maxDownloadBytes)
        }
    }

    fun findPrepared(stream: QishuiStream): File? {
        val auth = stream.playAuth ?: return null
        access(stream).check()
        val key = runCatching { QishuiAudio.key(auth) }.getOrNull() ?: return null
        val file = File(folder, "${resourceId(stream, key)}.m4a")
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    /**
     * Whether [stream] may still be served piecewise, decided without touching the network.
     *
     * A retired session, an unauthorized account and a whole-file download of this very resource
     * that is already running all answer false, so a resolution never re-probes a dead session and
     * never opens a second transfer for bytes another path is already fetching.
     */
    fun streamingAvailable(stream: QishuiStream): Boolean {
        val auth = stream.playAuth ?: return false
        access(stream).check()
        val key = runCatching { QishuiAudio.key(auth) }.getOrNull() ?: return false
        val id = resourceId(stream, key)
        return !streamingFailed(id) && !downloadInFlight(id)
    }

    /**
     * Registers [stream] for piecewise playback when its probed header proves the file can be
     * decrypted sample by sample, and returns the address playback reads it through.
     *
     * Returns null whenever that proof is missing — an unmappable layout, an unknown total length,
     * a resource whose streaming read already failed, a whole-file download of the same resource
     * that is already running, or an account that is no longer the one the key was authorized for
     * — so the caller keeps the whole-file download as the fallback.
     */
    fun prepareStreaming(
        stream: QishuiStream, header: ByteArray, totalBytes: Long?,
        address: URI? = null,
    ): URI? {
        val auth = stream.playAuth ?: return null
        access(stream).check()
        val key = runCatching { QishuiAudio.key(auth) }.getOrNull() ?: return null
        val layout = QishuiAudio.layout(header, totalBytes) ?: return null
        val id = resourceId(stream, key)
        if (streamingFailed(id) || downloadInFlight(id)) return null
        val session = QishuiStreamSession(
            id = id,
            stream = stream,
            key = key,
            layout = layout,
            authorize = access(stream).check,
            reportFailure = { markStreamingFailed(id) },
            // The address the header was actually read from is the address the bytes are read from.
            address = address ?: stream.url,
        )
        synchronized(streamLock) {
            streamSessions[id] = session
            while (streamSessions.size > MAX_STREAM_SESSIONS) streamSessions.remove(streamSessions.keys.first())
        }
        return session.uri
    }

    fun streamingSession(uri: android.net.Uri): QishuiStreamSession? {
        if (uri.scheme != QISHUI_STREAM_SCHEME) return null
        val id = uri.lastPathSegment?.takeIf(String::isNotBlank) ?: return null
        return synchronized(streamLock) { streamSessions[id] }
    }

    /**
     * Downloads and decrypts a streamable resource once, so a later playback reads it from disk
     * instead of the network. Returns the bytes kept, or zero when nothing was prepared.
     */
    fun warmStreaming(uri: android.net.Uri, maxBytes: Long = MAX_AUTHORIZED_AUDIO_BYTES): Long {
        if (maxBytes <= 0L) return 0L
        val session = streamingSession(uri) ?: return 0L
        // Playback is already transferring these bytes; a second download would transfer the same
        // resource twice for nothing.
        if (session.activeReads.get() > 0) return 0L
        if (session.stream.bytes?.let { it > maxBytes } == true) return 0L
        return try {
            val prepared = prepare(session.stream, maxDownloadBytes = maxBytes)
            val bytes = if (prepared.scheme == "file") File(prepared).length().coerceAtLeast(0L) else 0L
            bytes.takeIf { it in 1..maxBytes } ?: 0L
        } catch (cancelled: InterruptedIOException) {
            throw cancelled
        } catch (_: IOException) {
            0L
        }
    }

    private fun markStreamingFailed(id: String) = synchronized(streamLock) {
        streamFailures[id] = System.currentTimeMillis()
        while (streamFailures.size > MAX_STREAM_FAILURES) streamFailures.remove(streamFailures.keys.first())
    }

    private fun streamingFailed(id: String): Boolean = synchronized(streamLock) {
        val failedAt = streamFailures[id] ?: return@synchronized false
        if (System.currentTimeMillis() - failedAt > STREAM_FAILURE_TTL_MS) {
            streamFailures.remove(id)
            false
        } else true
    }

    /**
     * Pins an existing decrypted cache file while playback, prebuffering, or download copy
     * reads from it so LRU/TTL eviction or user cache clearing never unlinks an active file.
     */
    fun acquirePin(file: File): String? {
        if (!file.isFile || file.length() <= 0L) return null
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return null
        val folderCanonical = runCatching { folder.canonicalPath }.getOrNull() ?: return null
        if (!canonical.startsWith(folderCanonical)) return null
        synchronized(pinLock) {
            if (!file.isFile || file.length() <= 0L) return null
            val token = java.util.UUID.randomUUID().toString()
            pins[token] = canonical
            deferredDeletes.remove(canonical)
            file.setLastModified(System.currentTimeMillis())
            return token
        }
    }

    fun releasePin(token: String) {
        val toDelete: File? = synchronized(pinLock) {
            val path = pins.remove(token) ?: return
            if (path !in pins.values && deferredDeletes.remove(path)) File(path) else null
        }
        if (toDelete != null) {
            toDelete.delete()
            cachedBytes.set(-1L)
        }
    }

    fun isPinned(file: File): Boolean {
        val canonical = runCatching { file.canonicalPath }.getOrNull() ?: return false
        return synchronized(pinLock) { canonical in pins.values }
    }

    internal fun activePinCount(): Int = synchronized(pinLock) { pins.size }

    fun bytes(): Long {
        val known = cachedBytes.get()
        if (known >= 0L) return known
        val computed = folder.takeIf(File::isDirectory)?.listFiles()?.asSequence()
            ?.filter(File::isFile)?.sumOf(File::length) ?: 0L
        cachedBytes.compareAndSet(-1L, computed)
        return computed
    }

    @Synchronized
    fun clear() {
        folder.listFiles().orEmpty()
            .filter { it.isFile && it.extension in setOf("m4a", "part") }
            .forEach(::deleteOrDefer)
        cachedBytes.set(-1L)
    }

    @Synchronized
    fun trim(limitBytes: Long = maxBytes) {
        maxBytes = limitBytes.coerceAtLeast(0L)
        val dir = folder
        if (!dir.isDirectory) {
            cachedBytes.set(0L)
            return
        }
        val now = System.currentTimeMillis()
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "part" && now - it.lastModified() > 600_000L }
            .forEach(File::delete)
        val files = dir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "m4a" }
            .sortedByDescending(File::lastModified)
        if (maxBytes == 0L) {
            files.forEach(::deleteOrDefer)
            cachedBytes.set(-1L)
            return
        }
        var cumulative = 0L
        var retainedCount = 0
        for (file in files) {
            if (isPinned(file)) {
                cumulative += file.length()
                retainedCount++
                continue
            }
            if (retainedCount >= MAX_RETAINED_FILES || cumulative + file.length() > maxBytes) {
                deleteOrDefer(file)
            } else {
                cumulative += file.length()
                retainedCount++
            }
        }
        cachedBytes.set(-1L)
    }

    private fun deleteOrDefer(file: File) {
        if (!file.exists()) return
        val canonical = runCatching { file.canonicalPath }.getOrNull()
        if (canonical == null) {
            file.delete()
            cachedBytes.set(-1L)
            return
        }
        val deleteNow = synchronized(pinLock) {
            if (canonical in pins.values) {
                deferredDeletes += canonical
                false
            } else true
        }
        if (deleteNow) {
            file.delete()
            cachedBytes.set(-1L)
        }
    }

    private fun prepareFile(
        stream: QishuiStream,
        key: ByteArray,
        id: String,
        checkAccount: () -> Unit,
        maxDownloadBytes: Long?,
    ): URI {
        val dir = folder.apply { mkdirs() }
        val output = File(dir, "$id.m4a")
        val threshold = System.currentTimeMillis() - 600_000
        dir.listFiles().orEmpty()
            .filter { it.extension in setOf("m4a", "part") && it != output && it.lastModified() < threshold }
            .forEach(::deleteOrDefer)
        if (output.isFile && output.length() > 0) {
            output.setLastModified(System.currentTimeMillis())
            return output.toURI()
        }
        // Announce the transfer, so a streaming read of the same resource joins it instead of
        // fetching the very same bytes a second time.
        synchronized(downloadMonitor) { downloadsInFlight += id }
        val encrypted = File.createTempFile("enc-", ".part", dir)
        val temp = File.createTempFile("pending-", ".part", dir)
        cachedBytes.set(-1L)
        try {
            downloadWithFallback(stream.allUrls, encrypted, checkAccount, maxDownloadBytes, access(stream).http)
            temp.outputStream().buffered(64 * 1024).use { QishuiAudio.decryptFile(encrypted, it, key) }
            encrypted.delete()
            checkAccount()
            if (!temp.renameTo(output)) throw TrackUnavailable()
            prune(dir, output)
            return output.toURI()
        } finally {
            synchronized(downloadMonitor) { downloadsInFlight -= id }
            encrypted.delete()
            temp.delete()
            cachedBytes.set(-1L)
        }
    }

    private class PrefetchLimitExceeded : IOException("汽水音频超过本次预热字节预算")

    private fun downloadWithFallback(
        urls: List<URI>, destination: File, checkAccount: () -> Unit, maxBytes: Long?, http: OkHttpClient,
    ) {
        var lastError: IOException? = null
        for (url in urls) {
            checkAccount()
            val request = Request.Builder()
                .url(url.toASCIIString())
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    checkAccount()
                    if (response.code != 200) throw IOException("无法读取汽水音乐授权音频（HTTP ${response.code}）")
                    val body = response.body ?: throw IOException("汽水音乐授权音频为空")
                    if (maxBytes != null && body.contentLength() > maxBytes) throw PrefetchLimitExceeded()
                    var total = 0L
                    destination.outputStream().buffered(65536).use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                checkAccount()
                                val remaining = maxBytes?.minus(total)
                                val count = if (remaining == null) input.read(buffer) else if (remaining == 0L) {
                                    if (input.read() >= 0) throw PrefetchLimitExceeded()
                                    -1
                                } else input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                                if (count < 0) break
                                total += count
                                if (total > MAX_AUTHORIZED_AUDIO_BYTES) throw IOException("授权音频过大")
                                out.write(buffer, 0, count)
                            }
                        }
                    }
                    if (total <= 0L) throw IOException("汽水音乐授权音频为空")
                    return
                }
            } catch (timeout: java.net.SocketTimeoutException) {
                lastError = timeout
                destination.delete()
            } catch (cancelled: InterruptedIOException) {
                throw cancelled
            } catch (limited: PrefetchLimitExceeded) {
                throw limited
            } catch (unavailable: TrackUnavailable) {
                throw unavailable
            } catch (error: IOException) {
                lastError = error
                destination.delete()
            }
        }
        throw lastError ?: IOException("无法读取汽水音乐授权音频")
    }

    @Synchronized
    private fun prune(dir: File, retained: File) {
        val others = dir.listFiles().orEmpty()
            .filter { it.extension == "m4a" && it != retained }
            .sortedByDescending(File::lastModified)
        var cumulative = retained.length()
        var retainedCount = 1
        for (file in others) {
            if (isPinned(file)) {
                cumulative += file.length()
                retainedCount++
                continue
            }
            if (maxBytes == 0L || retainedCount >= MAX_RETAINED_FILES || cumulative + file.length() > maxBytes) {
                deleteOrDefer(file)
            } else {
                cumulative += file.length()
                retainedCount++
            }
        }
        cachedBytes.set(-1L)
    }

    companion object {
        private const val MAX_AUTHORIZED_AUDIO_BYTES = 160L * 1024 * 1024
        private const val DEFAULT_MAX_BYTES = 256L * 1024 * 1024
        private const val MAX_RETAINED_FILES = 6
        private const val MAX_STREAM_SESSIONS = 4
        private const val MAX_STREAM_FAILURES = 32
        private const val STREAM_FAILURE_TTL_MS = 30 * 60_000L
        private var cache: QishuiAudioCache? = null
        @Synchronized fun obtain(directory: File): QishuiAudioCache =
            cache ?: QishuiAudioCache(directory).also { cache = it }
    }

    private fun digestOf(value: ByteArray): String = Hashing.sha256Hex(value)
}
