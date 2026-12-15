// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class NetworkTransportPolicyTest {
    private val original = NetworkSettings.current
    private val target = "http://cdn.example.org:9300/file".toHttpUrl()
    private val allowed = AddressGrant.allow(target, audio = true)
    private val grants = PluginGrants(setOf("net"), setOf(target.host))

    @After fun restore() = NetworkSettings.update(original)

    private fun PluginGrants.with(rule: AddressGrant) = copy(addresses = addresses.changed(rule))
    private fun request(owner: PluginGrants, url: String = target.toString()) =
        PluginNetworkPolicy.url(url, owner.hosts::coversHost, owner.hosts, owner)

    @Test fun strictOverridesApiAndAudioWithoutErasingGrants() {
        val owner = grants.with(allowed)
        NetworkSettings.update(NetworkOptions(http = HttpPolicy.Strict))
        assertThrows(PluginFailure::class.java) { request(owner) }
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(target.toString(), grants = owner) }
        assertEquals(setOf(target.originKey()), NetworkRequests.pending(owner).value)
        NetworkSettings.update(NetworkOptions(audio = false))
        assertEquals(target, request(owner))
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(target.toString(), grants = owner) }
        NetworkSettings.update(NetworkOptions())
        assertEquals(target, pluginMediaUrl(target.toString(), grants = owner))
        assertThrows(PluginFailure::class.java) { request(owner, "http://cdn.example.org/file") }
    }

    @Test fun compatibleCannotOverrideNetScopeOrAnExplicitDenial() {
        NetworkSettings.update(NetworkOptions(http = HttpPolicy.Compatible))
        assertEquals(target, request(grants))
        assertThrows(PluginFailure::class.java) { request(grants, "http://other.example.org/file") }
        for (owner in listOf(grants.copy(permissions = emptySet()).with(allowed),
            grants.with(allowed.copy(publicAccess = false)), grants.with(allowed.copy(cleartext = false)))) {
            assertThrows(PluginFailure::class.java) { request(owner) }
            assertThrows(PluginFailure::class.java) { pluginMediaUrl(target.toString(), grants = owner) }
        }
        val deniedAudio = grants.with(allowed.copy(audio = false))
        assertEquals(target, request(deniedAudio))
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(target.toString(), grants = deniedAudio) }
        val migrated = grants.with(AddressGrant(target.originKey(), audio = true))
        NetworkSettings.update(NetworkOptions())
        assertEquals(target, pluginMediaUrl(target.toString(), grants = migrated))
        assertThrows(PluginFailure::class.java) { request(migrated) }
    }

    @Test fun credentialsRequireTheirOwnOriginEvenWhenCompatible() {
        NetworkSettings.update(NetworkOptions(http = HttpPolicy.Compatible))
        val ordinary = Request.Builder().url(target).build()
        ordinary.requireCleartextConsent(null)
        val credentials = allowed.copy(credentials = true)
        val signed = "$target?%61ccess_token=secret"
        for (request in listOf(ordinary.newBuilder().url(signed).build(),
            ordinary.newBuilder().header("Cookie", "secret").build(),
            ordinary.newBuilder().header("Authorization", "secret").build(),
            ordinary.newBuilder().header("X-API-Key", "secret").build(),
            ordinary.newBuilder().post("secret".toRequestBody()).build())) {
            val failure = assertThrows(PluginFailure::class.java) { request.requireCleartextConsent(allowed) }
            assertFalse(failure.message.orEmpty().contains("secret"))
            request.requireCleartextConsent(credentials)
            assertThrows(PluginFailure::class.java) {
                request.newBuilder().url("http://cdn.example.org:9301/file?token=secret").build()
                    .requireCleartextConsent(credentials)
            }
        }
        val owner = grants.with(allowed)
        assertThrows(PluginFailure::class.java) { pluginMediaUrl(signed, grants = owner) }
        assertEquals(setOf(target.originKey()), NetworkRequests.pending(owner).value)
        assertEquals(signed.toHttpUrl(), pluginMediaUrl(signed, grants = grants.with(credentials)))
    }

    @Test fun privateNameStaysPinnedAndCannotBecomePublicAfterResolution() {
        val url = "http://studio.local:9191/a".toHttpUrl()
        val rule = AddressGrant(url.originKey(), publicAccess = false, localIp = "192.168.1.8",
            cleartext = true, audio = true)
        val owner = grants.with(rule)
        assertThrows(PluginFailure::class.java) { request(owner, url.toString()) }
        NetworkSettings.update(NetworkOptions(local = true, http = HttpPolicy.Compatible))
        assertEquals(url, request(owner, url.toString()))
        assertEquals(url, pluginMediaUrl(url.toString(), grants = owner))
        assertThrows(PluginFailure::class.java) { request(owner, "http://studio.local:9192/a") }
        val pinned = InetAddress.getByName("192.168.1.8")
        val moved = InetAddress.getByName("192.168.1.9")
        val public = InetAddress.getByName("8.8.8.8")
        assertEquals(pinned, rule.localDestination { listOf(moved, pinned) })
        for (answers in listOf(listOf(moved), listOf(pinned, public), listOf(public))) {
            assertThrows(PluginFailure::class.java) { rule.localDestination { answers } }
        }
        for (literal in listOf("192.168.1.8", "[fd12::7]")) {
            val ip = "https://$literal:8445/a".toHttpUrl()
            val exact = AddressGrant.allow(ip, audio = true)
            assertEquals(ip, request(grants.with(exact), ip.toString()))
            assertEquals(ip.originKey(), lxOrigin(lxNetworkUrl(ip.toString())))
            assertEquals(InetAddress.getByName(ip.host), exact.localDestination { error("literal must not resolve") })
        }
    }

    @Test fun scriptAndPluginShareCanonicalAddressesAndRejectAmbiguousAuthorities() {
        for (host in listOf("8.8.8.8", "[2606:4700:4700::1111]", "音乐.example.org")) {
            val url = "https://$host:9443/周杰伦 晴天.mp3?k=%E6%99%B4"
            val parsed = url.toHttpUrl()
            val owner = grants.with(AddressGrant.allow(parsed))
            assertEquals(parsed, request(owner, url))
            assertEquals(parsed.originKey(), lxOrigin(lxNetworkUrl(url)))
            assertEquals(parsed.encodedPath, lxNetworkUrl(url).rawPath)
        }
        for (host in listOf("user@host.org", "example.org:+8443", "example.org:", "127.1", "[::1]")) {
            val raw = "https://$host/"
            assertThrows(PluginFailure::class.java) { request(grants, raw) }
            assertThrows(java.io.IOException::class.java) { lxNetworkUrl(raw) }
        }
    }

    @Test fun closingOneScopeLeavesOtherSocketsAlive() {
        val routes = SourceRoutes({ null })
        Socket().use { plain -> Socket().use { secure -> Socket().use { local ->
            routes.watchPublic(plain, http = true)
            routes.watchPublic(secure)
            routes.watchPublic(local, lan = true)
            routes.invalidate(all = false, http = true, lan = false)
            assertTrue(plain.isClosed)
            assertFalse(local.isClosed)
            routes.invalidate(all = false, http = false, lan = true)
            assertTrue(local.isClosed)
            assertFalse(secure.isClosed)
            routes.invalidate(all = true, http = false, lan = false)
            assertTrue(secure.isClosed)
        } } }
    }

    @Test fun sourceCancellationTracksHttpsMediaAfterResponseHeaders() {
        val transport = SourceHttpTransport { _, _ -> }
        val client = OkHttpClient.Builder().addInterceptor(transport.interceptor("source", media = true))
            .addInterceptor { chain ->
                Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                    .body("sample".toResponseBody()).build()
            }.build()
        val request = Request.Builder().url("https://cdn.example.org/file").build()
        val closed = client.newCall(request)
        closed.execute().close()
        val open = client.newCall(request)
        open.execute().use {
            transport.cancel("other")
            assertFalse(open.isCanceled())
            transport.cancel("source")
            assertTrue(open.isCanceled())
            assertFalse(closed.isCanceled())
        }
    }
}
