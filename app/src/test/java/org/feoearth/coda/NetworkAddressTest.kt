// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NetworkAddressTest {
    @Test fun keysStripSecretsAndRespectSchemeAndPort() {
        val inputs = mapOf(
            " HTTPS://EXAMPLE.org:443/path?token=secret#fragment " to "https://example.org",
            "example.org:8080/path?q=https://other.org" to "http://example.org:8080",
            "8.8.8.8:80" to "http://8.8.8.8",
            "192.168.1.2:3000" to "http://192.168.1.2:3000",
            "[fd00:0:0::5]:8080" to "http://[fd00::5]:8080",
            "2606:4700:4700::1111" to "http://[2606:4700:4700::1111]",
        )
        for ((raw, expected) in inputs) assertEquals(raw, expected, networkOrigin(raw)?.originKey())
        for (raw in listOf("https://user:pass@example.org", "example.org:+80", "example.org:0",
            "example.org:65536", "example.org:", "ftp://example.org", "127.1", "0177.0.0.1",
            "0x7f000001", "127.0.0.1", "169.254.169.254", "[::1]", "[fe80::1]", "[::ffff:127.0.0.1]",
            "198.18.0.1", "224.0.0.1", "192.168.1.255", "103.236.75.83")) assertNull(raw, networkOrigin(raw))
    }

    @Test fun legacyMigrationCannotExpandAnApiGrantToMediaOrOtherPorts() {
        val grants = migratePluginAddresses(setOf("*.example.org"),
            setOf("api.example.org", "badexample.org", "api.example.org:9999", "8.8.8.8"),
            setOf("music.cdn.org", "*.cdn.org", "192.168.1.2"))
        assertEquals(setOf("http://api.example.org", "http://music.cdn.org"), grants.keys)
        assertEquals(AddressGrant("http://api.example.org", cleartext = true), grants["http://api.example.org"])
        assertEquals(AddressGrant("http://music.cdn.org", audio = true), grants["http://music.cdn.org"])
        assertNull(grants.entry(requireNotNull(networkOrigin("api.example.org:8080"))))
        assertNull(grants.entry(requireNotNull(networkOrigin("https://api.example.org"))))
    }

    @Test fun pinsRequireAnEligiblePrivateAddressAndCannotChangeALiteral() {
        val pin = AddressGrant("http://server.lan:1234", localIp = "192.168.1.3", cleartext = true)
        for (invalid in listOf("8.8.8.8", "localhost", "::1", "169.254.1.2", "192.168.1.255"))
            assertThrows(IllegalArgumentException::class.java) { pin.copy(localIp = invalid) }
        assertThrows(IllegalArgumentException::class.java) { pin.copy(origin = "http://192.168.1.4") }
        assertThrows(IllegalArgumentException::class.java) { pin.copy(publicAccess = true) }
        assertThrows(IllegalArgumentException::class.java) { pin.copy(cleartext = false, credentials = true) }
        val book = mapOf(pin.origin to pin.copy(credentials = true, audio = false))
        assertEquals(book, JSONArray(book.encodeAddresses().toString()).readAddresses())
        assertEquals(AddressGrant.deny(pin.origin), book.refusals()[pin.origin])
    }

    @Test fun publicSourceModeNeverOverridesDenialsOrGrantsLiteralAddressesImplicitly() {
        val origin = "http://cdn.example.org:8080"
        val explicit = "https://8.8.8.8:8443"
        val legacy = migrateSourceNetwork("public", setOf(origin, explicit), setOf(origin))
        assertTrue(decideSourceAddress(legacy, explicit) is SourceAddressDecision.NeedsApproval)
        val grant = legacy.copy(allowHttp = true, addresses = legacy.addresses.changed(AddressGrant(explicit, publicAccess = true)))
        assertTrue(decideSourceAddress(grant, origin) is SourceAddressDecision.Denied)
        assertTrue(decideSourceAddress(grant, explicit) is SourceAddressDecision.Allowed)
        assertTrue(decideSourceAddress(grant, "https://8.8.8.8") is SourceAddressDecision.NeedsApproval)
        assertTrue(decideSourceAddress(grant, "https://[2606:4700:4700::1111]") is SourceAddressDecision.NeedsApproval)
        val http = grant.copy(addresses = grant.addresses.changed(AddressGrant(origin, publicAccess = true, cleartext = false)))
        assertTrue(decideSourceAddress(http, origin) is SourceAddressDecision.Denied)
    }

    private fun manifest(api: String) = PluginManifest.parse(JSONObject("""
        {"id":"demo","name":"Demo","version":"1.0.0","main":"main.js","coda":1,
         "permissions":["net"],"hosts":["music.example.org","api.example.org:9443"],
         "network":{"http":["$api"]},
         "android":{"network":{"mediaHttp":["audio.example.org"],"local":["http://speaker.lan:3000","http://192.168.1.7:5000"]}},
         "sources":[{"id":"demo","name":"Demo","requires":["playback.audio@1"]}]}
    """)).inspectEntry("""fetch("http://hint.example.org:9000/path?token=secret")""")

    @Test fun declaredGrantSkipsHintsCredentialsPinsAndRefusals() {
        val old = manifest("api.example.org:9080")
        assertEquals(setOf("http://hint.example.org:9000"), old.extensions.network.inferred)
        assertEquals(setOf("music.example.org"), old.hosts)
        val empty = PluginGrants()
        val granted = empty.withDeclaredNetwork(old)
        granted.validate(old)
        assertEquals(setOf("http://api.example.org:9080", "https://api.example.org:9443",
            "http://audio.example.org"), granted.addresses.keys)
        assertTrue(granted.addresses.values.none { it.credentials })
        assertTrue(granted.addresses.values.none { it.localIp != null })
        val denied = AddressGrant.deny("http://api.example.org:9080")
        val partial = AddressGrant("http://audio.example.org", audio = false)
        val modified = granted.copy(addresses = granted.addresses.changed(denied).changed(partial))
        assertEquals(modified, modified.withDeclaredNetwork(old))
        val disabled = modified.withPermission("net", false)
        disabled.validate(old)
        assertFalse("net" in disabled.permissions)
        assertTrue(disabled.hosts.isEmpty())
        assertEquals(denied, disabled.addresses[denied.origin])
        assertEquals(partial, disabled.addresses[partial.origin])
        val updated = granted.retained(manifest("new.example.org:9080"), old)
        assertFalse("http://api.example.org:9080" in updated.addresses)
        assertFalse("http://new.example.org:9080" in updated.addresses)
        assertTrue("https://api.example.org:9443" in updated.addresses)
    }
}
