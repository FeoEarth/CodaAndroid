// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import com.whl.quickjs.wrapper.QuickJSContext
import com.whl.quickjs.wrapper.QuickJSException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal fun captureProbeException(
    block: () -> Unit,
    onFailure: (Exception) -> Unit,
): Exception? = try {
    block()
    null
} catch (error: Exception) {
    onFailure(error)
    error
}

/**
 * Throwaway check of the shared runtime. It does not register a source and
 * does not touch playback. Each phase has its own clock so a hang names the
 * step instead of collapsing into one timeout.
 */
internal object LxRuntimeProbe {
    private const val PHASE_MS = 8_000L
    private val minimal = """
        lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
    """.trimIndent()
    private val asyncScript = """
        lx.on(lx.EVENT_NAMES.request, function () {
          return new Promise(function (resolve, reject) {
            lx.request('https://example.com/probe', function (err) {
              setTimeout(function () {
                if (err) resolve('https://audio.example.com/async.mp3')
                else reject(new Error('network callback missing'))
              }, 0)
            })
          })
        })
        lx.send(lx.EVENT_NAMES.inited, { sources: { wy: { type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } } })
    """.trimIndent()

    fun nativeReport(prelude: ByteArray): String {
        val lines = StringBuilder()
        lines.append("Coda LX runtime\n")
        lines.append("sdk=").append(sdkInt()).append('\n')
        lines.append("quickjs=").append(QUICKJS_WRAPPER_VERSION).append(" upstream=").append(QUICKJS_VERSION).append('\n')
        lines.phase("engine-init") {
            LxEngine.ensure()
            "ok ${LxEngine.version}"
        }
        lines.phase("context-standard") {
            withContext { cx ->
                val value = cx.evaluate("1+2", "probe.js")
                val added = cx.evaluate("({}+[1])", "probe-add.js")
                "ok value=$value add=$added"
            }
        }
        lines.phase("language") {
            withContext { cx ->
                cx.evaluate("(async () => 7)()", "async.js")
                val modern = cx.evaluate("const v = null; const x = {a:1}; (v ?? 3) + (x?.a ?? 0) + ('' ?? 1)", "modern.js")
                val caught = cx.evaluate("let n = 0; try { throw 1 } catch {} n = 1n; n", "catch.js")
                val proxy = cx.evaluate("new Proxy({a:1}, { get: (t, k) => t[k] }).a", "proxy.js")
                "ok async modern=$modern bigint=$caught proxy=$proxy"
            }
        }
        lines.phase("compile-host") {
            withContext { cx ->
                cx.evaluate(prelude, "lx-host.js")
                val present = cx.evaluate("typeof __coda_setup__ === 'function'", "setup.js")
                "ok setup=$present bytes=${prelude.size} sha256=${Hashing.sha256Hex(prelude)}"
            }
        }
        lines.phase("interrupt") {
            withContext { cx ->
                cx.setExecutionDeadline(System.nanoTime() + 300_000_000)
                try {
                    cx.evaluate("while (true) {}", "loop.js")
                    "fail loop-finished"
                } catch (error: QuickJSException) {
                    "ok interrupted"
                }
            }
        }
        lines.phase("microtasks") {
            withContext { cx ->
                try {
                    cx.evaluate("function loop(){ return Promise.resolve().then(loop) } loop()", "jobs.js")
                    "fail jobs-finished"
                } catch (error: QuickJSException) {
                    "ok microtask-limit"
                }
            }
        }
        lines.phase("memory-limit") {
            val cx = QuickJSContext.create()
            try {
                cx.setMemoryLimit(1024 * 1024)
                try {
                    cx.evaluate("new Uint8Array(32 * 1024 * 1024)", "memory.js")
                    "fail allocation-finished used=${cx.memoryUsedSize}"
                } catch (error: QuickJSException) {
                    "ok used=${cx.memoryUsedSize}"
                }
            } finally {
                cx.destroy()
            }
        }
        return lines.toString()
    }

    @Suppress("DEPRECATION") // Thread.threadId() is unavailable on our minimum Android version.
    private fun StringBuilder.phase(name: String, block: () -> String) {
        val startedNs = System.nanoTime()
        val startedMs = System.currentTimeMillis()
        var detail = ""
        val failure = captureProbeException(
            block = { detail = block() },
            onFailure = { LxStacks.capture("probe:$name") },
        )
        append("phase=").append(name)
        append(" thread=").append(Thread.currentThread().id)
        append(" version=").append(LxEngine.version)
        append(" startMs=").append(startedMs)
        append(" endMs=").append(System.currentTimeMillis())
        append(" elapsedMs=").append((System.nanoTime() - startedNs) / 1_000_000)
        if (failure == null) {
            append(" result=").append(detail.replace('\n', ' '))
            append('\n')
        } else {
            append(" result=fail\n")
            append(describe(failure))
            if (!endsWith("\n")) append('\n')
        }
    }

