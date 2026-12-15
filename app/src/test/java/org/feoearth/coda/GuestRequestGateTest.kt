// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class GuestRequestGateTest {
    private val manifest = PluginManifest.parse(JSONObject("""
        {"id":"demo","version":"1.0.0","name":"Demo","coda":1,"main":"index.js","permissions":[],
         "sources":[{"id":"a","name":"A","requires":["search@1","explore@1","auth@1"]},
                    {"id":"b","name":"B","requires":["search@1"]}]}
    """))
    private val guest = PluginRecord(manifest, "digest", null, "local", null, true, true,
        mapOf("a" to SourceMode.Enabled, "b" to SourceMode.Enabled), PluginGrants())
    private var now = 1L
    private val gate = GuestRequestGate { now }
    private val routes = AtomicInteger()
    private fun request(
        method: String, args: JSONArray = JSONArray(), record: PluginRecord = guest, source: String = "a",
        call: () -> String = { "public" },
    ) = gate.invoke(record, source, method.substringBeforeLast('.'), method.substringAfterLast('.'), args,
        route = { routes.incrementAndGet() }) { call() }

    private fun reject(): Nothing = throw PluginFailure("auth-required", "login")
    private fun rejected(call: () -> Unit) {
        assertEquals("auth-required", assertThrows(PluginFailure::class.java) { call() }.code)
    }

    @Test fun declaredRestrictionsSkipPrivateHomeAndFallbackButKeepMixedAndUndeclaredFeeds() {
        val schema = JSONObject("""{"blocks":[
            {"slot":"playlists","requiresLogin":true},{"slot":"forYou","requiresLogin":true}]}""")
        assertEquals(HomeLoginRequirements(true, true), homeLoginRequirements(schema, false))
        assertEquals(HomeLoginRequirements(false, false), homeLoginRequirements(schema, true))
        schema.getJSONArray("blocks").put(JSONObject().put("slot", "public"))
        assertEquals(HomeLoginRequirements(false, true), homeLoginRequirements(schema, false))
        assertEquals(HomeLoginRequirements(false, false), homeLoginRequirements(null, false))
    }

    @Test fun repeatedDiscoveryAndSearchRefusalsStopBeforeRouting() {
        val reads = listOf("coda.home@1.getHomeFeed", "recommendations@1.getRecommendedCollections",
            "coda.browse@1.getNewAlbums", "explore@1.getShelves", "explore@1.getSectionItems", "search@1.searchSongs")
        repeat(10) { n ->
            for (method in reads) {
                val args = JSONArray().put(if (method.startsWith("search")) "query $n" else "same")
                rejected { request(method, args) { reject() } }
            }
        }
        assertEquals(reads.size, routes.get())
        assertEquals("public", request("explore@1.getSectionItems", JSONArray().put("public")))
        assertEquals("public", request("search@1.searchSongs", JSONArray().put("query"), source = "b"))
        assertEquals("public", request("search@1.searchPlaylists", JSONArray().put("query")))
    }

    @Test fun linksAndLaterPagesAreIndependentOfKeywordSearch() {
        val method = "search@1.searchPlaylists"
        fun page(query: String, offset: Int = 0) = JSONArray().put(query).put(20).put(offset)
        rejected { request(method, page("private", 20)) { reject() } }
        rejected { request(method, page("app:playlist:private")) { reject() } }
        assertEquals("public", request(method, page("keyword")))
        rejected { request(method, page("keyword")) { reject() } }
        rejected { request(method, page("next")) }
        for (link in listOf("https://example.org/playlist/id", "example.org/playlist/id", "app:playlist:id")) {
            assertEquals("public", request(method, page(link)))
        }
        assertEquals("public", request("catalog@1.getPlaylistDetail"))
    }

    @Test fun onlySettledGuestAuthRejectionsStickAndChangesAndExpiryReopen() {
        val method = "explore@1.getShelves"
        for (code in listOf("network", "permission-denied", "cancelled", "timeout")) {
            assertEquals(code, assertThrows(PluginFailure::class.java) {
                request(method) { throw PluginFailure(code, "auth-required") }
            }.code)
        }
        rejected {
            gate.invoke(guest, "a", "explore@1", "getShelves", JSONArray(), route = { reject() }) { "unexpected" }
        }
        assertEquals("public", request(method))
        rejected { request(method) { reject() } }
        rejected { request(method) }
        assertEquals("public", request(method, record = guest.copy(selected = mapOf("a" to "signed-in"))))
        assertEquals("public", request(method, record = guest.copy(revision = 3L)))
        assertEquals("public", request(method, record = guest.copy(installation = "new")))
        assertEquals("public", request(method, record = guest.copy(registration = """{"updated":true}""")))
        now += 15 * 60_000L
        assertEquals("public", request(method))
    }

    @Test fun overlappingRefusalsDoNotBlockAnUnrelatedMember() {
        val pool = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val method = "explore@1.getShelves"
        try {
            val first = pool.submit {
                rejected { request(method) {
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    reject()
                } }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals("public", request("explore@1.getSectionItems", JSONArray().put("public")))
            val second = pool.submit { rejected { request(method) } }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(2, routes.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun guestSearchIsPendingAndSignedInRejectionStillNeedsRecovery() {
        val health = PluginHealth()
        rejected { health.invoke("a", "search@1", "searchSongs", guest = true) { reject() } }
        assertTrue(health.state.value.problems.isEmpty())
        rejected { health.invoke("a", "search@1", "searchSongs", guest = false) { reject() } }
        assertEquals(SettingsPage.PluginDetail, health.state.value.recovery.values.single())
    }
}
