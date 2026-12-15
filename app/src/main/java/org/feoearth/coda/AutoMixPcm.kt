// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.media.AudioFormat
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@androidx.annotation.OptIn(UnstableApi::class)
internal fun mixEncoding(encoding: Int): Int = when (encoding) {
    // MediaCodec reports android.media.AudioFormat values. Media3 uses its own constants.
    AudioFormat.ENCODING_PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
    AudioFormat.ENCODING_PCM_32BIT -> C.ENCODING_PCM_32BIT
    else -> encoding
}

internal fun MixLevels.consume(data: ByteBuffer, channels: Int, encoding: Int) {
    val stride = pcmBytes(encoding) * channels
    require(stride > 0)
    while (data.remaining() >= stride) {
        val l = readPcm(data, encoding).toDouble()
        val r = if (channels == 2) readPcm(data, encoding).toDouble() else l
        feed((l + r) * .5, (l - r) * .5)
    }
}

/**
 * One short, contiguous excerpt from the current audio sink. Only copy newly consumed bytes
 * on the renderer thread. Overflow invalidates the excerpt rather than joining unrelated beats.
 */
internal class MixPcmTap {
    private class Block {
        val bytes = ByteArray(32768)
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
        var rate = 0
        var channels = 0
        var encoding = 0
    }
    private val free = Channel<Block>(8).apply { repeat(8) { trySend(Block()) } }
    private val ready = Channel<Block>(8)
    @Volatile private var stopped = false

    fun offer(data: ByteBuffer, start: Int, end: Int, rate: Int, channels: Int, encoding: Int) {
        if (stopped || end <= start) return
        val stride = pcmBytes(encoding) * channels
        if (channels !in 1..2 || rate !in 8000..384000 || stride <= 0 || (end - start) % stride != 0) {
            stop()
            return
        }
        val old = data.position()
        try {
            data.position(start)
            while (data.position() < end) {
                val block = free.tryReceive().getOrNull() ?: return stop()
                val n = minOf(block.bytes.size / stride * stride, end - data.position())
                data.get(block.bytes, 0, n)
                block.view.clear()
                block.view.limit(n)
                block.rate = rate
                block.channels = channels
                block.encoding = encoding
                if (!ready.trySend(block).isSuccess) return
            }
        } finally {
            data.position(old)
        }
    }

    fun stop() {
        stopped = true
        ready.close()
    }

    suspend fun analyze(seconds: Int): Loudness? {
        var pump: MixLevels? = null
        var rate = 0
        var channels = 0
        var samples = 0
        try {
            for (block in ready) {
                currentCoroutineContext().ensureActive()
                if (pump == null) {
                    rate = block.rate
                    channels = block.channels
                    pump = MixLevels(rate, channels == 2)
                }
                if (rate != block.rate || channels != block.channels) return null
                samples += block.view.remaining() / (pcmBytes(block.encoding) * channels)
                pump.consume(block.view, channels, block.encoding)
                free.trySend(block)
                if (samples >= seconds * rate) break
            }
            return if (samples > 0 && samples >= 4 * rate)
                pump?.finish() else null
        } finally {
            stop()
        }
    }
}
