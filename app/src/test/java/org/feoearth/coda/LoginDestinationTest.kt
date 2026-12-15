// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LoginDestinationTest {
    private fun options(redirect: String) = JSONObject().put("url", "https://accounts.example.org/authorize"
        .toHttpUrl().newBuilder().addQueryParameter("response_type", "code").addQueryParameter("state", "nonce")
        .addQueryParameter("redirect_uri", redirect).build().toString())
        .put("finish", JSONObject().put("urlPrefix", redirect))

    @Test fun actualReturnChannelDeterminesWhetherToLeaveTheApp() {
        val input = options("http://127.0.0.1:5588/login")
        val flow = LoginDestination(input)
        assertEquals(input.getString("url"), flow.raw)
        assertEquals(LoginRoute.CustomTab, loginRoute(flow.browserTarget, true, true, false))
        assertEquals(LoginRoute.SystemBrowser, loginRoute(flow.browserTarget, false, false, false))
        for (address in listOf("coda://oauth/finish", "https://identity.example.org/done")) {
            val target = LoginDestination(options(address)).browserTarget
            assertEquals(LoginRoute.AuthTab, loginRoute(target, true, true, true))
            assertEquals(LoginRoute.Native, loginRoute(target, true, false, false))
            assertEquals(LoginRoute.CustomTab, loginRoute(target, true, false, true))
        }
        assertNull(LoginDestination(input.put("userAgent", "explicit")).browserTarget)
        assertThrows(PluginFailure::class.java) { LoginDestination(input.put("url", "https://a.com@b.org/")) }
    }

    @Test fun challengeAndCookieResultsNeverExposeTheRestOfTheProfile() {
        val finish = JSONObject().put("cookie", "requested")
        val input = JSONObject().put("url", "https://id.example.org/login").put("finish", finish)
        val policy = PluginWebPolicy(setOf("id.example.org"), input)
        assertNull(policy.login?.browserTarget)
        val rows = policy.loginCookies(listOf("other=private", "requested=x; Domain=evil.example.org",
            "requested=secret; Domain=example.org", "requested=right; Secure; Path=/", "requested=duplicate"))
        assertEquals(1, rows.length())
        assertEquals("right", rows.getJSONObject(0).getString("value"))
        val challenge = PluginWebPolicy(setOf("id.example.org"), input.put("finish", JSONObject().put("button", "OK")))
        assertTrue(challenge.confirmButton)
        assertEquals(0, challenge.loginCookies(listOf("requested=secret")).length())
    }
}
