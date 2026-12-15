// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class SignerChallengesTest {
    @Test fun unauthorizedScopeStaysBlockedWhileOtherScopesAndTransientFailuresRecover() {
        val challenges = SignerChallenges()
        var attempts = 0
        fun call(account: String?, status: Int) = challenges.attempt(account, false, {}) {
            attempts++
            PluginSignerRoute.checkStatus(status)
        }
        repeat(2) {
            assertEquals("signer-token-required", assertThrows(PluginFailure::class.java) { call(null, 401) }.code)
        }
        assertEquals(1, attempts)
        call("first", 200)
        assertTrue(null in challenges.state.value)
        assertThrows(PluginFailure::class.java) { call("second", 403) }
        assertFalse("second" in challenges.state.value)
        call("second", 200)
        assertThrows(PluginFailure::class.java) { call(null, 200) }
        assertTrue(null in challenges.state.value)
        assertEquals(4, attempts)
    }

    @Test fun verifiedCredentialCanResolveOnlyThePriorMissingTokenFailure() {
        val challenges = SignerChallenges()
        assertThrows(PluginFailure::class.java) {
            challenges.attempt("user", false, {}) { PluginSignerRoute.checkStatus(401) }
        }
        challenges.attempt("user", true, {}) { PluginSignerRoute.checkStatus(200, true) }
        assertTrue(challenges.state.value.isEmpty())
        assertThrows(PluginFailure::class.java) {
            challenges.attempt("user", true, {}) { PluginSignerRoute.checkStatus(401, true) }
        }
        assertThrows(PluginFailure::class.java) {
            challenges.attempt("user", false, {}) { fail("must not fall back to unsigned requests") }
        }
    }

    @Test fun retiredSessionCannotPublishOrClearAnAuthenticationFailure() {
        val challenges = SignerChallenges()
        var live = true
        fun call(status: Int) = challenges.attempt("first", true, {
            if (!live) throw PluginFailure("cancelled", "changed")
        }) { PluginSignerRoute.checkStatus(status, true) }
        live = false
        assertEquals("cancelled", assertThrows(PluginFailure::class.java) { call(401) }.code)
        assertTrue(challenges.state.value.isEmpty())
        live = true
        assertEquals("signer-token-rejected", assertThrows(PluginFailure::class.java) { call(401) }.code)
        live = false
        assertEquals("cancelled", assertThrows(PluginFailure::class.java) { call(200) }.code)
        assertTrue("first" in challenges.state.value)
    }

    @Test fun revocationWhileWaitingForAnHttpResponseDoesNotPoisonTheNextSession() {
        val challenges = SignerChallenges()
        var live = true
        val failed = assertThrows(PluginFailure::class.java) {
            challenges.attempt(null, true, { if (!live) throw PluginFailure("cancelled", "changed") }) {
                live = false
                PluginSignerRoute.checkStatus(401, true)
            }
        }
        assertEquals("cancelled", failed.code)
        assertTrue(challenges.state.value.isEmpty())
        assertEquals(42, challenges.attempt(null, true, {}) { 42 })
    }

    @Test fun fourSimultaneousSearchesShareTheChallengeButNeverShareSuccessfulPayloads() {
        val challenge = SignerChallenges()
        val pool = Executors.newFixedThreadPool(4)
        val attempts = AtomicInteger()
        val start = CountDownLatch(4)
        try {
            val results = List(4) {
                pool.submit<String> {
                    start.countDown()
                    assertTrue(start.await(3, TimeUnit.SECONDS))
                    assertThrows(PluginFailure::class.java) {
                        challenge.attempt(null, false, {}) {
                            attempts.incrementAndGet()
                            PluginSignerRoute.checkStatus(401)
                        }
                    }.code
                }
            }
            results.forEach { assertEquals("signer-token-required", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, attempts.get())
            val replacement = SignerChallenges()
            val replies = List(4) { index ->
                pool.submit<Int> { replacement.attempt(null, true, {}) { attempts.incrementAndGet(); index } }
            }
            assertEquals(listOf(0, 1, 2, 3), replies.map { it.get(5, TimeUnit.SECONDS) })
            assertEquals(5, attempts.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
