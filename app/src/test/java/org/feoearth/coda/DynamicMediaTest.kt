// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class DynamicMediaTest {
    private val original = NetworkSettings.current
    private val grant = PluginGrants(permissions = setOf("net"), dynamicMedia = true)
    private val cdn = "http://edge.example.org/song?expires=123".toHttpUrl()
    private val lx = SourceNetworkGrant(SourceNetworkMode.Public, dynamicMedia = true)

    @After fun restore() = NetworkSettings.update(original)

    @Test fun sameResourceCanPlayButCannotBypassDownloadOrApiRestrictions() {
        val player = grant.copy(deniedFeatures = setOf("download"))
        assertEquals(cdn, pluginMediaUrl(cdn.toString(), grants = player))
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(cdn.toString(), grants = player, download = true) }
        assertEquals(cdn, pluginMediaUrl(cdn.toString(), grants = grant, download = true))
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(cdn.toString(), grants = grant, downgrade = true) }
        val exact = grant.copy(addresses = mapOf(cdn.originKey() to AddressGrant(cdn.originKey(), audio = true)))
        assertEquals(cdn, pluginMediaUrl(cdn.toString(), grants = exact, downgrade = true))
        for (owner in listOf(grant.copy(dynamicMedia = false), grant.copy(permissions = emptySet()),
            grant.copy(deniedFeatures = setOf("playback")))) {
            assertThrows(PluginFailure::class.java) { pluginMediaUrl(cdn.toString(), grants = owner) }
        }
        assertThrows(PluginFailure::class.java) {
            // Even a permitted API host does not inherit permission to send cleartext.
            PluginNetworkPolicy.url(cdn.toString(), { true }, grants = grant.copy(hosts = setOf(cdn.host)))
        }
        val service = ServiceSpec("sign", "sample", "test", cdn.newBuilder().query(null).build(),
            "https://sign.example.org/".toHttpUrl())
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(cdn.toString(), grants = grant, reserved = listOf(service)) }
        assertTrue(grant.addresses.isEmpty())
    }

    @Test fun publicMediaCannotOverrideStrictSettingsRefusalsOrOtherNetworkScopes() {
        fun reject(raw: String, rule: AddressGrant? = null) {
            val book = rule?.let { mapOf(it.origin to it) }.orEmpty()
            assertThrows(IOException::class.java) { pluginMediaUrl(raw, grants = grant.copy(addresses = book)) }
            assertNotEquals(SourceAddressDecision.Allowed, decideSourceAddress(lx.copy(addresses = book),
                raw.toHttpUrl().originKey(), media = true))
        }
        for (host in listOf("8.8.8.8", "[2606:4700:4700::1111]", "cdn.example.org:8080",
            "studio.local", "127.0.0.1", "10.0.0.1", "198.18.0.7", "169.254.169.254")) reject("http://$host/song")
        val origin = cdn.originKey()
        for (rule in listOf(AddressGrant.deny(origin), AddressGrant(origin, audio = false),
            AddressGrant(origin, cleartext = false), AddressGrant(origin, localIp = "192.168.1.2"))) {
            reject(cdn.toString(), rule)
        }
        val signed = "http://edge.example.org/song?%61ccess_token=secret"
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(signed, grants = grant) }
        assertEquals(setOf(origin), NetworkRequests.pending(grant).value)
        for (option in listOf(NetworkOptions(http = HttpPolicy.Strict), NetworkOptions(audio = false))) {
            NetworkSettings.update(option)
            reject(cdn.toString())
            assertEquals("https", pluginMediaUrl("https://edge.example.org/song", grants = grant).scheme)
        }
    }

    @Test fun newConsentPersistsWithoutExpandingLegacyGrants() {
        val manifest = PluginManifest.parse(JSONObject("""
            {"id":"sample","name":"Sample","version":"1.0.0","main":"main.js","coda":1,
             "permissions":["net"],"hosts":["api.example.org"],
             "sources":[{"id":"sample","name":"Sample","requires":["playback.audio@1"]}]}
        """.trimIndent()))
        val record = PluginRecord(manifest, "digest", null, "file", null, true, true,
            mapOf("sample" to SourceMode.Enabled), grant)
        val doc = record.encodeRecord()
        assertTrue(decodePluginRecord(doc).grants.dynamicMedia)
        doc.remove("dynamicMedia")
        val legacy = decodePluginRecord(doc).grants
        assertFalse(legacy.dynamicMedia)
        assertFalse(legacy.retained(manifest, manifest).dynamicMedia)
        assertFalse(grant.withPermission("net", false).dynamicMedia)
        assertFalse(grant.withFeature("playback", false).dynamicMedia)
        assertThrows(IllegalArgumentException::class.java) { grant.copy(permissions = emptySet()).validate(manifest) }
    }

    @Test fun mediaReadsKeepOnlyHostControlledHeadersOnEachHop() {
        val request = Request.Builder().url(cdn).header("Authorization", "Bearer secret")
            .header("Cookie", "secret").header("X-Api-Key", "secret").header("User-Agent", "secret")
            .header("Referer", "https://api.example.org/?token=secret")
            .header(PLAYBACK_DATA_SOURCE_CONTEXT_HEADER, "secret")
            .header("Range", "bytes=0-").header("If-Range", "\"etag\"").build()
        val safe = request.mediaRead()
        assertEquals(setOf("User-Agent", "Accept-Encoding", "Range", "If-Range"), safe.headers.names())
        assertFalse(safe.headers.toString().contains("secret"))
        assertEquals("bytes=0-", safe.header("Range"))
        assertThrows(IOException::class.java) { request.newBuilder().post("body".toRequestBody()).build().mediaRead() }
    }

    @Test fun redirectRequiresFreshOriginAndStopsAtTheFirstDenial() {
        val owner = lx.copy(addresses = mapOf(cdn.originKey() to AddressGrant.deny(cdn.originKey())))
        val context = PlaybackDataSourceContext("song", SourceRequestScope(SourceResumeKind.Playback, "track", "source"))
        val sent = mutableListOf<String>()
        assertThrows(CustomSourceAccessDenied::class.java) {
            followSafePlaybackRedirects(
                initial = Request.Builder().url("http://a.example.org/file").build(), context = context,
                execute = { request ->
                    sent += request.url.host
                    okhttp3.Response.Builder().request(request).code(302).message("Moved")
                        .protocol(okhttp3.Protocol.HTTP_1_1).header("Location", cdn.toString())
                        .body(ByteArray(0).toResponseBody()).build()
                },
                authorize = { _, uri ->
                    if (decideSourceAddress(owner, lxOrigin(uri), media = true) != SourceAddressDecision.Allowed)
                        throw CustomSourceAccessDenied(lxOrigin(uri))
                },
                resolvePublicHost = { listOf(InetAddress.getByName("8.8.8.8")) },
            )
        }
        assertEquals(listOf("a.example.org"), sent)
    }
}
