package org.feoearth.coda

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URI

class QishuiQualityResolutionTest {

    @Test
    fun inspectHeaderParsesEncryptedFlacAlacAndAacMp4HeadersAccurately() {
        val hiResFlac = buildMp4Header(
            durationSec = 200,
            entryType = "enca",
            originalFormat = "fLaC",
            codecBox = buildDfLaBox(sampleRate = 96_000, channels = 2, bitDepth = 24),
        )
        val hiResInfo = requireNotNull(QishuiAudio.inspectHeader(hiResFlac, totalBytes = 68_000_000L))
        assertEquals("audio/flac", hiResInfo.specification.mime)
        assertEquals(96_000, hiResInfo.specification.sampleRate)
        assertEquals(24, hiResInfo.specification.bitsPerSample)
        assertEquals(2, hiResInfo.specification.channels)
        assertEquals(200_000L, hiResInfo.durationMs)
        assertEquals(AudioQuality.HiRes, hiResInfo.specification.tier(null))

        val cdFlac = buildMp4Header(
            durationSec = 200,
            entryType = "enca",
            originalFormat = "fLaC",
            codecBox = buildDfLaBox(sampleRate = 44_100, channels = 2, bitDepth = 16),
        )
        val cdInfo = requireNotNull(QishuiAudio.inspectHeader(cdFlac))
        assertEquals("audio/flac", cdInfo.specification.mime)
        assertEquals(44_100, cdInfo.specification.sampleRate)
        assertEquals(16, cdInfo.specification.bitsPerSample)
        assertEquals(AudioQuality.Lossless, cdInfo.specification.tier(null))

        val alac = buildMp4Header(
            durationSec = 180,
            entryType = "enca",
            originalFormat = "alac",
            codecBox = buildAlacBox(sampleRate = 48_000, channels = 2, bitDepth = 24),
        )
        val alacInfo = requireNotNull(QishuiAudio.inspectHeader(alac))
        assertEquals("audio/alac", alacInfo.specification.mime)
        assertEquals(48_000, alacInfo.specification.sampleRate)
        assertEquals(24, alacInfo.specification.bitsPerSample)
        assertEquals(AudioQuality.HiRes, alacInfo.specification.tier(null))

        val aac = buildMp4Header(
            durationSec = 200,
            entryType = "enca",
            originalFormat = "mp4a",
            codecBox = buildEsdsBox(sampleRateIndex = 4, channels = 2, avgBitrate = 320_000),
        )
        val aacInfo = requireNotNull(QishuiAudio.inspectHeader(aac))
        assertEquals("audio/mp4a-latm", aacInfo.specification.mime)
        assertEquals(44_100, aacInfo.specification.sampleRate)
        assertEquals(320_000, aacInfo.specification.bitrate)
        assertEquals(AudioQuality.Extra, aacInfo.specification.tier(aacInfo.specification.bitrate))
    }

    @Test
    fun probeHeaderVerifiesEncryptedHiResViaRangeRequestWithoutFullDownload() {
        val header = buildMp4Header(
            durationSec = 200,
            entryType = "enca",
            originalFormat = "fLaC",
            codecBox = buildDfLaBox(sampleRate = 96_000, channels = 2, bitDepth = 24),
        )
        // The probe reads just past `moov` as well, so the `mdat` header that follows it is available.
        val served = header + ByteArray(16)
        val ranges = mutableListOf<String?>()
        val totalSize = 64_000_000L
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            ranges.add(req.header("Range"))
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Range", "bytes 0-${served.size - 1}/$totalSize")
                .body(served.toResponseBody("audio/mp4".toMediaType()))
                .build()
        }.build()

