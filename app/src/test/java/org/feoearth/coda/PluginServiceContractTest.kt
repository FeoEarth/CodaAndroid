// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

/** Exercise the production host bridge through the last OkHttp request, without sending credentials. */
class PluginServiceContractTest {
    @get:Rule val folder = TemporaryFolder()
    private val endpoint = "https://gate.example.org/tenant/custom"
    private val preferred = "https://signer.lingchuanbio.com/sign"
    private val captured = mutableListOf<Request>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        captured.add(request)
        val response = if (request.url.toString() in setOf(endpoint, preferred))
            """{"ok":true,"x-helios":"abc","x-medusa":"def","signature":"sign","debug":"ignored"}"""
        else """{"result_groups":[],"has_more":false}"""
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response.toResponseBody()).build()
    }.build()

    private fun network(record: PluginRecord, credentials: Map<String, String> = emptyMap()): PluginNetwork {
        val source = record.manifest.sources.first().id
        val access = PluginAccess(record, source, record.active(source), credentials, PluginData(JSONObject()) {}) { true }
        return PluginNetwork(access) { _, _, check -> check(); client }
    }

    @Test fun publishedSignerUsesOnlyTheReviewedCredentialAndStopsRetryingAnUnchanged401() {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        assumeTrue(path != null)
        val catalog = File(requireNotNull(path))
        val row = JSONObject(catalog.readText()).getJSONArray("plugins").objects().single { it.getString("id") == "qishui" }
        val archive = File(catalog.parentFile, "plugins/qishui.codaplugin")
        assertEquals(row.getString("sha256"), Hashing.sha256Hex(archive.readBytes()))
        val packages = PluginPackages(folder.root)
        val staged = archive.inputStream().use { (packages.inspect(it, archive.name) as PluginImport.Bundle).staged }
        val directory = packages.promote(staged, null)
        val manifest = packages.verify("qishui", staged.digest, null)
        val spec = manifest.services.single()
        var record = PluginRecord(manifest, staged.digest, null, "local", null, true, true,
            mapOf(spec.source to SourceMode.Enabled), PluginHub.defaults(manifest))
        fun configure(raw: String?) {
            val next = record.reviewService(spec, preferred, raw, false, true, emptySet())
            record = record.copy(services = mapOf(spec.id to next), revision = record.revision + 1)
        }
        val attempts = mutableListOf<Boolean>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals(preferred, request.url.toString())
            val auth = request.header("Authorization")
            assertTrue(auth == null || auth == "Bearer invalid-fixture")
            attempts += auth != null
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(401).message("fixture")
                .body("".toResponseBody()).build()
        }.build()
        fun rejected(code: String) {
            val access = PluginAccess(record, spec.source, null, emptyMap(), PluginData(JSONObject()) {}) { true }
            val host = PluginNetwork(access) { _, _, check -> check(); transport }
            try {
                CodaRuntimeTest().Fixture(directory).use { script ->
                    script.production = host
                    val traces = mutableListOf<PluginRequestTrace>()
                    script.route = { method, args ->
                        val trace = PluginRequestTrace("qishui", "search@1.searchSongs")
                        traces += trace
                        host.call(method, args, trace) { _, _ -> } as JSONObject
                    }
                    script.activate()
                    repeat(2) { index ->
                        assertEquals(code, assertThrows(PluginFailure::class.java) {
                            script.invoke("searchSongs", "fixture$index", 1, 0)
                        }.code)
                    }
                    val tokenPresent = if (code == "signer-config") null else code == "signer-token-rejected"
                    assertEquals(listOf(tokenPresent, tokenPresent), traces.map { it.serviceTokenPresent })
                    assertNull(traces.last().status)
                }
            } finally { access.close() }
        }
        rejected("signer-config")
        assertTrue(attempts.isEmpty())
        configure(null)
        rejected("signer-token-required")
        assertEquals(listOf(false), attempts)
        configure("Bearer invalid-fixture")
        rejected("signer-token-rejected")
        assertThrows(IllegalArgumentException::class.java) { configure("invalid-fixture") }
        configure(null)
        rejected("signer-token-rejected")
        assertEquals(listOf(false, true), attempts)

        configure("bearer  rotated-fixture")
        val restored = decodePluginRecord(record.encodeRecord(), packages::verify)
        val host = network(restored)
        try {
            CodaRuntimeTest().Fixture(directory).use { script ->
                script.production = host
                script.route = { method, args -> host.call(method, args) { _, _ -> } as JSONObject }
                script.activate()
                script.invoke("searchSongs", "fixture", 1, 0)
                assertEquals(2, captured.size)
                assertTrue(captured.first().header("Authorization") == "Bearer rotated-fixture")
                assertNull(captured.last().header("Authorization"))
            }
        } finally { host.access.close() }
    }

    @Test fun originalSignerRunsAnonymousAndAuthenticatedSearchWithoutLeakingTransportHeaders() {
        val root = System.getenv("CODA_PLUGINS_DIR")
        assumeTrue(root != null)
        val dir = File(root!!, "qishui")
        val stage = PluginArchive.inspect(dir, CODA_PLUGIN_HOST_VERSION, "local", null)
        val m = stage.manifest
        val spec = m.services.single()
        assertEquals("sodam@1", spec.protocol)
        val catalog = SigningRecommendations(JSONArray(File("src/main/res/raw/signing_recommendations.json").readText()))
        assertEquals(preferred, catalog[spec])
        assertEquals(preferred, catalog[spec.copy(source = "new-source", preset = endpoint)])
        assertNull(catalog[spec.copy(protocol = "http-signature@1")])
        assertNull(catalog[spec.copy(target = spec.target.newBuilder().port(8443).build())])
        assertNull(catalog[spec.copy(target = spec.target.newBuilder().host("api.example.org").build())])
        val binding = ServiceBinding(spec, stage.digest, requireNotNull(catalog[spec]), null, anonymous = true)
        val record = PluginRecord(m, stage.digest, null, "local", null, true, true,
            mapOf(spec.source to SourceMode.Enabled), PluginHub.defaults(m), mapOf(spec.id to binding))
        assertFalse(spec.route.host in record.grants.hosts)
        val credentials = mapOf("userid" to "123", "sessionid" to "fixture")
        for (mode in listOf("anonymous", "denied", "account")) {
            captured.clear()
            val loggedIn = mode != "anonymous"
            val snapshot = if (loggedIn) record.copy(selected = mapOf(spec.source to "123"),
                logins = listOf(PluginLogin(spec.source, "123", "test", null, PluginSecret(JSONObject(credentials).toString()))),
                services = mapOf(spec.id to binding.copy(endpoint = endpoint, token = PluginSecret("host-only"),
                    accounts = if (mode == "account") setOf("123") else emptySet()))) else record
            val host = network(snapshot, if (loggedIn) credentials else emptyMap())
            CodaRuntimeTest().Fixture(dir).use { script ->
                var original: ByteArray? = null
                script.production = host
                script.route = { method, args ->
                    if (args.getJSONObject(0).getString("url") == spec.route.toString())
                        original = Base64.getDecoder().decode(args.getString(1))
                    host.call(method, args) { _, _ -> } as JSONObject
                }
                script.activate()
                if (loggedIn) script.invoke("restoreSession", JSONObject(credentials), capability = "auth@1")
                fun search() = script.invoke("searchSongs", "音乐 🎧", 5, 0) as JSONObject
                if (mode == "denied") {
                    assertThrows(PluginFailure::class.java) { search() }
                    assertTrue(captured.isEmpty())
                } else {
                    assertEquals(0, search().getJSONArray("items").length())
                    assertEquals(2, captured.size)
                    val (outbound, platform) = captured
                    assertEquals(if (loggedIn) endpoint else preferred, outbound.url.toString())
                    assertEquals(if (loggedIn) "Bearer host-only" else null, outbound.header("Authorization"))
                    assertNull(outbound.header("Cookie"))
                    val body = Buffer().also(outbound.body!!::writeTo).readByteArray()
                    assertArrayEquals(original, body)
                    assertEquals(loggedIn, JSONObject(body.decodeToString()).getJSONObject("headers").has("Cookie"))
                    assertEquals(spec.target.host, platform.url.host)
                    assertNull(platform.header("Authorization"))
                    assertEquals("abc", platform.header("x-helios"))
                }
            }
            host.access.close()
        }
    }

    private fun document() = JSONObject("""
        {"coda":1,"id":"atlas","version":"8.9.0","name":"Atlas","main":"test.js","permissions":["net"],
         "hosts":["*.example.org"],"sources":[{"id":"radio","name":"R","requires":["search@1"]}],
         "android":{"services":[{"id":"first","protocol":"http-signature@1","source":"radio",
           "route":"https://origin.example.org/sign","target":"https://api.example.org/search"},
           {"id":"second","protocol":"http-signature@1","source":"radio",
           "route":"https://origin.example.org/second","target":"https://api.example.org/radio"}]}}
    """)

    @Test fun independentSignerCannotEscapeSourcePathConsentOrRedirectPolicy() {
        val m = PluginManifest.parse(document())
        val spec = m.services.first()
        val config = ServiceBinding(spec, "bytes", endpoint, null, true)
        val record = PluginRecord(m, "bytes", null, "local", null, true, true,
            mapOf("radio" to SourceMode.Enabled), PluginHub.defaults(m), mapOf(spec.id to config))
        val host = network(decodePluginRecord(record.encodeRecord()))
        val payload = """{"url":"https://api.example.org/search?q=music","method":"GET","body":"","headers":{},"ts_ms":1721234567890}"""
        fun call(text: String, route: String = spec.route.toString(), verb: String = "POST"): JSONObject {
            val options = JSONObject().put("url", route).put("method", verb).put("cookies", false)
                .put("redirect", "manual").put("headers", JSONObject().put("Content-Type", "application/json"))
            val args = JSONArray().put(options).put(Base64.getEncoder().encodeToString(text.toByteArray()))
            return host.call("net.fetch", args) { _, _ -> } as JSONObject
        }
        val encoded = call(payload).getString("body")
        assertEquals("""{"signature":"sign"}""", Base64.getDecoder().decode(encoded).decodeToString())
        assertEquals(endpoint, captured.single().url.toString())
        for (changed in listOf(payload.replace("search", "admin"), payload.replace("q=", "token="),
                payload.replace("{}", """{"Cookie":"session=unbound"}"""), payload.replace("GET", "POST"),
                payload.replace("GET", """GET","method":"GET"""), payload + "{}")) {
            assertThrows(PluginFailure::class.java) { call(changed) }
        }
        for (route in listOf("https://origin.example.org:443/sign", "https://origin.example.org/sign?other=1",
                "https://origin.example.org/%73ign", "https://origin.example.org/second")) {
            assertThrows(PluginFailure::class.java) { call(payload, route) }
        }
        assertThrows(PluginFailure::class.java) { call(payload, verb = "PUT") }
        assertEquals(1, captured.size)
        assertThrows(PluginFailure::class.java) {
            network(record.copy(grants = record.grants.copy(hosts = emptySet()))).access.apply {
                PluginNetworkPolicy.url(spec.target.toString(), ::allowsHost, hosts)
            }
        }
    }

    @Test fun undeclaredTargetDuplicateRouteOrUnknownProtocolFailsAtIntake() {
        for ((key, value) in listOf("id" to "second", "source" to "other", "target" to "https://unknown.example/path",
                "route" to "https://origin.example.org/second", "protocol" to "unknown@2",
                "endpoint" to "https://127.0.0.1/sign", "endpoint" to "https://user:secret@abc.example.org/")) {
            val doc = document()
            doc.getJSONObject("android").getJSONArray("services").getJSONObject(0).put(key, value)
            assertThrows(IllegalArgumentException::class.java) { PluginManifest.parse(doc) }
        }
    }
}
