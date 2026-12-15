// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Optional host measurements. No timing thresholds from a particular CPU in the normal suite. */
@androidx.annotation.OptIn(UnstableApi::class)
class AutoMixPerformanceBenchmark {
    @Test fun stereoOverlap() {
        assumeTrue(System.getProperty("coda.runBenchmarks") == "true")
        // Android's compile classpath does not include the host JDK management modules.
        // Measure the cost of reading the host counters separately from the PCM loop.
        val bean = Class.forName("java.lang.management.ManagementFactory")
            .getMethod("getThreadMXBean").invoke(null)
        val type = Class.forName("com.sun.management.ThreadMXBean")
        assumeTrue(type.isInstance(bean))
        assumeTrue(type.getMethod("isThreadCpuTimeEnabled").invoke(bean) == true)
        assumeTrue(type.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val cpuTime = type.getMethod("getCurrentThreadCpuTime")
        val heapBytes = type.getMethod("getCurrentThreadAllocatedBytes")
        fun cpuNs() = cpuTime.invoke(bean) as Long
        fun allocatedBytes() = heapBytes.invoke(bean) as Long
        val overhead = LongArray(51) {
            val heap = allocatedBytes()
            cpuNs()
            cpuNs()
            allocatedBytes() - heap
        }.sorted()[25]
        fun run(rate: Int, encoding: Int): String {
            val bytes = pcmBytes(encoding)
            val buffer = ByteBuffer.allocateDirect(2048 * bytes).order(ByteOrder.nativeOrder())
            repeat(2048) {
                val x = .6 * sin(2 * PI * (it / 2) * 220 / rate)
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> buffer.putShort((32767 * x).toInt().toShort())
                    C.ENCODING_PCM_24BIT -> {
                        val v = (8388607 * x).toInt()
                        buffer.put(v.toByte()).put((v shr 8).toByte()).put((v shr 16).toByte())
                    }
                    else -> buffer.putFloat(x.toFloat())
                }
            }
            buffer.flip()
            val deck = arrayOf(MixDsp(), MixDsp())
            val frames = arrayOf(MixFrame(.62, 1.0, -2.0, -21.0, -6.0, -12.0),
                MixFrame(.78, 1.0, -2.0, -18.0, -3.0, -1.0))
            val blocks = rate * 30 / 1024
            val cpu = LongArray(5)
            val allocated = LongArray(5)
            var checksum = 0L
            for (pass in -2..4) {
                val heap = allocatedBytes()
                val start = cpuNs()
                repeat(blocks) { n ->
                    for (i in deck.indices)
                        checksum += deck[i].process(buffer, rate, 2, frames[i], encoding).getInt(n % 1024)
                }
                if (pass < 0) continue
                cpu[pass] = cpuNs() - start
                allocated[pass] = allocatedBytes() - heap
            }
            assertTrue(checksum != 0L)
            val seconds = blocks * 1024.0 / rate
            return "rate=$rate bits=${bytes * 8} seconds=$seconds cpuMs=${cpu.sorted()[2] / 1e6} " +
                "heapBytes=${allocated.sorted()[2]} counterBytes=$overhead checksum=$checksum"
        }
        val output = buildList {
            add(run(44100, C.ENCODING_PCM_16BIT))
            add(run(96000, C.ENCODING_PCM_24BIT))
            add(run(192000, C.ENCODING_PCM_FLOAT))
            // Optional 44.1 kHz stereo f32le fixtures decoded externally from the pinned archive.
            System.getenv("CODA_AUTOMIX_FIXTURES")?.let { directory ->
                for (file in File(directory).listFiles().orEmpty().sortedBy { it.name }) {
                    if (file.extension != "raw" || file.length() !in 8..8_000_000L) continue
                    val pump = MixLevels(44100, true)
                    pump.consume(ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN), 2, C.ENCODING_PCM_FLOAT)
                    val result = pump.finish()
                    add("${file.name} LUFS=${result.lufs} peak=${result.peak}")
                }
            }
        }.joinToString("\n")
        println(output)
        System.getProperty("coda.benchOut")?.takeIf(String::isNotBlank)?.let { File(it).writeText(output) }
    }
}