        val stream = QishuiStream(
            url = URI("https://v1.douyinvod.com/hires.m4a"),
            bitrate = 0,
            playAuth = "synthetic-auth",
            quality = AudioQuality.HiRes,
            bytes = totalSize,
            durationMs = 200_000L,
        )
        val probed = requireNotNull(QishuiAudio.probe(stream, http)?.audio)
        assertEquals(listOf("bytes=0-65551"), ranges)
        assertTrue(probed.verified)
        assertEquals(AudioQuality.HiRes, probed.quality)
        assertEquals("audio/flac", probed.specification?.mime)
        assertEquals(96_000, probed.specification?.sampleRate)
        assertEquals(24, probed.specification?.bitsPerSample)
        assertEquals(2_560_000, probed.bitrate)
        assertEquals(totalSize, probed.bytes)
    }

    @Test
    fun qualitySpecDetailFormatsCodecSampleRateAndBitDepthCleanly() {
        val hiRes = DetectedQuality(AudioQuality.HiRes, 2_560_000, estimated = true, mime = "audio/flac", sampleRate = 96_000, bitDepth = 24)
        assertEquals("高解析度无损 · 约2560 kbps", PlayerQuality.label(hiRes))
        assertEquals("FLAC · 96 kHz · 24 bit", PlayerQuality.specDetail(hiRes))

        val lossless = DetectedQuality(AudioQuality.Lossless, 920_000, mime = "audio/flac", sampleRate = 44_100, bitDepth = 16)
        assertEquals("FLAC · 44.1 kHz · 16 bit", PlayerQuality.specDetail(lossless))

        val aac = DetectedQuality(AudioQuality.Extra, 320_000, mime = "audio/mp4a-latm", sampleRate = 48_000)
        assertEquals("AAC · 48 kHz", PlayerQuality.specDetail(aac))
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = 8 + payload.size
        out.write((size ushr 24) and 0xff)
        out.write((size ushr 16) and 0xff)
        out.write((size ushr 8) and 0xff)
        out.write(size and 0xff)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildMp4Header(durationSec: Int, entryType: String, originalFormat: String, codecBox: ByteArray): ByteArray {
        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(Charsets.US_ASCII))
        val mvhdPayload = ByteArray(24).apply {
            // version=0, timescale=1000 at offset 12, duration=durationSec*1000 at offset 16
            writeU32(this, 12, 1000)
            writeU32(this, 16, durationSec * 1000)
        }
        val mvhd = box("mvhd", mvhdPayload)
        val frma = box("frma", originalFormat.toByteArray(Charsets.US_ASCII))
        val sinf = box("sinf", frma)
        val entryPayload = ByteArrayOutputStream().apply {
            val fixed = ByteArray(28)
            fixed[17] = 2 // 2 channels
            fixed[19] = 16 // sample size
            fixed[24] = (44100 ushr 8).toByte()
            fixed[25] = (44100 and 0xff).toByte()
            write(fixed)
            write(codecBox)
            if (entryType == "enca") write(sinf)
        }.toByteArray()
        val entry = box(entryType, entryPayload)
        val stsdPayload = ByteArrayOutputStream().apply {
            write(ByteArray(8).also { it[7] = 1 }) // version/flags + entry_count=1
            write(entry)
        }.toByteArray()
        val stbl = box("stbl", box("stsd", stsdPayload))
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        val moov = box("moov", mvhd + trak)
        return ftyp + moov
    }

    private fun buildDfLaBox(sampleRate: Int, channels: Int, bitDepth: Int): ByteArray {
        val payload = ByteArray(42)
        // 4-byte fullbox + 4-byte block header + 34-byte STREAMINFO (packed rate/ch/depth at offset 8+10 = 18)
        val packed = (sampleRate.toLong() shl 44) or (((channels - 1).toLong() and 0x7L) shl 41) or (((bitDepth - 1).toLong() and 0x1fL) shl 36)
        for (i in 0 until 8) {
            payload[18 + i] = ((packed ushr (56 - i * 8)) and 0xffL).toByte()
        }
        return box("dfLa", payload)
    }

    private fun buildAlacBox(sampleRate: Int, channels: Int, bitDepth: Int): ByteArray {
        val payload = ByteArray(28)
        payload[4 + 5] = bitDepth.toByte()
        payload[4 + 9] = channels.toByte()
        writeU32(payload, 4 + 20, sampleRate)
        return box("alac", payload)
    }

    private fun buildEsdsBox(sampleRateIndex: Int, channels: Int, avgBitrate: Int): ByteArray {
        val asc = byteArrayOf(
            ((2 shl 3) or (sampleRateIndex ushr 1)).toByte(),
            (((sampleRateIndex and 1) shl 7) or (channels shl 3)).toByte(),
        )
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcdBody = ByteArray(13).apply {
            this[0] = 0x40
            this[1] = 0x15
            writeU32(this, 9, avgBitrate)
        } + dsi
        val dcd = byteArrayOf(0x04, dcdBody.size.toByte()) + dcdBody
        val esdBody = byteArrayOf(0x00, 0x01, 0x00) + dcd
        val esd = byteArrayOf(0x03, esdBody.size.toByte()) + esdBody
        return box("esds", ByteArray(4) + esd)
    }

    private fun writeU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xff).toByte()
        target[offset + 1] = ((value ushr 16) and 0xff).toByte()
        target[offset + 2] = ((value ushr 8) and 0xff).toByte()
        target[offset + 3] = (value and 0xff).toByte()
    }
}
