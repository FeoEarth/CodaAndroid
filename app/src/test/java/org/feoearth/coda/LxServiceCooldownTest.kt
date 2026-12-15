// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class LxServiceCooldownTest {
    private val https = URI("https://EXAMPLE.com:443/path")

    @Test fun retryAfterSupportsHttpDateAndNeverShortensAnExistingHold() {
        var now = 1_700_006_400_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        LxServiceCooldown.wallClockMs = { now }
        try {
            LxServiceCooldown.note(https, 429, "Wed, 15 Nov 2023 00:00:30 GMT")
            now += 1_000
            LxServiceCooldown.note(https, 429, "1")
            val error = try {
                LxServiceCooldown.block(URI("https://example.com/meta"))
                null
            } catch (failure: LxServiceLimit) {
                failure
            }
            assertTrue(error?.message.orEmpty().contains("30 秒"))
            now += 29_000
            assertTrue(LxServiceCooldown.block(URI("https://example.com/meta")) >= 0L)
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun originKeySharesAcrossPathsAndExplicitDefaultPort() {
        var now = 10_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            LxServiceCooldown.note(URI("https://Example.com:443/a"), 429, "10")
            val error = try {
                LxServiceCooldown.block(URI("https://example.com/b"))
                null
            } catch (failure: LxServiceLimit) {
                failure
            }
            assertTrue(error?.origin == "https://example.com:443")
            now += 10_000
            assertTrue(LxServiceCooldown.block(URI("https://example.com/b")) >= 0L)
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun olderSuccessfulResponseCannotClearNewerRateLimit() {
        var now = 20_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            val ticket = LxServiceCooldown.block(https)
            LxServiceCooldown.note(https, 429, "10")
            LxServiceCooldown.recover(https, ticket)
            val error = try {
                LxServiceCooldown.block(https)
                null
            } catch (failure: LxServiceLimit) {
                failure
            }
            assertTrue(error?.message.orEmpty().contains("429"))
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun transientServerFailuresUseBoundedIncreasingBackoff() {
        var now = 40_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            LxServiceCooldown.note(https, 502, null)
            now += 1_000
            assertTrue(LxServiceCooldown.block(https) >= 0L)
            LxServiceCooldown.note(https, 503, null)
            now += 1_999
            try {
                LxServiceCooldown.block(https)
                throw AssertionError("expected backoff")
            } catch (expected: LxServiceUnavailable) {
                assertTrue(expected.message.orEmpty().contains("503"))
            }
            now += 1
            assertTrue(LxServiceCooldown.block(https) >= 0L)
            LxServiceCooldown.note(https, 504, null)
            now += 4_000
            assertTrue(LxServiceCooldown.block(https) >= 0L)
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun cooldownHistoryIsRemovedAfterItsRetentionWindow() {
        var now = 50_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            LxServiceCooldown.note(https, 502, null)
            now += 1_000
            assertTrue(LxServiceCooldown.block(https) >= 0L)
            now += 15 * 60_000L
            assertTrue(LxServiceCooldown.block(https) >= 0L)
            LxServiceCooldown.note(https, 502, null)
            now += 1_000
            assertTrue(LxServiceCooldown.block(https) >= 0L)
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun expiredEntriesAndActiveHoldsRetainTheirExpectedStatus() {
        var now = 30_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            LxServiceCooldown.note(URI("https://expired.example"), 429, "1")
            now += 1_000
            assertTrue(LxServiceCooldown.block(URI("https://expired.example")) >= 0L)
            for (index in 0..256) {
                LxServiceCooldown.note(URI("https://host$index.example"), 429, "100")
            }
            val first = try {
                LxServiceCooldown.block(URI("https://host0.example"))
                null
            } catch (failure: LxServiceLimit) {
                failure
            }
            assertTrue(first != null)
            val last = try {
                LxServiceCooldown.block(URI("https://host256.example"))
                null
            } catch (failure: LxServiceLimit) {
                failure
            }
            assertTrue(last != null)
        } finally {
            LxServiceCooldown.clear()
        }
    }

    @Test fun activeRateLimitsSurviveCapacityPressureAndBecomeRetryableAtExpiry() {
        var now = 80_000L
        LxServiceCooldown.clear()
        LxServiceCooldown.clockMs = { now }
        try {
            LxServiceCooldown.note(URI("https://active0.example"), 429, "100")
            repeat(300) { index ->
                LxServiceCooldown.note(URI("https://active$index.example"), 429, "100")
            }
            val held = try {
                LxServiceCooldown.block(URI("https://active0.example"))
                null
            } catch (limit: LxServiceLimit) {
                limit
            }
            assertTrue("active cooldown was evicted", held != null)
            now += 100_000L
            assertTrue(LxServiceCooldown.block(URI("https://active0.example")) >= 0L)
        } finally {
            LxServiceCooldown.clear()
        }
    }
}
