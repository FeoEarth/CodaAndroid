// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

// Read pinned spans in place. No HTTP upstream, cache copy or decoded PCM file.
internal class MixBytes(private val length: Long, private val spans: List<Pair<Long, File>>) :
    MediaDataSource() {
    private var current: RandomAccessFile? = null
    private var base = -1L

    override fun getSize() = length

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= length) return -1
        val span = spans.last { it.first <= position }
        if (base != span.first) {
            current?.close()
            current = RandomAccessFile(span.second, "r")
            base = span.first
        }
        val file = requireNotNull(current)
        file.seek(position - base)
        return file.read(buffer, offset, min(size.toLong(), length - position).toInt())
    }

    @Synchronized
    override fun close() {
        current?.close()
    }
}

internal data class MixRead(
    val reason: MixReason? = null,
    val analysis: MixAnalysis? = null,
    val identity: String? = null,
    val hit: Boolean = false,
    val attempted: Boolean = analysis != null || reason == MixReason.Decoder,
    val costMs: Long = 0,
)

private class UnsupportedPcm : IOException()

@UnstableApi
internal class MixDecoder(
    private val context: Context,
    private val cache: StreamingAudioCache,
    private val resources: PlaybackResourceResolver,
    private val online: Boolean,
) {
    private val model = BeatNet(context.assets)
    // Eight Float planes at 50 Hz and two boxed time grids. Bound by bytes even for long sets.
    private val recent = object : android.util.LruCache<String, MixAnalysis>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: MixAnalysis): Int =
            value.energy.size * 32 + (value.beats.size + value.downbeats.size) * 32 + 512
    }
    private val power = context.getSystemService(android.os.PowerManager::class.java)
    private val small = context.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true
    val updates get() = cache.mixUpdates

    fun canGrow(item: MediaItem) = item.track()?.localUri != null || binding(item)?.let {
        it.audio.url.scheme in setOf("file", "content") || it.cacheKey != null && cache.isEnabled()
    } == true

    fun constrained(): Boolean = small || power?.isPowerSaveMode == true ||
        android.os.Build.VERSION.SDK_INT >= 29 && (power?.currentThermalStatus ?: 0) >= android.os.PowerManager.THERMAL_STATUS_MODERATE

    fun binding(item: MediaItem): ResolvedPlayback? = resources.lookup(item.playbackResourceId())

    fun identity(item: MediaItem): String? {
        item.track()?.localUri?.let { return it }
        val bound = binding(item) ?: return null
        return bound.cacheKey ?: bound.audio.url.toASCIIString()
    }

    fun protection(item: MediaItem): MixReason? {
        val audio = binding(item)?.audio
        return when {
            item.mediaMetadata.extras?.getBoolean(PREVIEW_KEY) == true || audio?.preview == true -> MixReason.Preview
            audio?.quality == AudioQuality.Spatial || (audio?.specification?.channels ?: 0) > 2 -> MixReason.Output
            else -> null
        }
    }

    fun buffered(item: MediaItem): Long {
        if (item.track()?.localUri != null) return Long.MAX_VALUE
        val bound = binding(item) ?: return 0L
        if (bound.audio.url.scheme in setOf("file", "content")) return Long.MAX_VALUE
        val key = bound.cacheKey ?: return 0L
        return if (cache.isCompletelyCached(key)) Long.MAX_VALUE else cache.prefixBytes(key)
    }

    fun read(item: MediaItem, incoming: Boolean = false): MixRead {
        val start = System.nanoTime()
        return try {
            inspect(item, incoming)
        } catch (e: InterruptedException) {
            throw e
        } catch (_: UnsupportedPcm) {
            MixRead(MixReason.Format, attempted = true)
        } catch (_: Exception) {
            MixRead(MixReason.Decoder)
        }.copy(costMs = (System.nanoTime() - start) / 1_000_000)
    }

    private fun inspect(item: MediaItem, incoming: Boolean): MixRead {
        val track = item.track() ?: return MixRead(MixReason.Identity)
        protection(item)?.let { return MixRead(it) }
        val resolved = binding(item)
        if (resolved != null) {
            try { resources.validate(resolved) } catch (_: IOException) { return MixRead(MixReason.Identity) }
        }
        val part = track.localInfo
        val startUs = (part?.startMs ?: 0L) * 1000
        val endUs = part?.endMs?.times(1000)
        fun decode(
            identity: String, revision: String, partial: Boolean = false,
            open: (MediaExtractor) -> Unit,
        ): MixRead {
            val key = Hashing.sha256Hex("${track.id}|${track.duration}|$revision|${part?.revision}|$startUs|$endUs")
            recent.get(key)?.let { return MixRead(analysis = it, identity = identity, hit = true) }
            val extractor = MediaExtractor()
            val result = try {
                open(extractor)
                analyze(extractor, startUs, endUs, partial)
            } finally {
                extractor.release()
            } ?: return MixRead(if (partial) MixReason.Partial else MixReason.Decoder, attempted = true)
            if (Thread.interrupted()) throw InterruptedException()
            if (resolved != null && identity(item) != identity) return MixRead(MixReason.Identity)
            if (result.duration < 4) return MixRead(if (partial) MixReason.Partial else MixReason.Short, attempted = true)
            if (!result.excerpt) recent.put(key, result)
            return MixRead(analysis = result, identity = identity)
        }
        val file = track.localUri ?: resolved?.audio?.url?.takeIf { it.scheme in setOf("file", "content") }?.toASCIIString()
        if (file != null) {
            val uri = file.toUri()
            if (uri.scheme != "file" && uri.scheme != "content") return MixRead(MixReason.Format)
            val revision = if (uri.scheme == "file") {
                val source = File(uri.path ?: return MixRead(MixReason.Identity))
                "$file|${source.length()}|${source.lastModified()}"
            } else file
            return decode(file, revision) { it.setDataSource(context, uri, null) }
        }
        val key = resolved?.cacheKey ?: return MixRead(MixReason.Data)
        val pin = cache.acquirePin(key) ?: return MixRead(MixReason.Identity)
        return try {
            val partial = !cache.isCompletelyCached(key)
            if (partial && !online) return MixRead(MixReason.Offline)
            if (partial && !incoming) return MixRead(MixReason.Partial)
            val bytes = cache.analysisBytes(key, resolved) ?: return MixRead(MixReason.Partial)
            bytes.use { decode(key, key, partial) { it.setDataSource(bytes) } }
        } finally {
            cache.releasePin(pin)
        }
    }

    private fun analyze(
        ex: MediaExtractor, startUs: Long, clipEndUs: Long?, partial: Boolean,
    ): MixAnalysis? {
        val index =
            (0 until ex.trackCount).firstOrNull {
                ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw UnsupportedPcm()
        ex.selectTrack(index)
        if (startUs > 0) ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val format = ex.getTrackFormat(index)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) !in 1..2) throw UnsupportedPcm()
        val rateHint = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val cap = if (partial) 96L else 3600L
        val endUs = minOf(clipEndUs ?: Long.MAX_VALUE, startUs + cap * 1_000_000)
        fun finish(pump: BeatNetInput?): MixAnalysis? {
            if (Thread.interrupted()) throw InterruptedException()
            val result = pump?.finish(partial) ?: return null
            return if (!partial && result.duration >= cap - .1) null else result
        }
        // WAV/PCM is already decoded. Some OEMs expose a raw extractor but no raw codec.
        if (mime == "audio/raw") {
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val encoding = if (android.os.Build.VERSION.SDK_INT >= 24 && format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                mixEncoding(format.getInteger(MediaFormat.KEY_PCM_ENCODING)) else AudioFormat.ENCODING_PCM_16BIT
            val stride = channels * pcmBytes(encoding)
            if (stride == 0 || rateHint !in 8000..384000) throw UnsupportedPcm()
            val pump = BeatNetInput(rateHint, model)
            val block = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder())
            var frames = 0L
            while (frames < cap * rateHint) {
                if (Thread.interrupted()) throw InterruptedException()
                val time = ex.sampleTime
                if (time >= endUs) break
                block.clear()
                val size = ex.readSampleData(block, 0)
                if (size <= 0) break
                val count = size / stride
                val first = mixFrameBoundary(startUs, time, rateHint, count)
                val last = mixFrameBoundary(endUs, time, rateHint, count)
                if (last > first) {
                    block.limit(last * stride)
                    block.position(first * stride)
                    pump.consume(block, channels, encoding)
                    frames += last - first
                }
                if (!ex.advance()) break
            }
            return if (frames == 0L) null else finish(pump)
        }
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            var inputDone = false
            var pump: BeatNetInput? = null
            val info = MediaCodec.BufferInfo()
            var idle = 0
            var decoded = 0L
            while (idle < 500) {
                if (Thread.interrupted()) throw InterruptedException()
                if (!inputDone) {
                    val slot = codec.dequeueInputBuffer(2000)
                    if (slot >= 0) {
                        val n = if (ex.sampleTime >= endUs) -1 else ex.readSampleData(requireNotNull(codec.getInputBuffer(slot)), 0)
                        inputDone = n < 0
                        codec.queueInputBuffer(
                            slot,
                            0,
                            max(n, 0),
                            max(0L, ex.sampleTime),
                            if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0,
                        )
                        if (!inputDone) ex.advance()
                    }
                }
                val slot = codec.dequeueOutputBuffer(info, 2000)
                if (slot < 0) {
                    idle++
                    continue
                }
                idle = 0
                if (info.size > 0) {
                    val output = codec.getOutputFormat(slot)
                    val channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val rate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (
                        channels !in 1..2 ||
                            rate !in 8000..384000 ||
                            info.presentationTimeUs - startUs > cap * 1_000_000
                    )
                        return null
                    val encoding = if (android.os.Build.VERSION.SDK_INT >= 24 && output.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        mixEncoding(output.getInteger(MediaFormat.KEY_PCM_ENCODING)) else AudioFormat.ENCODING_PCM_16BIT
                    val frameBytes = pcmBytes(encoding) * channels
                    if (frameBytes == 0) throw UnsupportedPcm()
                    val frames = info.size / frameBytes
                    val first = mixFrameBoundary(startUs, info.presentationTimeUs, rate, frames)
                    val last = mixFrameBoundary(endUs, info.presentationTimeUs, rate, frames)
                    if (last <= first) {
                        codec.releaseOutputBuffer(slot, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return finish(pump)
                        continue
                    }
                    decoded += last - first
                    if (decoded > cap * rate) return null
                    if (pump == null) pump = BeatNetInput(rate, model)
                    if (pump.rate != rate) return null
                    val data =
                        requireNotNull(codec.getOutputBuffer(slot)).order(ByteOrder.nativeOrder())
                    data.limit(info.offset + last * frameBytes)
                    data.position(info.offset + first * frameBytes)
                    pump.consume(data, channels, encoding)
                }
                codec.releaseOutputBuffer(slot, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                    return finish(pump)
            }
            return null
        } finally {
            codec.release()
        }
    }
}

internal fun mixFrameBoundary(boundaryUs: Long, ptsUs: Long, rate: Int, frames: Int): Int =
    (((boundaryUs - ptsUs).coerceAtLeast(0) * rate + 999_999) / 1_000_000).coerceAtMost(frames.toLong()).toInt()
