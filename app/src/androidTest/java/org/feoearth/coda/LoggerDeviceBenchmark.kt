// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.LockSupport

/** Opt-in. Run on a dedicated test installation, outside any active playback session. */
class LoggerDeviceBenchmark {
    private data class Sample(val cpu: Double, val rss: Double)

    @Test fun standardOverhead() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("codaBenchmark") == "true")
        CodaLogger.awaitReady()
        val previous = CodaLogger.config.value.mode
        assumeTrue(previous != LogMode.DETAILED)
        try {
            phase(LogMode.OFF, 5)
            phase(LogMode.STANDARD, 5)
            val a = phase(LogMode.OFF, 30)
            val b = phase(LogMode.STANDARD, 30)
            val c = phase(LogMode.STANDARD, 30)
            val d = phase(LogMode.OFF, 30)
            val cpu = ((b.cpu + c.cpu) - (a.cpu + d.cpu)) / 2.0
            val rss = ((b.rss + c.rss) - (a.rss + d.rss)) / 2.0
            report("delta_cpu_pp=$cpu delta_rss_mib=$rss")
            assertTrue("CPU delta $cpu pp", cpu < 1.0)
            assertTrue("RSS delta $rss MiB", rss <= 5.0)
        } finally {
            CodaLogger.setMode(previous)
            CodaLogger.usage() // Wait for queued preference changes to finish.
        }
    }

    private fun report(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("stream", "$message\n") })
    }

    private suspend fun phase(mode: LogMode, seconds: Int): Sample {
        CodaLogger.setMode(mode)
        val id = UUID.randomUUID().toString()
        Thread.sleep(800)
        val disk = CodaLogger.usage().diskBytes
        val samples = LongArray(seconds)
        val cpuStart = Process.getElapsedCpuTime()
        val start = SystemClock.elapsedRealtimeNanos()
        repeat(seconds * 100) { tick ->
            val elapsed = tick * 10L
            if (tick % 500 == 0) {
                PlaybackPerformance.startItem(id, elapsed, repeat = true)
                PlaybackPerformance.onPlayRequested(elapsed)
            }
            if (tick % 500 == 20) PlaybackPerformance.onAudioOutput(elapsed)
            if (CodaLogger.enabled()) PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 4096, 1)
            if (tick % 25 == 0) CodaLogger.withTrace(PlaybackTimeline.traceFor(id)) {
                CodaLogger.event(LogModule.PLAYBACK, "player.state", value = 3)
                CodaLogger.event(LogModule.NETWORK, "http.response", value = 206, trace = CodaLogger.child())
            }
            if (tick % 100 == 99) samples[tick / 100] = File("/proc/self/status").useLines { lines ->
                lines.first { it.startsWith("VmRSS:") }.substringAfter(':').trim().substringBefore(' ').toLong()
            }
            val until = start + (tick + 1L) * 10_000_000L
            while (true) {
                val remaining = until - SystemClock.elapsedRealtimeNanos()
                if (remaining <= 0) break
                LockSupport.parkNanos(remaining)
            }
        }
        val cpu = 100_000_000.0 * (Process.getElapsedCpuTime() - cpuStart) / (SystemClock.elapsedRealtimeNanos() - start)
        samples.sort()
        val rss = samples[seconds / 2] / 1024.0
        Thread.sleep(800)
        val written = CodaLogger.usage().diskBytes - disk
        report("$mode duration_s=$seconds cpu_pct=$cpu rss_mib=$rss jsonl_bytes=$written")
        assertTrue("Unexpected log growth $written", if (mode == LogMode.OFF) written == 0L else written > 0L)
        return Sample(cpu, rss)
    }
}
