// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.InvalidKeyException

class LoginFeedbackTest {
    private val privateText = "https://private.invalid/path?state=hidden&code=654321"

    @Test fun dnsEvidenceDistinguishesExchangeFromAccountVerificationAndCannotOverrideARefusal() {
        for (exchange in listOf(false, true)) {
            val failure = PluginFailure("network", privateText, codeExchange = exchange,
                transport = TransportFault.DnsLookup, verifyingProfile = !exchange)
            val issue = loginIssue(failure)
            assertEquals(if (exchange) LoginReason.ExchangeDns else LoginReason.ProfileDns, issue.reason)
            assertEquals(SettingsPage.NetworkStatus, issue.help)
            assertEquals("dns", issue.errorCode)
            assertFalse(issue.message.orEmpty().contains("private"))
            val log = PluginLogFields.create(null, PluginStage.Web, PluginOutcome.Failed, error = failure, login = issue)
            assertEquals(issue.reason, PluginLogFields.read(log.json()).reason)
        }
        val session = WebLoginProgress()
        session.returned(JSONObject().put("url", privateText))
        val exchange = session.begin("net.fetch", JSONObject().put("method", "POST").put("codeExchange", true))
        assertThrows(PluginFailure::class.java) {
            session.execute(exchange) { throw PluginFailure("network", privateText, transport = TransportFault.DnsServer, allowResume = true) }
        }
        assertEquals(TransportFault.DnsServer, session.transport("network"))
        assertNull(session.transport("refused"))
        assertTrue(session.exchanging)
    }

    @Test(timeout = 4000) fun neverPauseForAnUnsentExchangeOrAnAlreadySentProfileWriteOrARejectedAddress() {
        val verification = LoginVerification()
        val login = WebLoginProgress(verification = verification)
        login.returned(JSONObject().put("url", privateText))
        val exchange = login.begin("net.fetch", JSONObject().put("method", "POST").put("codeExchange", true))
        fun fails(step: WebLoginProgress.Step, fault: TransportFault, resume: Boolean) {
            assertThrows(PluginFailure::class.java) {
                login.execute(step) { throw PluginFailure("network", privateText, transport = fault, allowResume = resume) }
            }
            assertNull(verification.pending.value)
        }
        fails(exchange, TransportFault.DnsLookup, true)
        login.execute(exchange) { JSONObject().put("status", 200) }
        val profile = login.begin("net.fetch", JSONObject().put("method", "POST")
            .put("headers", JSONObject().put("authorization", "Bearer fixture")))
        assertTrue(login.verifying)
        fails(profile, TransportFault.Reset, false)
        fails(profile, TransportFault.DnsBlocked, true)
        fails(profile, TransportFault.CertificateChain, true)
        fails(profile, TransportFault.FakeIp, true)
    }

    @Test fun webFailuresKeepDistinctSafeReasonsInUiAndDiagnostics() {
        for ((code, reason) in mapOf(
            "browser-unavailable" to LoginReason.BrowserUnavailable,
            "callback-unavailable" to LoginReason.CallbackUnavailable,
            "callback-invalid" to LoginReason.InvalidCallback,
            "oauth-denied" to LoginReason.AuthorizationDenied,
            "session-lost" to LoginReason.SessionLost,
            "refused" to LoginReason.Refused,
            "permission-denied" to LoginReason.Access,
            "timeout" to LoginReason.Network,
        )) {
            val failure = PluginFailure(code, privateText, JSONObject().put("url", privateText))
            val issue = loginIssue(failure)
            assertFalse(issue.pluginCancelled())
            val logged = PluginLogFields.create(null, PluginStage.Web, PluginOutcome.Failed,
                "auth@1.webLogin", failure, issue)
            val restored = PluginLogFields.read(logged.json())
            assertEquals(reason, restored.reason)
            assertEquals(code, restored.code)
            val output = "${issue.message} ${logged.json()} ${restored.summary()}"
            for (text in listOf("private", "hidden", "654321")) assertFalse(output.contains(text))
        }
    }

    @Test fun keyAndStorageFailuresRemainRetryableWithoutReauthorizing() {
        for ((error, code) in listOf(InvalidKeyException(privateText) to "encryption-failed",
                IOException(privateText) to "save-failed")) {
            val issue = loginSaveIssue(error)
            val logged = PluginLogFields.create(null, PluginStage.Save, PluginOutcome.Failed, error = issue)
            assertEquals(LoginReason.SaveFailed, issue.reason)
            assertEquals(code, logged.code)
            assertFalse(issue.message.orEmpty().contains("private"))
            assertFalse(logged.json().toString().contains("hidden"))
        }
    }

    @Test fun guestDiscoveryWaitsForLoginWhileSessionRecoveryDistinguishesExpiryFromOutages() {
        val health = PluginHealth()
        fun failure(capability: String, method: String, code: String, guest: Boolean = false) {
            assertThrows(PluginFailure::class.java) {
                health.invoke("demo", capability, method, guest = guest) { throw PluginFailure(code, privateText) }
            }
        }
        for ((capability, method) in listOf("coda.home@1" to "getHomeFeed", "coda.charts@1" to "getToplists",
                "explore@1" to "getShelves", "recommendations@1" to "getRecommendedCollections")) {
            failure(capability, method, "network", guest = true)
            assertTrue(health.state.value.problems.isNotEmpty())
            failure(capability, method, "auth-required", guest = true)
            assertTrue(health.state.value.problems.isEmpty())
            assertTrue(health.state.value.recovery.isEmpty())
        }
        failure("auth@1", "restoreSession", "auth-required")
        assertTrue(health.state.value.accounts.getValue("demo").contains("重新登录"))
        failure("auth@1", "restoreSession", "timeout")
        assertTrue(health.state.value.accounts.getValue("demo").contains("重试"))
        health.invoke("demo", "auth@1", "restoreSession") { Unit }
        assertTrue(health.state.value.accounts.getValue("demo").contains("待验证"))
        assertTrue(health.state.value.problems.isEmpty())
        assertFalse(health.state.value.toString().contains("hidden"))
    }
}
