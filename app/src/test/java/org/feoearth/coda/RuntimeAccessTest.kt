// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

internal fun <T> decideRuntimeRead(origin: String, choice: AccessChoice, read: (RuntimeOperation) -> T): T = runBlocking {
    val prompts = AccessPrompts().apply { foreground(true) }
    val task = async(Dispatchers.IO) { read(RuntimeOperation(prompts)) }
    try {
        val prompt = withTimeout(3000) { prompts.current.filterNotNull().first() }
        assertEquals(origin, prompt.origin)
        prompts.answer(prompt, choice)
        task.await()
    } finally {
        prompts.foreground(false)
    }
}

class RuntimeAccessTest {
    private val origin = "https://new.example.org:8443"

    @Test fun concurrentReadsShareTheDecisionAndCannotExtendItToAnotherOrigin() = runBlocking {
        val prompts = AccessPrompts().apply { foreground(true) }
        val action = RuntimeOperation(prompts)
        try {
            val jobs = List(8) { async(Dispatchers.IO) { action.ask("plugin", "Sample", origin) } }
            val prompt = withTimeout(3000) { prompts.current.filterNotNull().first() }
            prompts.answer(prompt, AccessChoice.Once)
            jobs.forEach { assertEquals(AccessChoice.Once, it.await()) }
            assertEquals(AccessChoice.Dismiss, action.ask("plugin", "Sample", "https://another.example.org"))
            assertNull(prompts.current.value)
        } finally {
            prompts.foreground(false)
        }
        assertEquals(AccessChoice.Dismiss, RuntimeOperation(prompts).ask("plugin", "Sample", origin))
    }

    @Test fun onceContinuesOnlyTheWaitingReadAndNeverReplaysAWritableRequest() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"independent","version":"1.0.0","name":"Sample","coda":1,"main":"index.js",
             "permissions":["net"],"hosts":["api.example.org"],
             "sources":[{"id":"other","name":"Sample","requires":["search@1"]}]}
        """))
        val record = PluginRecord(manifest, "approved", null, "local", null, true, true,
            mapOf("other" to SourceMode.Enabled), PluginHub.defaults(manifest))
        val access = PluginAccess(record, "other", null, emptyMap(), PluginData(JSONObject()) {}) { true }
        val calls = AtomicInteger()
        val network = PluginNetwork(access) { _, _, check ->
            OkHttpClient.Builder().addInterceptor {
                check()
                calls.incrementAndGet()
                Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                    .message("OK").code(200).body("OK".toResponseBody()).build()
            }.build()
        }
        fun invoke(verb: String) = network.call("net.fetch", JSONArray().put(JSONObject()
            .put("method", verb).put("url", "$origin/path?token=private"))) { _, _ -> }
        decideRuntimeRead(origin, AccessChoice.Once) { action ->
            RuntimeAccess.scoped(action) {
                assertEquals(200, (invoke("GET") as JSONObject).getInt("status"))
                assertEquals("permission-denied", assertThrows(PluginFailure::class.java) { invoke("POST") }.code)
            }
            assertEquals("permission-denied", assertThrows(PluginFailure::class.java) { invoke("GET") }.code)
        }
        assertEquals(1, calls.get())
        decideRuntimeRead(origin, AccessChoice.Once) { action ->
            RuntimeAccess.scoped(action) {
                assertEquals(200, (invoke("POST") as JSONObject).getInt("status"))
                assertEquals("permission-denied", assertThrows(PluginFailure::class.java) { invoke("POST") }.code)
            }
        }
        assertEquals(2, calls.get())
        assertNull(access.grants.addresses[origin])
    }

    @Test fun onlyMissingPublicRightsCanBeOfferedAndHttpRefusalIsNarrow() {
        val url = "http://api.example.org/read".toHttpUrl()
        val existing = AddressGrant(url.originKey(), audio = false)
        val proposal = requireNotNull(runtimeAddress(url, existing, true, false))
        assertEquals(existing.copy(cleartext = true), proposal)
        assertEquals(existing.copy(cleartext = false), proposal.refusedRuntimeAccess(existing))
        assertNull(runtimeAddress(url, existing.copy(cleartext = false), true, false))
        assertNull(runtimeAddress(url, existing, true, false, NetworkOptions(http = HttpPolicy.Strict)))
        assertNull(runtimeAddress(url, AddressGrant.deny(url.originKey()), false, false))
        assertNull(runtimeAddress("http://192.168.1.42".toHttpUrl(), null, false, false))
        assertNull(runtimeAddress("https://router.lan".toHttpUrl(), null, false, false))
    }
}
