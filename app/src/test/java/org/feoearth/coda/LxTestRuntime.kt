// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/** JVM-only transport. Exercises the production worker, turn codec and owner
 * thread contract. The Android APK contains no in-process fallback. */
internal class LxTestLink(prelude: ByteArray) : LxLink {
    private val owner = Executors.newSingleThreadExecutor { task -> scriptThread(task, "lx-test-owner") }
    private val worker = LxWorker(prelude)
    @Volatile override var alive = true
        private set

    override fun execute(operation: String, metadata: String, payload: ByteArray, deadlineNs: Long): ByteArray {
        val result = CompletableFuture<ByteArray>()
        owner.execute {
            try {
                result.complete(worker.execute(operation, metadata, payload, deadlineNs))
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }
        return result.before(deadlineNs)
    }

    override fun close() {
        if (!alive) return
        alive = false
        worker.interrupt()
        owner.execute { worker.close() }
        owner.shutdown()
    }
}

internal fun testLxPool(prelude: String = File("src/main/assets/lx-host.js").readText()): LxRuntimePool {
    val bytes = prelude.toByteArray()
    return LxRuntimePool { LxTestLink(bytes) }
}

internal fun LxScriptHost(
    prelude: String,
    authorize: (URI) -> Unit = {},
    beginCall: (URI, okhttp3.Call) -> Unit = { _, _ -> },
    endCall: (okhttp3.Call) -> Unit = {},
    label: String = "",
    initBudgetMs: Long = LxBudget.INIT_MS,
    httpClient: okhttp3.OkHttpClient = lxScriptClient,
) = LxScriptHost(testLxPool(prelude), authorize, beginCall, endCall, label, initBudgetMs, httpClient = httpClient)

/** One-shot compatibility entry used by existing playback tests. */
internal class LxRuntime(
    private val prelude: String,
    private val script: String,
    private val source: String,
    private val info: JSONObject,
    private val beginCall: (URI, okhttp3.Call) -> Unit = { _, _ -> },
    private val endCall: (okhttp3.Call) -> Unit = {},
    @Suppress("unused") private val cacheKey: String? = null,
) {
    fun resolve(requested: AudioQuality = AudioQuality.Standard, exact: Boolean = false): URI? {
        val host = LxScriptHost(prelude, beginCall = beginCall, endCall = endCall)
        host.use {
            val loaded = runCatching { host.load(script, JSONObject()) }.getOrNull() ?: return null
            val declared = loaded.capabilities[source].orEmpty()
            if (loaded.capabilities.isNotEmpty() && source !in loaded.capabilities) return null
            val token = CustomSourceScript.selectToken(requested, declared, exact) ?: return null
            val address = runCatching { host.musicUrl(source, token, info) }.getOrNull() ?: return null
            return runCatching { lxHttpsUrl(address) }.getOrNull()
        }
    }
}
