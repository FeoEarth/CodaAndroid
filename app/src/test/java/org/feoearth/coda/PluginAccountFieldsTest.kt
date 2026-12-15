// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PluginAccountFieldsTest {
    @Test fun sdkCredentialsPreserveNumbersAndOpaqueStringsWithoutFlatteningContainers() = kotlinx.coroutines.runBlocking {
        val fields = JSONObject().put("uin", 123456789012345678L).put("loginType", 2)
            .put("opaque", " 0001 ").put("junk", JSONObject()).put("nullable", JSONObject.NULL).put("flag", true)
        val expected = mapOf("uin" to "123456789012345678", "loginType" to "2", "opaque" to " 0001 ")
        val login = confirmedPluginLogin(JSONObject().put("credentials", fields), "r", "Demo") {
            assertEquals(expected, it.pluginStringMap())
            JSONObject().put("userId", "42")
        }
        val stored = login.credentials.pluginStringMap()
        assertEquals(expected + ("userid" to "42"), sessionCredentials(stored, login.profile.getString("userId")))
        assertEquals(expected, stored)
        assertEquals("explicit", sessionCredentials(stored + ("userid" to "explicit"), "42")["userid"])
        assertTrue(sessionCredentials(emptyMap(), "42").isEmpty())
    }

    @Test fun qrPollDiagnosticsSeparateWaitingAndScannedWithoutExportingPluginText() {
        val states = mapOf("waiting" to PluginOutcome.Waiting, "scanned" to PluginOutcome.Scanned,
            "confirmed" to PluginOutcome.OK, "error" to PluginOutcome.Rejected, "expired" to PluginOutcome.Expired,
            "private-value" to PluginOutcome.Pending)
        for ((status, expected) in states) {
            val reply = JSONObject().put("status", status).put("message", "private-value")
            val fields = PluginLogFields.create(null, PluginStage.Poll, scriptQrStatus(reply).outcome, "auth@1.checkLogin")
            assertEquals(expected, PluginLogFields.read(fields.json()).outcome)
            assertFalse(fields.json().toString().contains("private-value"))
        }
        assertEquals(ScriptQrStatus.Unknown, scriptQrStatus(null))
    }

    @Test fun supportsBothScriptValidationResponseShapes() {
        assertEquals(AccountValidity.Valid, scriptValidity("valid"))
        assertEquals(AccountValidity.Expired, scriptValidity(JSONObject().put("status", "invalid")))
        assertEquals(AccountValidity.Unknown, scriptValidity(JSONObject().put("code", 500)))
        assertEquals(AccountValidity.Unknown, scriptValidity(null))
    }

    @Test fun neteaseValidationUsesOnlyTheCurrentAccountsBoundRenewal() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"independent","version":"2.0.0","name":"N","coda":1,"main":"index.js",
             "permissions":["net","secrets"],"secrets":["session"],
             "sources":[{"id":"independent","name":"N","requires":["auth@1"]}]}
        """))
        val record = PluginRecord(manifest, "fixture",
            null, "local", null, true, true, mapOf("independent" to SourceMode.Enabled),
            PluginGrants(permissions = manifest.permissions), selected = mapOf("independent" to "42"))
        val original = mapOf("userid" to "42", "MUSIC_U" to "original", "__csrf" to "csrf")
        val data = PluginData(JSONObject()) {}
        fun access(r: PluginRecord = record, login: Map<String, String> = original) =
            PluginAccess(r, "independent", "42", login, data) { true }
        val active = access()
        val renewed = JSONObject().put("binding", Hashing.sha256Hex("original"))
            .put("cookies", JSONObject().put("MUSIC_U", "renewed").put("__csrf", "new").put("userid", "other"))
        data.edit("secrets") { it.put("session", renewed.toString()) }
        assertEquals(mapOf("userid" to "42", "MUSIC_U" to "renewed", "__csrf" to "new"), active.validationCredentials())
        assertEquals(original, active.credentials)
        assertEquals("renewed", access(record.copy(digest = "0".repeat(64))).validationCredentials()["MUSIC_U"])
        assertEquals(original, access(record.copy(grants = record.grants.copy(permissions = setOf("net")))).validationCredentials())
        assertEquals(original, access(record.copy(selected = emptyMap())).validationCredentials())
        val replaced = original + ("MUSIC_U" to "replacement")
        assertEquals(replaced, access(login = replaced).validationCredentials())
        active.close()
        assertThrows(PluginFailure::class.java) { active.validationCredentials() }
    }
}
