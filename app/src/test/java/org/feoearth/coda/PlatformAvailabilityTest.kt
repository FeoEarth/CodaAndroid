// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlatformAvailabilityTest {
    private val provider = MusicProvider.of("demo")
    private val platform = PluginRecord(
        PluginManifest.parse(JSONObject("""{
            "id":"demo","version":"1.0.0","name":"Demo","coda":1,"main":"index.js","permissions":[],
            "sources":[{"id":"demo","name":"Demo","requires":["search@1","auth@1"]}]
        }""")), "digest", null, "local", null, true, true, mapOf("demo" to SourceMode.Enabled), PluginGrants()
    )

    @Test fun localLibraryDistinguishesMissingAndDisabledPlatforms() {
        val empty = PlatformDirectory(order = emptyList())
        assertTrue(empty.localLibraryOnly)
        val missing = platformNotice(PlatformArea.Library, emptyList(), empty, false)
        assertEquals(R.string.nav_add_plugin, missing.action)
        val disabled = platformNotice(PlatformArea.Library, listOf(platform.copy(enabled = false)), empty, false)
        assertEquals(R.string.nav_manage_plugins, disabled.action)
        val paused = PlatformDirectory(listOf(provider)).setEnabled(provider, false)
        assertTrue(paused.localLibraryOnly)
        assertEquals(R.string.nav_accounts, platformNotice(PlatformArea.Library, listOf(platform), paused, false).action)
        assertFalse(paused.setEnabled(provider, true).localLibraryOnly)
    }

    @Test fun signedOutAndGuestPlatformsKeepTheirOwnAccountState() {
        val available = PlatformDirectory(listOf(provider))
        val guest = available.toggleGuest(provider)
        fun notice(directory: PlatformDirectory) = platformNotice(PlatformArea.Library, listOf(platform), directory,
            directory.browsingProviders(emptyList()).isNotEmpty())
        assertFalse(available.localLibraryOnly)
        assertFalse(guest.localLibraryOnly)
        assertEquals(R.string.nav_signed_out, notice(available).title)
        assertEquals(R.string.nav_guest, notice(guest).title)
    }
}
