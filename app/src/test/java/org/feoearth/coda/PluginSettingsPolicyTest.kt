// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSettingsPolicyTest {
    private fun manifest(permission: String, host: String, source: String, capability: String) =
        PluginManifest.parse(JSONObject("""
            {"id":"test","name":"test","version":"1.0.0","main":"main.js","coda":1,
             "permissions":["net","$permission"],"hosts":["$host"],
             "sources":[{"id":"$source","name":"source","requires":["$capability"]}]}
        """.trimIndent()))

    @Test fun reviewShowsGainsAndLossesEvenWithoutVersionChange() {
        val old = manifest("storage", "test.example", "test", "lyrics@1")
        val next = manifest("files.pick", "*.example", "test", "search@1")
        val changes = pluginChanges(old, next).joinToString()
        for (name in listOf("搜索", "歌词")) assertTrue(name in pluginCapabilities(listOf("lyrics@1", "search@1")))
        for (name in listOf("读取你选择的文件", "在本机保存数据", "test.example", "*.example", "lyrics@1", "search@1")) {
            assertTrue(name in changes)
        }
        assertTrue(pluginChanges(old, old).isEmpty())
    }

    @Test fun migratedAddressesKeepExactHostAndPortWithinApprovedScope() {
        val name = "m.comment.service.kugou.com"
        val hosts = setOf("*.kugou.com")
        val addresses = migratePluginAddresses(hosts, setOf(name, "*.kugou.com", "evil-kugou.com",
            "kugou.com.evil", "d.kugou.com:80", "user@d.kugou.com", "8.8.8.8"), emptySet())
        assertEquals(setOf("http://$name"), addresses.keys)
        val grants = PluginGrants(setOf("net"), hosts, addresses)
        grants.validate(manifest("storage", "*.kugou.com", "kugou", "search@1"))
        assertThrows(IllegalArgumentException::class.java) { grants.copy(permissions = emptySet())
            .validate(manifest("storage", "*.kugou.com", "kugou", "search@1")) }
        assertFalse(setOf("*").coversHost("8.8.8.8"))
        assertNull(networkOrigin("103.236.75.83"))
    }

    @Test fun equalVersionsFromDistinctOriginsStillNeedAnExplicitChoice() {
        fun index(origin: String, id: String) = PluginIndex(origin, "test", listOf(
            PluginIndexEntry(id, "name", "1.0", null, null, "$origin/pkg", null, origin),
        ), 1L)
        val a = index("https://a.example", "same")
        val b = index("https://b.example", "same")
        assertEquals(setOf("same"), pluginIndexConflicts(listOf(a), b))
        assertTrue(pluginIndexConflicts(listOf(a), a).isEmpty())
        assertTrue(pluginIndexConflicts(listOf(a, b), index(a.url, "other")).isEmpty())
    }

    @Test fun updateBadgeRequiresTheInstalledPublisherAndANewerVersion() {
        val entry = PluginIndexEntry("test", "Demo", "1.0.1", null, null,
            "https://a.example/new", null, "https://a.example/index.json")
        val record = PluginRecord(manifest("storage", "a.example", "test", "lyrics@1"),
            "digest", null, entry.url, entry.indexUrl, true, true, emptyMap(), PluginGrants())
        assertTrue(record.hasLinkedUpdate(listOf(entry)))
        assertFalse(record.hasLinkedUpdate(listOf(entry.copy(host = ">=999.0.0"))))
        assertFalse(record.hasLinkedUpdate(listOf(entry.copy(id = "another"))))
        assertFalse(record.hasLinkedUpdate(listOf(entry.copy(version = "1.0.0"))))
        assertFalse(record.hasLinkedUpdate(listOf(entry.copy(indexUrl = "https://b.example/index.json"))))
        assertFalse(record.copy(indexUrl = null).hasLinkedUpdate(listOf(entry.copy(indexUrl = null))))
    }
}
