// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PluginLoginProtocolTest {
    @Test fun onlyCompleteLoginMethodsAreOffered() {
        fun methods(vararg names: String) = pluginLoginMethods { it in names }
        assertTrue(methods("createQr", "smsLogin", "cancelLogin").isEmpty())
        assertEquals(listOf(PluginLoginMethod.Web), methods("webLogin", "sendSmsCode"))
        assertEquals(PluginLoginMethod.entries, methods("createQr", "checkLogin", "webLogin", "sendSmsCode", "smsLogin"))
    }

    @Test fun booleanPropertiesCannotImpersonateRegisteredMethods() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"demo","name":"Demo","coda":1,"main":"index.js","version":"1.0",
             "sources":[{"id":"demo","name":"Demo","requires":["auth@1"]}]}
        """))
        val bridge = object : CodaBridge {
            override val deviceId = "fixture"
            override fun call(method: String, args: JSONArray, progress: (Long, Long) -> Unit): Any? = null
            override fun changed(source: String) {}
        }
        val calls = CodaCalls(manifest, bridge, { _, _ -> error("unexpected dispatch") }) {}
        val registration = JSONObject("""
            {"capabilities":{"auth@1":{"values":{"webLogin":true,"smsLogin":true,"qrChannels":[]},
              "members":["sendSmsCode","createQr","checkLogin"]}}}
        """)
        calls.request("sources.register", 0, CodaWire.args("demo", registration))
        val auth = requireNotNull(calls.registration("demo")).getJSONObject("auth@1")
        assertEquals(listOf(PluginLoginMethod.QR), pluginLoginMethods { auth.optBoolean(it) })
        assertNotNull(auth.optJSONArray("qrChannels"))
    }

    @Test fun normalizesMainlandPrefixesAndRetainsInternationalNumbers() {
        for (raw in listOf("138 0000 0000", "+86 138-0000-0000", "008613800000000", "8613800000000")) {
            val phone = loginPhone("86", raw)
            assertEquals("13800000000", phone)
            assertTrue(validLoginPhone("86", phone))
        }
        for (invalid in listOf("12345", "23800000000", "138000000001"))
            assertFalse(validLoginPhone("86", invalid))
        assertEquals("2025550100", loginPhone("1", "+1 202-555-0100"))
        assertTrue(validLoginPhone("1", "2025550100"))
    }

    @Test fun onlyFormCallsHaveTenMinutes() {
        for (member in listOf("webLogin", "sendSmsCode", "smsLogin"))
            assertEquals(600_000L, CodaCalls.authTimeoutMillis(member))
        assertEquals(300_000L, CodaCalls.authTimeoutMillis("createQr"))
        assertEquals(300_000L, CodaCalls.authTimeoutMillis("checkLogin"))
        for (member in listOf("validate", "restoreSession", "getMembership", "cancelLogin", "getProfile"))
            assertEquals(20_000L, CodaCalls.authTimeoutMillis(member))
    }

    @Test fun onlySmsDispatchAcceptsVoidAndBoundsTheCooldown() {
        for (response in listOf(null, JSONObject.NULL, JSONObject()))
            assertEquals(60, loginResponse("sendSmsCode", response).smsResendSeconds())
        for (member in listOf("smsLogin", "webLogin", "createQr", "checkLogin"))
            assertThrows(PluginFailure::class.java) { loginResponse(member, null) }
        for ((seconds, expected) in listOf(-5 to 1, 45 to 45, 9999 to 600))
            assertEquals(expected, JSONObject().put("resendSeconds", seconds).smsResendSeconds())
    }
}
