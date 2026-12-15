// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SimpleNetworkSettingsTest {
    @Test fun savedHttpModesKeepTheirScope() {
        assertEquals(HttpPolicy.Strict, HttpPolicy.restore("Strict"))
        assertEquals(HttpPolicy.Compatible, HttpPolicy.restore("Compatible"))
        for (stored in listOf("Granted", null, "unknown")) {
            val options = NetworkOptions(http = HttpPolicy.restore(stored))
            assertEquals(HttpPolicy.Granted, options.http)
            assertFalse(options.allowsHttp(granted = false, publicScope = true))
            assertTrue(options.allowsHttp(granted = true, publicScope = true))
        }
    }

    @Test fun defaultRoutingFollowsSystemAndKeepsLanClosed() {
        val options = NetworkOptions()
        assertFalse(options.direct)
        assertFalse(options.systemDns)
        assertTrue(options.fakeIp)
        assertFalse(options.local)
    }

    @Test fun publicMediaOfferRequiresAnUnconfiguredSourceAndPermissionForHttpAudio() {
        val options = NetworkOptions()
        val source = SourceNetworkGrant()
        assertTrue(source.offerDynamicMedia(options))
        assertFalse(source.offerDynamicMedia(options.copy(audio = false)))
        assertFalse(source.offerDynamicMedia(options.copy(http = HttpPolicy.Strict)))
        assertFalse(source.copy(httpDenied = true).offerDynamicMedia(options))
        assertFalse(source.copy(mode = SourceNetworkMode.Public).offerDynamicMedia(options))
        val legacy = migrateSourceNetwork(null, setOf("https://music.example.org"))
        assertFalse(legacy.offerDynamicMedia(options))
        assertFalse(legacy.dynamicMedia)
        assertFalse(legacy.allowHttp)
    }
}
