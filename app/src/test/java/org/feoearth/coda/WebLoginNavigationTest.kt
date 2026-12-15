// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class WebLoginNavigationTest {
    @Test fun closingAnErrorPagePreservesTheCauseForTheLoginForm() {
        val page = WebLoginState()
        fun failure(status: Int?, timeout: Boolean = false): PluginFailure {
            page.fail("未能加载", timeout, status)
            assertFalse(page.ready)
            return requireNotNull(page.error)
        }
        assertEquals(LoginReason.Refused, loginIssue(failure(403)).reason)
        assertEquals(LoginReason.RateLimit, loginIssue(failure(429)).reason)
        assertEquals(LoginReason.Network, loginIssue(failure(502)).reason)
        assertEquals("timeout", failure(null, timeout = true).code)
        assertEquals(LoginReason.SessionLost, loginIssue(PluginFailure("page-lost", "中断")).reason)
    }

    @Test fun consoleDiagnosticsReturnOnlyFixedCategories() {
        assertEquals(WebEvent.TypeError, consoleErrorKind("Uncaught TypeError: token=opaque"))
        assertEquals(WebEvent.PromiseRejected, consoleErrorKind("Uncaught (in promise) opaque"))
        assertEquals(WebEvent.CorsBlocked, consoleErrorKind("Blocked by CORS policy: opaque"))
        assertEquals(WebEvent.ContentBlocked, consoleErrorKind("Refused to execute script at https://example.org/?code=opaque"))
        assertEquals(WebEvent.ResourceError, consoleErrorKind("Failed to load resource: opaque"))
    }
}
