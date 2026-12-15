// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginWebPolicyTest {
    private val hosts = setOf("auth.example.org", "*.verify.example.org")
    private fun options() = JSONObject().put("url", "https://auth.example.org/start")
        .put("finish", JSONObject().put("urlPrefix", JSONArray().put("https://auth.example.org/done"))
            .put("cookie", "ready"))

    @Test fun onlyApprovedHttpsHostsCanFinishOrNavigate() {
        val policy = PluginWebPolicy(hosts, options())
        assertTrue(policy.reached(policy.url("https://auth.example.org/done?result=success")))
        assertFalse(policy.reached(policy.initial))
        assertEquals(setOf("ready"), policy.finishCookies)
        assertEquals("c.verify.example.org", policy.url("https://c.verify.example.org/").host)
        for (url in listOf("https://auth.example.org.evil/done", "http://auth.example.org/",
            "https://auth.example.org@evil.example.org/", "file:///sdcard/secret", "content://data/",
            "https://127.0.0.1/")) {
            assertThrows(PluginFailure::class.java) { policy.url(url) }
            assertThrows(PluginFailure::class.java) { PluginWebPolicy(hosts, options().put("url", url)) }
        }
    }

    @Test fun manualChallengeCannotShortCircuitOAuthOrCookieChecks() {
        val callback = "https://secure.verify.example.org/return"
        val finish = JSONObject().put("button", "我已完成")
        val options = options().put("finish", finish)
        assertTrue(PluginWebPolicy(hosts, options).confirmButton)
        assertEquals("我已完成", LoginDestination(options).confirmationLabel)
        finish.put("urlPrefix", callback)
        val policy = PluginWebPolicy(hosts, options)
        assertFalse(policy.confirmButton)
        assertTrue(policy.reached(policy.url("$callback?code=opaque&state=opaque")))
        assertFalse(policy.reached(policy.initial))
        finish.put("urlPrefix", "https://verify.example.org.evil/return")
        assertThrows(PluginFailure::class.java) { PluginWebPolicy(hosts, options) }
        finish.remove("urlPrefix")
        finish.put("cookie", "ready")
        assertFalse(PluginWebPolicy(hosts, options).confirmButton)
    }

    @Test fun interactiveLoginRequiresSeparateConsentAndAnEmptyLoginSession() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"coda":1,"id":"test","name":"Test","main":"index.js","version":"2.0.0",
            "permissions":["net","ui.web"],"hosts":["auth.example.org"],
            "sources":[{"id":"test","name":"Test","requires":["auth@1"]}]}
        """))
        fun access(allow: Boolean, account: String? = null): PluginAccess {
            val grants = PluginGrants(permissions = manifest.permissions, hosts = manifest.hosts, loginPage = allow)
            val record = PluginRecord(manifest, "digest", null, "local", null, true, true,
                mapOf("test" to SourceMode.Enabled), grants)
            return PluginAccess(record, "test", account, emptyMap(), PluginData(JSONObject()) {}) { true }
        }
        assertThrows(PluginFailure::class.java) { access(false).requireLoginPage() }
        assertThrows(PluginFailure::class.java) { access(true, "A").requireLoginPage() }
        val temporary = access(true)
        temporary.requireLoginPage()
        temporary.close()
        assertThrows(PluginFailure::class.java) { temporary.requireLoginPage() }
    }

    @Test fun loginPagesUseOnlyDeclaredHttpsOriginsAndNeverForwardTransportCredentials() {
        val options = JSONObject().put("url", "https://auth.example.org/")
            .put("fetchHosts", JSONArray().put("one.verify.example.org"))
        val page = PluginPagePolicy(hosts, emptyList(), options)
        val request = JSONObject().put("method", "POST").put("body", "a=one")
            .put("headers", JSONObject().put("X-Trace", "trace").put("Cookie", "stolen=1")
                .put("Authorization", "test").put("Host", "localhost"))
        val built = page.request(request.put("url", "https://one.verify.example.org/verify"), "browser")
        assertEquals("POST", built.method)
        assertEquals("trace", built.header("X-Trace"))
        assertEquals("https://auth.example.org", built.header("Origin"))
        assertTrue(listOf("Host", "Cookie", "Authorization").all { built.header(it) == null })
        for (bad in listOf("http://one.verify.example.org/", "https://two.verify.example.org/",
                "https://one.verify.example.org:444/", "https://127.0.0.1/", "file:///secret")) {
            assertThrows(PluginFailure::class.java) { page.request(request.put("url", bad), "browser") }
        }
        for (host in listOf("*.verify.example.org", "auth.example.org@other.com", "other.example.org", "127.0.0.1")) {
            assertThrows(Exception::class.java) {
                PluginPagePolicy(hosts, emptyList(), options.put("fetchHosts", JSONArray().put(host)))
            }
        }
    }

    @Test fun cookieSeedsAreScopedAndNeverPermitAttributeInjection() {
        fun withSeed(domain: String, value: String) = options().put("cookies", JSONArray().put(
            JSONObject().put("domain", domain).put("name", "test").put("value", value)))
        assertTrue(PluginWebPolicy(hosts, withSeed("auth.example.org", "x")).seeds.single().second.secure)
        assertThrows(PluginFailure::class.java) { PluginWebPolicy(hosts, withSeed("other.example.org", "x")) }
        assertThrows(IllegalArgumentException::class.java) {
            PluginWebPolicy(hosts, withSeed("auth.example.org", "x; Domain=example.org"))
        }
    }
}
