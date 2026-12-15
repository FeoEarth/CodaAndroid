// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PluginStabilityTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun publishedRecommendationsCanRejectHttpSuccessAndThenRecover() {
        val path = System.getenv("CODA_ARCHIVE_CATALOG")
        assumeNotNull(path)
        val catalog = File(path!!)
        val entry = JSONObject(catalog.readText()).getJSONArray("plugins").objects().single { it.getString("id") == "qishui" }
        val archive = File(catalog.parentFile, "plugins/qishui.codaplugin")
        assertEquals(entry.getString("sha256"), Hashing.sha256Hex(archive.readBytes()))
        val packages = PluginPackages(tmp.root)
        val staged = archive.inputStream().use { (packages.inspect(it, archive.name) as PluginImport.Bundle).staged }
        CodaRuntimeTest().Fixture(packages.promote(staged, null)).use { app ->
            app.activate()
            fun read() = app.invoke("getRecommendedCollections", 30, capability = "recommendations@1")
            app.response = """{"status_code":12345,"msg":"private"}"""
            val refusal = assertThrows(PluginFailure::class.java) { read() }
            assertEquals("rejected", refusal.code)
            assertEquals(200, refusal.responseStatus)
            val fields = PluginLogFields.create(app.manifest, PluginStage.Home, PluginOutcome.Rejected,
                "recommendations@1.getRecommendedCollections", refusal)
            assertEquals(200, fields.http)
            assertEquals("12***", PluginLogFields.read(fields.json()).maskedBusinessCode)
            assertFalse(fields.json().toString().contains("12345"))
            assertFalse(fields.summary().contains("private"))
            app.response = """{"inner_block":[]}"""
            assertEquals(0, (read() as JSONArray).length())
            assertEquals(2, app.requests.get())
        }
    }

    @Test fun abandonedPageCleanupDoesNotKillTheNextQuickJsInvocation() {
        val dir = tmp.newFolder()
        dir.resolve("plugin.json").writeText("""{"coda":1,"id":"demo","name":"demo","main":"index.js","version":"1.0",
            "sources":[{"id":"demo","name":"Demo","requires":["search@1"]}]}""")
        dir.resolve("index.js").writeText("""
            module.exports.activate = coda => {
              coda.sources.register({id:'demo',capabilities:{'search@1':{
                async run() {
                  const page = await coda.ui.openPage({url:'https://auth.example.org/'});
                  page.close();
                  page.close();
                  await new Promise(done => setTimeout(done, 40));
                  return 'saved';
                },
                async next() { return 'live'; }
              }}});
            };
        """.trimIndent())
        val closes = AtomicInteger()
        CodaRuntimeTest().Fixture(dir).use { app ->
            app.page = { args ->
                if (args.getString(0) == "open") "private" else {
                    check(args.getString(0) == "close")
                    closes.incrementAndGet()
                    throw PluginFailure("cancelled", "closed")
                }
            }
            app.activate()
            assertEquals("saved", app.invoke("run"))
            assertEquals("live", app.invoke("next"))
            assertEquals(1, closes.get())
        }
    }

    @Test fun serviceAndPackageEvidenceIsTypedAndRedacted() {
        val event = PluginNetworkEvent("demo", "op", "签名服务", null, 401, null, 12, null, null,
            serviceId = "example", serviceError = "signer-token-required", serviceTokenPresent = false)
        val failure = PluginLogFields.create(null, PluginStage.Transfer, event.outcome, network = event)
        assertEquals(false, PluginLogFields.read(failure.json()).serviceTokenPresent)
        assertEquals(PluginOutcome.Failed, failure.outcome)
        val ok = event.copy(status = 200, serviceError = null, replay = TransportFault.HandshakeClosed)
        assertEquals(PluginOutcome.Recovered, ok.outcome)
        assertEquals(PluginOutcome.Cancelled, ok.copy(exception = "CancellationException").outcome)
        val pkg = PackageReadFailure("package-hash", "sensitive", status = 200, pluginId = "demo", pluginVersion = "1.2")
        val fields = PluginLogFields.create(null, PluginStage.Read, PluginOutcome.Failed, error = pkg)
        assertEquals("package-hash", fields.code)
        assertEquals(200, fields.http)
        assertEquals("demo", fields.id)
        assertFalse(fields.summary().contains("sensitive"))
        val unsafe = fields.json().put("serviceTokenPresent", "sensitive").put("maskedBusinessCode", "123456")
        assertNull(PluginLogFields.read(unsafe).serviceTokenPresent)
        assertNull(PluginLogFields.read(unsafe).maskedBusinessCode)
        val injected = PluginFailure("rejected", "private", JSONObject().put("status", 200).put("code", 123456))
        val auth = PluginLogFields.create(null, PluginStage.Submit, PluginOutcome.Rejected, "auth@1.smsLogin", injected)
        assertNull(auth.http)
        assertNull(auth.maskedBusinessCode)
        assertNull(auth.businessCode)
    }
}
