// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class WebSessionTest {
    private val original = NetworkSettings.current
    private val callback = "http://127.0.0.1:5588/login"
    private val origin = "https://accounts.spotify.com"
    private val hosts = setOf("accounts.spotify.com", "open.spotify.com")
    private val grants = PluginGrants(setOf("net", "ui.web"), hosts)

    @After fun restore() = NetworkSettings.update(original)

    private fun policy(state: String = "opaque", redirect: String = callback): PluginWebPolicy {
        val options = JSONObject().put("url", "$origin/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("state", state).addQueryParameter("response_type", "code")
            .addQueryParameter("redirect_uri", redirect).build().toString())
            .put("finish", JSONObject().put("urlPrefix", "$callback?"))
        return PluginWebPolicy(hosts, options, grants = grants)
    }

    @Test fun loopbackIsOneSessionCompletionEvenUnderStrictPolicyAndNeverAnHttpPermission() {
        NetworkSettings.update(NetworkOptions(http = HttpPolicy.Strict))
        val web = policy()
        val success = "$callback?code=one%2Btwo&state=opaque"
        assertTrue(web.callback.complete(success))
        assertThrows(PluginFailure::class.java) { web.callback.complete(success) }
        assertThrows(PluginFailure::class.java) { policy("other").callback.complete(success) }
        assertTrue(policy().callback.complete("$callback?error=access_denied&state=opaque"))
        assertThrows(PluginFailure::class.java) { web.url(success) }
        assertEquals(callback, web.login?.browserTarget.toString())
        assertTrue(NetworkRequests.pending(grants).value.isEmpty())
    }

    @Test fun rejectsAmbiguousOrForeignCallbackAndConflictingDeclarations() {
        val web = policy()
        val suffix = "?code=x&state=opaque"
        for (bad in listOf("https://127.0.0.1:5588/login", "http://localhost:5588/login",
            "http://127.0.0.1:5589/login", "http://127.0.0.1:05588/login",
            "http://127.0.0.1.evil.org:5588/login", "http://x@127.0.0.1:5588/login",
            "http://127.0.0.1:5588/log%69n", "$callback/../login", "$callback/", "${callback}more")) {
            assertFalse(web.callback.complete(bad + suffix))
        }
        val path = webRedirect(web.initial, "$callback/../login$suffix")
        assertFalse(web.callback.declared(path))
        for (bad in listOf("", "?code=x", "?state=opaque", "$suffix&st%61te=opaque", "$suffix&code=y",
            "$suffix&error=access_denied", "$suffix#state=other", "?state=opaque&code=")) {
            assertThrows(PluginFailure::class.java) { policy().callback.complete(callback + bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { policy(redirect = "$callback/other") }
    }

    private val target = "$origin/login?signature=A%2BB%20C~&k=1&k=2".toHttpUrl()
    @Test fun sandboxDoesNotSendCookiesToAnotherOriginOrChange307Bodies() {
        val upload = "opaque".toRequestBody()
        val request = Request.Builder().url(target).post(upload).header("Cookie", "session=private").build()
        for (status in listOf(307, 308)) {
            val next = request.followInOrigin("$origin/next".toHttpUrl(), status)
            assertEquals("POST", next.method)
            assertSame(upload, next.body)
            assertNull(next.header("Cookie"))
            assertThrows(IllegalArgumentException::class.java) {
                request.followInOrigin("https://open.spotify.com/login".toHttpUrl(), status)
            }
        }
        assertNull(request.followInOrigin(target, 303).body)
    }

    @Test fun pageGrantsUseExactOriginsAndRequireSeparateCleartextCredentialConsent() {
        val address = "http://[2606:4700:4700::1111]:8787"
        val api = "https://1.1.1.1:8443"
        val options = JSONObject().put("url", address).put("fetchHosts", JSONArray().put(api))
        fun page(consent: Boolean): PluginPagePolicy {
            val rules = listOf(AddressGrant.allow(address.toHttpUrl()).copy(credentials = consent),
                AddressGrant.allow(api.toHttpUrl())).associateBy { it.origin }
            return PluginPagePolicy(hosts, emptyList(), options, grants.copy(addresses = rules))
        }
        NetworkSettings.update(NetworkOptions())
        assertThrows(PluginFailure::class.java) { page(false) }
        val allowed = page(true)
        val input = JSONObject().put("url", "$api/auth").put("method", "POST")
        assertEquals(address, allowed.request(input, "test").header("Origin"))
        assertThrows(PluginFailure::class.java) { allowed.request(input.put("url", "https://1.1.1.1/auth"), "test") }
        NetworkSettings.update(NetworkOptions(http = HttpPolicy.Strict))
        assertThrows(PluginFailure::class.java) { page(true) }
    }
}