    fun report(pool: LxRuntimePool): String {
        if (!CodaLogger.enabled()) return "运行时诊断已关闭"
        val generation = CodaLogger.generation
        fun active() = generation == CodaLogger.generation && CodaLogger.enabled()
        val lines = StringBuilder()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PHASE_MS)
        try {
            pool.Session().use { session ->
                session.useLink(deadline) {
                    val result = tracedTurn(it, "probe", "", byteArrayOf(), deadline)
                    if (active()) appendWorkerResults(lines, result)
                }
            }
        } catch (failure: Exception) {
            if (!active()) return "运行时诊断已停止"
            lines.append("phase=isolated-service result=fail\n").append(describe(failure))
            return finish(lines)
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("host-class") {
            val type = LxScriptHost::class.java
            "ok ${type.name}"
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("host-instance") {
            LxScriptHost(pool, label = "probe-ctor").use { host ->
                "ok class=${host.javaClass.name}"
            }
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("http-class") {
            val type = LxScriptHttp::class.java
            "ok ${type.name}"
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("http-call") {
            var approved = false
            val response = LxScriptHttp.exchange(
                JSONObject().put("url", "https://example.com/probe"),
                "probe",
                authorize = { throw CustomSourceApprovalRequired("https://example.com") },
                beginCall = { _, _ -> },
                endCall = {},
                track = { _, _ -> },
                deadlineNs = { System.nanoTime() + TimeUnit.SECONDS.toNanos(5) },
                label = "probe-http",
                onApproval = { approved = true },
            )
            val error = response.optString("error")
            if (!approved || !error.contains("请先授权")) "fail authorization" else "ok 请先授权"
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("minimal-script") {
            LxScriptHost(pool, label = "probe-minimal", initBudgetMs = PHASE_MS).use { host ->
                val loaded = host.load(minimal, JSONObject())
                val quality = loaded.capabilities["wy"]?.joinToString(",").orEmpty()
                if (loaded.failure != null || quality != "128k") "fail initialization"
                else "ok capabilities=128k touched=${loaded.touchedHost}"
            }
        }
        if (!active()) return "运行时诊断已停止"
        lines.phase("promise-timer-network") {
            LxScriptHost(pool, authorize = { throw java.io.IOException("denied") }, label = "probe-async", initBudgetMs = PHASE_MS, callBudgetMs = PHASE_MS).use { host ->
                val loaded = host.load(asyncScript, JSONObject())
                if (loaded.failure != null) return@use "fail initialization"
                val url = host.musicUrl("wy", "128k", JSONObject())
                if (url == "https://audio.example.com/async.mp3") "ok url-verified" else "fail invalid-response"
            }
        }
        if (!active()) return "运行时诊断已停止"
        if (LxStacks.last.isNotEmpty()) {
            lines.append("stacks\n")
            lines.append(LxStacks.last)
            lines.append('\n')
        }
        return finish(lines)
    }

    private fun finish(lines: StringBuilder): String {
        lines.append(LxTrace.section())
        lines.append(PlaybackPerformance.section())
        return lines.toString()
    }

    fun describe(error: Throwable): String = buildString {
        append(LogEntry.describe(error))
        error.suppressed.take(2).forEach { append(" suppressed=").append(LogEntry.type(it)) }
    }

    // The isolated peer is untrusted. Accept only known phases, a bounded duration and
    // a binary result; never copy arbitrary worker text into a report or the clipboard.
    private fun appendWorkerResults(out: StringBuilder, response: ByteArray) {
        val phases = listOf("engine-init", "context-standard", "language", "compile-host",
            "interrupt", "microtasks", "memory-limit")
        if (response.size > 8192) throw LxDisconnected()
        val rows = String(response, Charsets.UTF_8).lines()
        out.append("Coda LX runtime\nsdk=").append(sdkInt()).append(" ").append(LxEngine.version).append('\n')
        for (phase in phases) {
            val line = rows.singleOrNull { it.startsWith("phase=$phase ") } ?: throw LxDisconnected()
            val ms = line.substringAfter(" elapsedMs=", "").substringBefore(' ').toLongOrNull()
                ?.takeIf { it in 0..PHASE_MS } ?: throw LxDisconnected()
            val success = line.contains(" result=ok")
            out.append("phase=").append(phase).append(" elapsedMs=").append(ms)
                .append(if (success) " result=ok" else " result=fail")
            if (phase == "interrupt" && success) out.append(" interrupted")
            out.append('\n')
        }
    }

    private fun withContext(block: (QuickJSContext) -> String): String {
        val context = QuickJSContext.create()
        context.setMemoryLimit(8 * 1024 * 1024)
        try {
            return block(context)
        } finally {
            context.destroy()
        }
    }

    private fun sdkInt(): String = try {
        android.os.Build.VERSION.SDK_INT.toString()
    } catch (_: Exception) {
        "jvm"
    }
}
