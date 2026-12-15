// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.feoearth.coda.ServiceDraft.Status
import org.junit.Assert.*
import org.junit.Test

class ServiceDraftTest {
    private val address = "https://example.org/sign"
    private val spec = ServiceSpec("id", "source", "sodam@1", address.toHttpUrl(), "https://api.example.org/".toHttpUrl())
    private val saved = ServiceBinding(spec, "digest", address, PluginSecret("old"), true, setOf("account"))

    @Test fun initialConfigurationRequiresAnExplicitChoiceButSupportsTokenFreeSigners() {
        val draft = ServiceDraft(address, null)
        assertEquals(Status.Empty, draft.status(false))
        draft.anonymous = true
        assertEquals(Status.Ready, draft.status(false))
        draft.input("   ")
        assertEquals(Status.InvalidToken, draft.status(false))
        draft.input("")
        assertEquals(Status.Ready, draft.status(false))
        assertEquals(Status.InvalidAddress, ServiceDraft(null, saved).status(false))
    }

    @Test fun switchingPathsRequiresConfirmationAndNeverInheritsCredentialsOrConsent() {
        val draft = ServiceDraft("$address/new", saved)
        assertNull(draft.same)
        assertEquals(TokenEdit.Replace, draft.edit)
        assertFalse(draft.anonymous)
        assertTrue(draft.grants.isEmpty())
        assertEquals(Status.Empty, draft.status(false))
        draft.input("new")
        assertEquals(Status.ConfirmSwitch, draft.status(false))
        draft.confirmed = true
        assertEquals(Status.Ready, draft.status(false))
        assertFalse(ServiceDraft("$address/other", saved).confirmed)
    }

    @Test fun invalidOrOversizedReplacementCannotSavePreviousValidInput() {
        val draft = ServiceDraft(address, saved)
        assertEquals(Status.Unchanged, draft.status(false))
        draft.choose(TokenEdit.Replace)
        assertEquals(Status.NeedToken, draft.status(false))
        draft.input("replacement")
        assertEquals(Status.Ready, draft.status(false))
        draft.input("x".repeat(4113))
        assertEquals("", draft.token)
        assertEquals(Status.InvalidToken, draft.status(false))
        draft.input("Bearer bad\nvalue")
        assertEquals(Status.InvalidToken, draft.status(false))
        draft.choose(TokenEdit.Keep)
        assertEquals("", draft.token)
        assertEquals(Status.Unchanged, draft.status(false))
    }

    @Test fun normalizedRejectedTokenCannotBeResubmittedOrExpandPermissions() {
        val draft = ServiceDraft(address, saved)
        draft.choose(TokenEdit.Replace)
        draft.input("  Bearer old ")
        assertEquals(Status.SameRejected, draft.status(true))
        assertEquals(Status.Unchanged, draft.status(false))
        draft.grants += "another"
        draft.choose(TokenEdit.Keep)
        assertEquals(Status.NeedToken, draft.status(true))
        draft.choose(TokenEdit.Replace)
        draft.input("Bearer new")
        assertEquals(Status.Ready, draft.status(true))
    }

    @Test fun challengeDoesNotPreventRevocationButClearingRequiresRemovingAccess() {
        val draft = ServiceDraft(address, saved)
        draft.anonymous = false
        assertEquals(Status.Ready, draft.status(true))
        draft.choose(TokenEdit.Clear)
        assertEquals(Status.RevokeFirst, draft.status(true))
        draft.grants = emptySet()
        assertEquals(Status.Ready, draft.status(true))
        val missing = ServiceDraft(address, saved.copy(token = null, accounts = emptySet()))
        missing.grants += "account"
        assertEquals(Status.NeedToken, missing.status(true))
        missing.input("token")
        assertEquals(Status.Ready, missing.status(true))
    }
}
