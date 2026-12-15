// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Linux host comparison of the production admission, tracing, byte counters and JSONL writer.
 * No device, debugger, Android process-exit service, UI, or network is involved. Keep test
 * worker GC, Gradle and Robolectric out of both the CPU and RSS readings by forking a JVM.
 */
class LoggerPerformanceBenchmark {
    @Test fun measureHostWriter() {
        assumeTrue(System.getProperty("coda.runBenchmarks") == "true")
        assumeTrue(File("/proc/self/status").canRead())
        val classpath = listOf(Host::class.java, CodaLogger::class.java, PlaybackTimeline::class.java, Job::class.java, Unit::class.java,
            JSONObject::class.java, android.content.Context::class.java)
            .map { File(requireNotNull(it.protectionDomain?.codeSource).location.toURI()).absolutePath }
            .distinct().joinToString(File.pathSeparator)
        val directory = Files.createTempDirectory("coda-logger-bench").toFile()
        val capture = File(directory, "results.txt")
        try {
            val process = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").absolutePath, "-Xms16m", "-Xmx128m",
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2",
                "-cp", classpath, Host::class.java.name, File(directory, "logs").absolutePath,
            ).redirectErrorStream(true).redirectOutput(capture).start()
            if (!process.waitFor(115, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            val result = capture.readText()
            assertEquals(result, 0, process.exitValue())
            assertTrue(result, result.contains("delta_cpu_pp="))
            System.getProperty("coda.benchOut")?.takeIf(String::isNotBlank)?.let { File(it).writeText(result) }
            println(result)
        } finally {
            directory.deleteRecursively()
        }
    }

    object Host {
        private data class Sample(val cpu: Double, val rssMiB: Double)
        private val ticksPerSecond by lazy {
            ProcessBuilder("getconf", "CLK_TCK").start().inputStream.bufferedReader().use { it.readLine().toLong() }
        }
        private fun cpuNs(): Long {
            // Linux /proc/[pid]/stat fields 14 and 15, after stripping the parenthesized command.
            val fields = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')
            return (fields[11].toLong() + fields[12].toLong()) * 1_000_000_000L / ticksPerSecond
        }
        private fun residentKiB(): Long = File("/proc/self/status").useLines { lines ->
            lines.first { it.startsWith("VmRSS:") }.substringAfter(':').trim().substringBefore(' ').toLong()
        }

        private fun phase(mode: LogMode, seconds: Int): Sample {
            CodaLogger.setMode(mode)
            val id = UUID.randomUUID().toString()
            System.gc()
            Thread.sleep(500)
            val diskBefore = runBlocking { CodaLogger.usage().diskBytes }
            val rss = mutableListOf<Long>()
            val cpu = cpuNs()
            val start = System.nanoTime()
            // 100 x 4 KiB reads and eight admission attempts per second, a transition every 5s.
            repeat(seconds * 100) { tick ->
                val elapsed = tick * 10L
                if (tick % 500 == 0) {
                    PlaybackPerformance.startItem(id, elapsed, repeat = true)
                    PlaybackPerformance.onPlayRequested(elapsed)
                }
                if (tick % 500 == 20) PlaybackPerformance.onAudioOutput(elapsed)
                if (CodaLogger.enabled()) PlaybackPerformance.onReadBytes(PlaybackReadPath.Network, 4096, 1)
                if (tick % 25 == 0) {
                    val root = PlaybackTimeline.traceFor(id)
                    CodaLogger.withTrace(root) {
                        CodaLogger.event(LogModule.PLAYBACK, "player.state", value = 3L)
                        CodaLogger.event(LogModule.NETWORK, "http.response", value = 206L, trace = CodaLogger.child())
                    }
                }
                if (tick % 100 == 99) rss += residentKiB()
                val target = start + (tick + 1L) * 10_000_000
                while (true) {
                    val remaining = target - System.nanoTime()
                    if (remaining <= 0L) break
                    LockSupport.parkNanos(remaining)
                }
            }
            val cpuPercent = 100.0 * (cpuNs() - cpu) / (System.nanoTime() - start)
            val rssMiB = rss.sorted()[rss.size / 2] / 1024.0
            Thread.sleep(650)
            val usage = runBlocking { CodaLogger.usage() }
            val delta = usage.diskBytes - diskBefore
            check(if (mode == LogMode.OFF) delta == 0L else delta > 0L)
            check(usage.dropped == 0L)
            System.out.printf(Locale.ROOT, "%s duration_s=%d cpu_pct=%.3f rss_mib=%.3f jsonl_bytes=%d%n",
                mode, seconds, cpuPercent, rssMiB, delta)
            return Sample(cpuPercent, rssMiB)
        }

        @JvmStatic fun main(args: Array<String>) {
            CodaLogger.initializeStorage(File(args.single()), LogConfig(mode = LogMode.OFF))
            phase(LogMode.OFF, 3)
            phase(LogMode.STANDARD, 3)
            val off = mutableListOf<Sample>()
            val standard = mutableListOf<Sample>()
            // Counterbalance time-dependent effects after warming up both paths.
            for (mode in listOf(LogMode.OFF, LogMode.STANDARD, LogMode.STANDARD, LogMode.OFF)) {
                (if (mode == LogMode.OFF) off else standard).add(phase(mode, 15))
            }
            System.out.printf(Locale.ROOT, "delta_cpu_pp=%.3f delta_rss_mib=%.3f%n",
                standard.map { it.cpu }.average() - off.map { it.cpu }.average(),
                standard.map { it.rssMiB }.average() - off.map { it.rssMiB }.average())
        }
    }
}
