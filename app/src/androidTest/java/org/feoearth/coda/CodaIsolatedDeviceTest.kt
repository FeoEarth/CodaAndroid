// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Exercises the installed isolated service and actual Binder pipes, without network access. */
class CodaIsolatedDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val manifest = JSONObject("""{"coda":1,"name":"test","id":"test","version":"1","main":"index.js",
        "sources":[{"id":"test","name":"test","requires":["search@1"]}]}""")

    @Test fun largeFramesAsyncStopAndFreshGeneration() {
        val runtime = CodaRuntime(context)
        val directory = File(context.cacheDir, "plugin-test-" + UUID.randomUUID())
        val payload = "🔊\u0000音乐".repeat(16384)
        val waiting = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val bridge = object : CodaBridge {
            override val deviceId = "fixture"
            override fun changed(source: String) = Unit
            override fun cancel() = Unit
            override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? {
                if (method == "storage.get") return payload
                require(method == "net.fetch")
                if (args.getJSONObject(0).getString("url").endsWith("wait")) {
                    waiting.countDown()
                    try { CountDownLatch(1).await(10, TimeUnit.SECONDS) } finally { cancelled.countDown() }
                }
                return JSONObject().put("status", 200).put("body", args.getString(1))
            }
        }
        fun start(key: String) = runtime.activate(key, manifest, directory, bridge)
        fun run(key: String, action: String) = runtime.invoke(key, "test", "search@1", action, JSONArray().put(payload))
        try {
            assertTrue(directory.mkdir())
            directory.resolve("index.js").writeText("""
                exports.activate = coda => coda.sources.register({id:'test',capabilities:{'search@1':{
                  async echo(text){
                    if(coda.storage.get('k')!==text) throw new Error('sync');
                    const response=await coda.net.fetch('https://test.invalid/echo',{body:text});
                    return response.text();
                  },
                  async wait(){await coda.net.fetch('https://test.invalid/wait')}
                }}});
                /*${"x".repeat(128 * 1024)}*/
            """.trimIndent())
            start("first")
            assertEquals(payload, run("first", "echo"))
            val task = FutureTask { runCatching { run("first", "wait") }.exceptionOrNull() }
            Thread(task).start()
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            runtime.stop("first")
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(task.get(5, TimeUnit.SECONDS) is PluginFailure)
            assertFalse(runtime.running("first"))
            start("second")
            assertEquals(payload, run("second", "echo"))
        } finally {
            runtime.stop("first")
            runtime.stop("second")
            directory.deleteRecursively()
        }
    }
}
