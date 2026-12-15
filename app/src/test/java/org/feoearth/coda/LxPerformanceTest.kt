// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureNanoTime

class LxPerformanceTest {
    @Test fun loadAndResolve() {
        assumeTrue(System.getProperty("coda.runBenchmarks") == "true")
        val prelude = File("src/main/assets/lx-host.js").readText()
        val script = """
            lx.on(lx.EVENT_NAMES.request, ({info}) => Promise.resolve('https://cdn.example/' + info.musicInfo.id))
            lx.send(lx.EVENT_NAMES.inited, {sources: {wy: {type:'music', actions:['musicUrl'], qualitys:['128k']}}})
        """.trimIndent()
        val info = JSONObject().put("id", "123")
        fun resolve(host: LxScriptHost) = check(host.musicUrl("wy", "128k", info) == "https://cdn.example/123")
        fun first() = LxScriptHost(prelude).use { host ->
            check(host.load(script, JSONObject().put("rawScript", script)).failure == null)
            resolve(host)
        }
        val os = Class.forName("java.lang.management.ManagementFactory").getMethod("getOperatingSystemMXBean").invoke(null)
        val getCpu = Class.forName("com.sun.management.OperatingSystemMXBean").getMethod("getProcessCpuTime")
        fun cpuNs() = getCpu.invoke(os) as Long
        val lines = mutableListOf<String>()
        fun bench(name: String, count: Int, action: () -> Unit) {
            repeat(count / 5) { action() }
            val cpu = cpuNs()
            val times = List(count) { measureNanoTime { action() } / 1000 }.sorted()
            lines += "$name n=$count medianUs=${times[count / 2]} p95Us=${times[count * 95 / 100]} cpuUs=${(cpuNs() - cpu) / count / 1000}"
        }
        bench("init+url", 80, ::first)
        LxScriptHost(prelude).use { host ->
            host.load(script, JSONObject().put("rawScript", script))
            bench("reused-url", 800) { resolve(host) }
        }
        val result = lines.joinToString("\n")
        println(result)
        System.getProperty("coda.benchOut").takeIf { !it.isNullOrBlank() }?.let { File(it + ".lx.txt").writeText(result) }
    }
}
